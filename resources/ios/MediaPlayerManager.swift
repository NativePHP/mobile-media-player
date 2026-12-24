import AVFoundation
import Foundation

/// MediaPlayerManager owns the shared AVPlayer used by the headless
/// `MediaPlayer.*` bridge functions and by the `video_player` element
/// renderer. Only one source plays at a time: starting a new source (from
/// PHP or from an element surface) replaces the current one, so facade
/// calls (pause / resume / seek / volume / status) always drive whatever
/// is currently playing.
///
/// Fires "NativePHP\MediaPlayer\Events\PlaybackEnded" / "...\PlaybackError"
/// through `LaravelBridge.shared.send` — the same event-dispatch mechanism
/// the microphone plugin uses for MicrophoneRecorded.
final class MediaPlayerManager: NSObject {
    static let shared = MediaPlayerManager()

    /// Posted on the main thread whenever the shared slot changes hands —
    /// adopted, released, stopped, replaced. Surfaces reassess on it, so
    /// one that lost the slot to a neighbour can take it back the moment
    /// the neighbour lets go, even if its own geometry never changes again.
    static let slotDidChange = Notification.Name("NativePHP.MediaPlayer.slotDidChange")

    private(set) var player: AVPlayer?
    private(set) var source: String?
    private(set) var state: String = "idle"

    private var sourceKey: String?
    private var shouldLoop = false
    /// How fast playback goes, 1.0 being normal speed. Kept across `play()`
    /// calls until changed.
    private var rate: Float = 1
    /// False while `player` belongs to a `video_player` surface (adopted via
    /// `adopt(player:)`): teardown then pauses and lets go instead of
    /// stripping the surface's item.
    private var ownsPlayer = true
    /// The slot is empty because PHP asked (`stop()`), not because a
    /// surface let go. Surfaces must not quietly resume after that; a
    /// threshold crossing (or `play()`) starts things again.
    private var stoppedByFacade = false
    private var endObserver: NSObjectProtocol?
    private var failObserver: NSObjectProtocol?
    private var statusObservation: NSKeyValueObservation?

    private override init() {
        super.init()
    }

    // MARK: - Playback control

    /// Start (or replace) playback, from `position` seconds in (or where the
    /// same source already is, when 0), at `rate` (1.0 = normal speed).
    /// Returns false when the source can't be resolved to a URL or the player
    /// can't be created.
    @discardableResult
    func play(
        source: String,
        loop: Bool,
        volume: Float,
        rate: Float = 1,
        position: Double = 0,
        headers: [String: String] = [:]
    ) -> Bool {
        guard let player = preparePlayer(
            source: source,
            loop: loop,
            muted: false,
            autoplay: false,
            headers: headers
        ) else {
            return false
        }

        player.volume = max(0, min(1, volume))
        self.rate = Self.clamped(rate)
        player.defaultRate = self.rate

        if position > 0 || state == "ended" {
            player.seek(to: CMTime(seconds: max(0, position), preferredTimescale: 600), toleranceBefore: .zero, toleranceAfter: .zero)
        }

        activateForPlayback()
        player.play()
        if self.rate != 1 {
            player.rate = self.rate
        }
        state = "playing"

        return true
    }

    /// Change how fast playback goes (1.0 = normal speed). A paused player
    /// stays paused and picks the speed up when it resumes.
    func setRate(_ rate: Float) {
        self.rate = Self.clamped(rate)

        guard let player = player else { return }

        player.defaultRate = self.rate

        if state == "playing" && player.timeControlStatus != .paused {
            player.rate = self.rate
        }
    }

    static func clamped(_ rate: Float) -> Float {
        max(0.25, min(4, rate))
    }

    /// Create the shared player for a source without necessarily starting it.
    /// Used by both `play()` and the `video_player` element renderer — the
    /// renderer adopts the returned player as its surface's player so the PHP
    /// facade keeps controlling on-screen playback.
    ///
    /// If the shared player already holds this source (with the same headers)
    /// it is returned as-is (so multiple renders of the same element don't
    /// restart playback).
    func preparePlayer(
        source: String,
        loop: Bool,
        muted: Bool,
        autoplay: Bool,
        headers: [String: String] = [:]
    ) -> AVPlayer? {
        let key = Self.makeSourceKey(source: source, headers: headers)
        if let existing = player, self.sourceKey == key {
            existing.isMuted = muted
            return existing
        }

        guard let item = Self.makePlayerItem(source: source, headers: headers) else {
            print("🎬 MediaPlayer: could not resolve source \(source)")
            dispatchError(source: source, message: "Could not resolve source URL")
            return nil
        }

        teardown()
        configureAudioSession()

        let player = AVPlayer(playerItem: item)
        player.isMuted = muted

        self.player = player
        self.source = source
        self.sourceKey = key
        self.shouldLoop = loop
        self.ownsPlayer = true
        self.stoppedByFacade = false

        observe(item: item)

        if autoplay {
            player.play()
            state = "playing"
        } else {
            state = "paused"
        }

        notifySlotChanged()

        return player
    }

    /// Adopt a surface-owned player (a `video_player` inside a paged
    /// container) as the shared playback. Any previous playback is paused
    /// and released; the facade then drives this player until another one
    /// is adopted or `release(player:)` drops it.
    func adopt(
        player: AVPlayer,
        source: String,
        loop: Bool,
        autoplay: Bool,
        rate: Float? = nil,
        headers: [String: String] = [:]
    ) {
        let key = Self.makeSourceKey(source: source, headers: headers)

        if self.player === player {
            self.source = source
            self.sourceKey = key
            shouldLoop = loop
            if autoplay, state != "playing" {
                player.play()
                if self.rate != 1 {
                    player.rate = self.rate
                }
                state = "playing"
            }
            return
        }

        teardown()
        configureAudioSession()

        self.player = player
        self.source = source
        self.sourceKey = key
        self.shouldLoop = loop
        self.ownsPlayer = false
        self.stoppedByFacade = false

        if let rate, rate > 0 {
            self.rate = Self.clamped(rate)
            player.defaultRate = self.rate
        } else {
            self.rate = player.defaultRate
        }

        if let item = player.currentItem {
            observe(item: item)
        }

        if autoplay {
            player.play()
            if self.rate != 1 {
                player.rate = self.rate
            }
            state = "playing"
        } else {
            state = "paused"
        }

        notifySlotChanged()
    }

    /// True when `player` is the surface the facade currently drives.
    func isAdopted(_ player: AVPlayer) -> Bool {
        self.player === player
    }

    /// True when a surface still mostly on screen may take the shared
    /// slot without crossing a threshold: nothing holds it (no adopted
    /// surface, no headless playback) and it was not emptied by an
    /// explicit `stop()`.
    var isReclaimable: Bool {
        player == nil && !stoppedByFacade
    }

    /// Drop `player` if it is the adopted one — its page left the screen
    /// or its surface is going away. Other players are untouched.
    func release(player: AVPlayer) {
        guard isAdopted(player) else { return }
        teardown()
        state = "idle"
        notifySlotChanged()
    }

    func pause() {
        guard let player = player, state == "playing" else { return }
        player.pause()
        state = "paused"
    }

    func resume() {
        guard let player = player else { return }
        if state == "ended" {
            player.seek(to: .zero)
        }
        player.defaultRate = self.rate
        player.play()
        if self.rate != 1 {
            player.rate = self.rate
        }
        state = "playing"
    }

    func stop() {
        teardown()
        state = "idle"
        stoppedByFacade = true
        notifySlotChanged()
    }

    func seek(to seconds: Double) {
        guard let player = player else { return }
        let time = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        player.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
        if state == "ended" {
            state = "paused"
        }
    }

    func setVolume(_ volume: Float) {
        player?.volume = max(0, min(1, volume))
    }

    func getStatus() -> [String: Any] {
        var position = 0.0
        var duration = 0.0

        if let player = player {
            let current = player.currentTime().seconds
            if current.isFinite {
                position = current
            }
            if let itemDuration = player.currentItem?.duration.seconds, itemDuration.isFinite {
                duration = itemDuration
            }
        }

        return [
            "state": state,
            "position": position,
            "duration": duration,
            "source": source ?? "",
        ]
    }

    private func notifySlotChanged() {
        NotificationCenter.default.post(name: Self.slotDidChange, object: self)
    }

    // MARK: - Helpers

    private static let forbiddenHeaderNames: Set<String> = [
        "host",
        "connection",
        "content-length",
        "transfer-encoding",
        "range",
        "accept-encoding",
    ]

    /// True for headers that carry credentials and must stay scoped to the
    /// source origin.
    static func isSensitiveHeader(_ name: String) -> Bool {
        switch name.lowercased() {
        case "authorization", "cookie", "proxy-authorization":
            return true
        default:
            return false
        }
    }

    /// True when `targetURL` is trusted to receive sensitive headers from
    /// `sourceURL`: exact same http(s) scheme, host, and effective port, or a
    /// same-host upgrade from http (port 80) to https (port 443).
    static func shouldSendSensitiveHeaders(from sourceURL: URL?, to targetURL: URL) -> Bool {
        guard let sourceURL,
              let sourceScheme = sourceURL.scheme?.lowercased(),
              let targetScheme = targetURL.scheme?.lowercased(),
              (sourceScheme == "http" || sourceScheme == "https"),
              (targetScheme == "http" || targetScheme == "https"),
              let sourceHost = sourceURL.host, !sourceHost.isEmpty,
              let targetHost = targetURL.host, !targetHost.isEmpty else {
            return false
        }

        guard sourceHost.caseInsensitiveCompare(targetHost) == .orderedSame else {
            return false
        }

        let sourcePort = sourceURL.port ?? (sourceScheme == "https" ? 443 : 80)
        let targetPort = targetURL.port ?? (targetScheme == "https" ? 443 : 80)

        if sourceScheme == targetScheme && sourcePort == targetPort {
            return true
        }

        if sourceScheme == "http" && sourcePort == 80 && targetScheme == "https" && targetPort == 443 {
            return true
        }

        return false
    }

    /// Build an `AVPlayerItem` for `source`, scoping custom HTTP headers on
    /// `AVURLAsset` for http(s) URLs. `User-Agent` goes through
    /// `AVURLAssetHTTPUserAgentKey` and `Cookie` is converted into host-only
    /// `HTTPCookie` entries on `AVURLAssetHTTPCookiesKey` so `AVPlayer` does
    /// not send cookies to other hosts across redirects or HLS playlists.
    static func makePlayerItem(
        source: String,
        headers: [String: String] = [:]
    ) -> AVPlayerItem? {
        guard let url = resolveURL(source) else { return nil }

        let scheme = url.scheme?.lowercased()
        let sanitized = parseHeaders(headers)
        guard !url.isFileURL, (scheme == "http" || scheme == "https"), !sanitized.isEmpty else {
            return AVPlayerItem(asset: AVURLAsset(url: url))
        }

        var userAgent: String?
        var cookieParts: [String] = []
        var remainingHeaders: [String: String] = [:]

        for (key, value) in sanitized {
            switch key.lowercased() {
            case "user-agent":
                let trimmed = trimHTTPWhitespace(value)
                if !trimmed.isEmpty {
                    userAgent = trimmed
                }
            case "cookie":
                cookieParts.append(value)
            default:
                remainingHeaders[key] = value
            }
        }

        var options: [String: Any] = [:]

        if let userAgent {
            options[AVURLAssetHTTPUserAgentKey] = userAgent
        }

        if !cookieParts.isEmpty, let host = url.host, !host.isEmpty, !host.hasPrefix(".") {
            let cookies = parseCookies(
                cookieParts.joined(separator: "; "),
                host: host,
                isSecure: scheme == "https"
            )
            if !cookies.isEmpty {
                options[AVURLAssetHTTPCookiesKey] = cookies
            }
        }

        if !remainingHeaders.isEmpty {
            options["AVURLAssetHTTPHeaderFieldsKey"] = remainingHeaders
        }

        let asset = AVURLAsset(
            url: url,
            options: options.isEmpty ? nil : options
        )
        return AVPlayerItem(asset: asset)
    }

    /// Parse HTTP headers passed either as a dictionary (bridge call) or a
    /// JSON-encoded string (EDGE element prop), dropping invalid RFC 9110
    /// names, forbidden transport headers, and invalid or non-ASCII values.
    static func parseHeaders(_ raw: Any?) -> [String: String] {
        if let dict = raw as? [String: String] {
            var out: [String: String] = [:]
            for (rawKey, rawValue) in dict.sorted(by: { $0.key < $1.key }) {
                guard let (key, value) = sanitizeHeader(name: rawKey, value: rawValue) else {
                    continue
                }
                replaceCaseInsensitive(&out, key: key, value: value)
            }
            return out
        }
        if let dict = raw as? [String: Any] {
            var out: [String: String] = [:]
            for (rawKey, rawValue) in dict.sorted(by: { $0.key < $1.key }) {
                guard !(rawValue is NSNull),
                      !(rawValue is [Any]),
                      !(rawValue is [String: Any]) else {
                    continue
                }
                let stringValue: String
                if let s = rawValue as? String {
                    stringValue = s
                } else {
                    stringValue = "\(rawValue)"
                }
                guard let (key, value) = sanitizeHeader(name: rawKey, value: stringValue) else {
                    continue
                }
                replaceCaseInsensitive(&out, key: key, value: value)
            }
            return out
        }
        if let json = raw as? String, !json.isEmpty,
           let data = json.data(using: .utf8),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            return parseHeaders(obj)
        }
        return [:]
    }

    private static func replaceCaseInsensitive(_ dict: inout [String: String], key: String, value: String) {
        if let existing = dict.keys.first(where: { $0.caseInsensitiveCompare(key) == .orderedSame }),
           existing != key {
            dict.removeValue(forKey: existing)
        }
        dict[key] = value
    }

    private static func sanitizeHeader(name rawName: String, value rawValue: String) -> (String, String)? {
        let name = trimHTTPWhitespace(rawName)
        guard isValidHeaderName(name),
              !forbiddenHeaderNames.contains(name.lowercased()) else {
            return nil
        }

        let value = trimHTTPWhitespace(rawValue)
        for scalar in value.unicodeScalars {
            let v = scalar.value
            if v == 0x09 { continue }
            if v < 0x20 || v >= 0x7F {
                return nil
            }
        }

        return (name, value)
    }

    private static func trimHTTPWhitespace(_ string: String) -> String {
        var scalars = string.unicodeScalars[...]
        while let first = scalars.first, first.value == 0x20 || first.value == 0x09 {
            scalars = scalars.dropFirst()
        }
        while let last = scalars.last, last.value == 0x20 || last.value == 0x09 {
            scalars = scalars.dropLast()
        }
        return String(scalars)
    }

    private static func isValidHeaderName(_ name: String) -> Bool {
        guard !name.isEmpty else { return false }
        for scalar in name.unicodeScalars {
            let v = scalar.value
            let isAlphaNum = (v >= 0x30 && v <= 0x39)
                || (v >= 0x41 && v <= 0x5A)
                || (v >= 0x61 && v <= 0x7A)
            if isAlphaNum { continue }
            switch v {
            case 0x21, 0x23, 0x24, 0x25, 0x26, 0x27, 0x2A, 0x2B,
                 0x2D, 0x2E, 0x5E, 0x5F, 0x60, 0x7C, 0x7E:
                continue
            default:
                return false
            }
        }
        return true
    }

    private static func parseCookies(_ headerValue: String, host: String, isSecure: Bool) -> [HTTPCookie] {
        var cookies: [HTTPCookie] = []
        for pair in headerValue.split(separator: ";") {
            let trimmedPair = trimHTTPWhitespace(String(pair))
            guard !trimmedPair.isEmpty,
                  let eqIndex = trimmedPair.firstIndex(of: "=") else {
                continue
            }
            let name = trimHTTPWhitespace(String(trimmedPair[..<eqIndex]))
            let value = trimHTTPWhitespace(String(trimmedPair[trimmedPair.index(after: eqIndex)...]))
            guard !name.isEmpty else { continue }

            var properties: [HTTPCookiePropertyKey: Any] = [
                .domain: host,
                .path: "/",
                .name: name,
                .value: value,
            ]
            if isSecure {
                properties[.secure] = "TRUE"
            }
            if let cookie = HTTPCookie(properties: properties) {
                cookies.append(cookie)
            }
        }
        return cookies
    }

    static func makeSourceKey(source: String, headers: [String: String]) -> String {
        if headers.isEmpty {
            return source
        }
        let sortedPairs = headers.sorted { $0.key < $1.key }.map { [$0.key, $0.value] }
        if let data = try? JSONSerialization.data(withJSONObject: sortedPairs, options: []),
           let encoded = String(data: data, encoding: .utf8) {
            return "\(source)\u{0}\(encoded)"
        }
        let escaped = sortedPairs.map { pair in
            let k = pair[0].addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? pair[0]
            let v = pair[1].addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? pair[1]
            return "\(k)=\(v)"
        }.joined(separator: "&")
        return "\(source)\u{0}\(escaped)"
    }

    /// Set the playback audio session category before playing (mirrors the
    /// microphone plugin's use of AVAudioSession.sharedInstance()).
    private var audioSessionConfigured = false

    func configureAudioSession() {
        // Once per process: re-activating the session on every adoption
        // (each page of a feed) is a visible hitch for the player already
        // rendering.
        guard !audioSessionConfigured else { return }
        audioSessionConfigured = true
        do {
            try AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
            try AVAudioSession.sharedInstance().setActive(true, options: .notifyOthersOnDeactivation)
        } catch {
            print("🎬 MediaPlayer: failed to configure audio session: \(error.localizedDescription)")
        }
    }

    /// Headless playback can follow anything that changed the audio session,
    /// such as a recording, which leaves it inactive (and on older
    /// microphone plugins, playing out of the earpiece), so it puts the
    /// session back to playback each time it starts.
    private func activateForPlayback() {
        let session = AVAudioSession.sharedInstance()

        do {
            if session.category != .playback {
                try session.setCategory(.playback, mode: .moviePlayback)
            }
            try session.setActive(true, options: .notifyOthersOnDeactivation)
        } catch {
            print("🎬 MediaPlayer: failed to activate audio session: \(error.localizedDescription)")
        }
    }

    /// Resolve a source string (http(s) URL, file:// URL, or bare file path)
    /// to a playable URL.
    static func resolveURL(_ source: String) -> URL? {
        if source.hasPrefix("http://") || source.hasPrefix("https://") || source.hasPrefix("file://") {
            return URL(string: source)
        }

        if source.hasPrefix("/") {
            return URL(fileURLWithPath: source)
        }

        return URL(string: source)
    }

    // MARK: - Observation & events

    private func observe(item: AVPlayerItem) {
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            self?.handleEnded()
        }

        failObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] notification in
            let error = notification.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
            self?.handleError(message: error?.localizedDescription ?? "Playback failed")
        }

        statusObservation = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            if item.status == .failed {
                self?.handleError(message: item.error?.localizedDescription ?? "Failed to load media")
            }
        }
    }

    private func handleEnded() {
        if shouldLoop {
            player?.seek(to: .zero)
            player?.play()
            return
        }

        state = "ended"

        let payload: [String: Any] = ["source": source ?? ""]
        print("📤 Dispatching PlaybackEnded with source=\(source ?? "nil")")
        LaravelBridge.shared.send?("NativePHP\\MediaPlayer\\Events\\PlaybackEnded", payload)
    }

    private func handleError(message: String) {
        state = "error"
        dispatchError(source: source ?? "", message: message)
    }

    private func dispatchError(source: String, message: String) {
        let payload: [String: Any] = [
            "source": source,
            "message": message,
        ]
        print("📤 Dispatching PlaybackError with source=\(source), message=\(message)")
        LaravelBridge.shared.send?("NativePHP\\MediaPlayer\\Events\\PlaybackError", payload)
    }

    private func teardown() {
        if let endObserver = endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
        if let failObserver = failObserver {
            NotificationCenter.default.removeObserver(failObserver)
        }
        endObserver = nil
        failObserver = nil
        statusObservation?.invalidate()
        statusObservation = nil

        player?.pause()
        if ownsPlayer {
            player?.replaceCurrentItem(with: nil)
        }
        player = nil
        source = nil
        sourceKey = nil
        shouldLoop = false
        ownsPlayer = true
    }
}
