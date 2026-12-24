import AVFoundation
import AVKit
import SwiftUI
import UIKit

/// Renderer for the `video_player` element type. Registered by the generated
/// `PluginRendererRegistration` via `SwiftUIRendererRegistry.shared.register`
/// (declared under `components[].ios_renderer` in the plugin manifest).
///
/// Layout (width / height / aspect) is applied by core's `NodeView` modifier
/// stack around this view, so the renderer only draws the video surface.
///
/// Each surface owns its `AVPlayer`, loaded as soon as the surface exists so
/// a page that scrolls in starts instantly. `autoplay` means "play while
/// mostly on screen": inside a scroll view the surface measures how much
/// of it is inside the scroll viewport, plays at half or more, pauses
/// below that, and rewinds only once it is fully off screen — a feed pager
/// needs no coordination, and nothing in core mediates. Outside a scroll
/// view the surface counts as visible.
///
/// Visibility is measured from geometry BEFORE the surface does anything:
/// a freshly pre-rendered neighbour that assumed it was visible would
/// adopt the shared player slot and pause the page actually being
/// watched, then pause itself once it learned better — leaving the feed
/// frozen on a poster frame.
///
/// The playing surface is adopted by `MediaPlayerManager`, so the PHP
/// `MediaPlayer` facade drives on-screen playback and PlaybackEnded /
/// PlaybackError fire for element playback too.
struct MediaPlayerVideoRenderer: View {
    let node: NativeUINode

    @StateObject private var model = MediaPlayerSurfaceModel()

    var body: some View {
        let p = node.props
        let src = p.getString("src")
        let controls = p.getBool("controls", default: true)
        let autoplay = p.getBool("autoplay")
        let loop = p.getBool("loop")
        let muted = p.getBool("muted")
        // 1 contain (default), 2 cover, 3 fill — the Image `fit` contract.
        let fit = p.getInt("fit", default: 1)
        let poster = p.getString("poster")
        let rate = p.getFloat("rate", default: 0)
        let pip = p.getBool("pip", default: false)
        let effectivePip = pip && MediaPlayerManager.supportsBackgroundAudioPip
        let headersJson = p.getString("headers")

        ZStack {
            Color.black

            // Poster permanently underneath. The layer above is transparent
            // until it holds a frame (and again whenever it is detached), so
            // the still shows instead of black without any swap logic.
            if !poster.isEmpty {
                MediaPlayerPosterView(poster: poster, source: src, headersJson: headersJson, fit: fit)
            }

            if let player = model.player {
                if controls {
                    // AVKit's AVPlayerViewController measures nothing, so a
                    // transparent, touch-transparent probe the same size
                    // reports visibility for it — otherwise the surface is
                    // never adopted and autoplay, looping, events and the
                    // facade all go dead.
                    MediaPlayerInlineControlsSurface(
                        player: player,
                        gravity: Self.gravity(for: fit),
                        pip: effectivePip
                    )
                    .overlay(
                        MediaPlayerVisibilityProbe(onVisibleFraction: { fraction in model.setVisibleFraction(fraction) })
                            .allowsHitTesting(false)
                    )
                } else {
                    // Bare surface — no transport chrome. Developers overlay
                    // their own Element UI and drive playback via the facade.
                    // The layer only gets the player while the surface is at
                    // least partly on screen (or actively in PiP). A player
                    // buffers fine without a layer; attaching one creates a
                    // video pipeline, and doing that for an off-screen
                    // neighbour blanks the page the user is watching for a frame.
                    MediaPlayerBareSurface(
                        player: model.attached ? player : nil,
                        gravity: Self.gravity(for: fit),
                        pip: effectivePip,
                        onReadyForDisplay: { ready in model.layerReady(ready) },
                        onVisibleFraction: { fraction in model.setVisibleFraction(fraction) },
                        onPipControllerChange: { controller in model.setPipController(controller) }
                    )
                }
            }
        }
        .task(id: "\(src)|\(autoplay)|\(loop)|\(muted)|\(controls)|\(poster.isEmpty)|\(rate)|\(pip)|\(headersJson)") {
            // Gate the first play() on the layer holding a frame only when
            // there is a poster to reveal from; AVKit's player controller never
            // reports readiness, so it is never gated.
            model.sync(
                src: src,
                autoplay: autoplay,
                loop: loop,
                muted: muted,
                gated: !controls && !poster.isEmpty,
                rate: rate,
                pip: effectivePip,
                headersJson: headersJson
            )
        }
        .onDisappear {
            model.surfaceGone()
        }
    }
}

/// Loads and displays the poster image behind a video surface. Uses
/// `URLSession` with custom HTTP headers for remote URLs so protected
/// poster endpoints authenticate with the same headers as the video source,
/// while scoping sensitive headers to the source origin across redirects.
private struct MediaPlayerPosterView: View {
    let poster: String
    let source: String
    let headersJson: String
    let fit: Int

    @State private var image: UIImage?

    var body: some View {
        Group {
            if let image {
                if fit == 3 {
                    Image(uiImage: image)
                        .resizable()
                } else {
                    Image(uiImage: image)
                        .resizable()
                        .aspectRatio(contentMode: fit == 2 ? .fill : .fit)
                }
            } else {
                Color.black
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .clipped()
        .accessibilityHidden(true)
        .task(id: "\(poster)|\(headersJson)|\(source)") {
            image = nil
            guard let posterURL = MediaPlayerManager.resolveURL(poster) else { return }

            if posterURL.isFileURL {
                let path = posterURL.path
                let loaded = await Task.detached(priority: .userInitiated) {
                    UIImage(contentsOfFile: path)
                }.value
                guard !Task.isCancelled else { return }
                image = loaded
                return
            }

            let scheme = posterURL.scheme?.lowercased()
            guard scheme == "http" || scheme == "https" else { return }

            let headers = MediaPlayerManager.parseHeaders(headersJson)
            let sourceURL = MediaPlayerManager.resolveURL(source)
            var request = URLRequest(url: posterURL)
            request.httpShouldHandleCookies = false
            PosterRedirectDelegate.applyHeaders(headers, from: sourceURL, to: posterURL, on: &request)

            let delegate = PosterRedirectDelegate(sourceURL: sourceURL, headers: headers)

            do {
                let (data, response) = try await URLSession.shared.data(for: request, delegate: delegate)
                guard !Task.isCancelled else { return }
                if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
                    return
                }
                let decoded = await Task.detached(priority: .userInitiated) {
                    UIImage(data: data)
                }.value
                guard !Task.isCancelled else { return }
                image = decoded
            } catch {
                // Ignore cancellation and transient network errors; black placeholder remains.
            }
        }
    }
}

/// Filters sensitive headers on every HTTP redirect hop when loading a poster.
private final class PosterRedirectDelegate: NSObject, URLSessionTaskDelegate {
    private let sourceURL: URL?
    private let headers: [String: String]

    init(sourceURL: URL?, headers: [String: String]) {
        self.sourceURL = sourceURL
        self.headers = headers
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        var redirected = request
        redirected.httpShouldHandleCookies = false
        Self.applyHeaders(headers, from: sourceURL, to: redirected.url, on: &redirected)
        completionHandler(redirected)
    }

    static func applyHeaders(
        _ headers: [String: String],
        from sourceURL: URL?,
        to targetURL: URL?,
        on request: inout URLRequest
    ) {
        if let existing = request.allHTTPHeaderFields {
            for key in existing.keys where MediaPlayerManager.isSensitiveHeader(key) {
                request.setValue(nil, forHTTPHeaderField: key)
            }
        }
        request.setValue(nil, forHTTPHeaderField: "Authorization")
        request.setValue(nil, forHTTPHeaderField: "Cookie")
        request.setValue(nil, forHTTPHeaderField: "Proxy-Authorization")

        let allowSensitive: Bool
        if let targetURL {
            allowSensitive = MediaPlayerManager.shouldSendSensitiveHeaders(from: sourceURL, to: targetURL)
        } else {
            allowSensitive = false
        }

        for (key, value) in headers {
            if MediaPlayerManager.isSensitiveHeader(key) && !allowSensitive {
                continue
            }
            request.setValue(value, forHTTPHeaderField: key)
        }
    }
}

extension MediaPlayerVideoRenderer {
    static func gravity(for fit: Int) -> AVLayerVideoGravity {
        switch fit {
        case 2: return .resizeAspectFill
        case 3: return .resize
        default: return .resizeAspect
        }
    }
}

/// Holds the AVPlayer for one `video_player` node across re-renders.
private final class MediaPlayerSurfaceModel: ObservableObject {
    @Published var player: AVPlayer?
    /// Whether the player is attached to the on-screen layer (partly
    /// visible or more). Off-screen surfaces keep buffering without one.
    @Published var attached = false

    private var configuredSource: String = ""
    private var configuredKey: String = ""
    private var configuredHeaders: [String: String] = [:]
    private var configuredRate: Float = 0
    private var autoplay = false
    private var loop = false
    private var rate: Float = 0
    private var pip = false
    private weak var pipController: AVPictureInPictureController?
    /// Fraction of the surface inside its scroll viewport. Unknown until
    /// the first layout — nothing plays before it is measured.
    private var visibleFraction: Double?
    private var playing = false
    /// Bare surface with a poster: the poster is covered by the layer, so
    /// play() waits for the layer to hold frame 0 — otherwise the still
    /// would hide a running clip and the reveal would cut mid-motion.
    private var gated = false
    /// Live `isReadyForDisplay` of the attached layer (false while detached).
    private var layerLive = false
    /// adopt() ran with play held back; start on the next ready edge.
    private var playWhenReady = false
    private var readyFallback: DispatchWorkItem?
    private var slotObserver: NSObjectProtocol?

    init() {
        // Visibility samples are suppressed while the fraction is unchanged,
        // so a surface that settled before its neighbour let go would never
        // get another look. The manager announces every change of hands;
        // reassess then, off the posting stack so an adopt() inside one
        // surface's apply() never re-enters another's.
        slotObserver = NotificationCenter.default.addObserver(
            forName: MediaPlayerManager.slotDidChange, object: nil, queue: nil
        ) { [weak self] _ in
            DispatchQueue.main.async { self?.reassess() }
        }
    }

    deinit {
        if let slotObserver {
            NotificationCenter.default.removeObserver(slotObserver)
        }
    }

    func sync(
        src: String,
        autoplay: Bool,
        loop: Bool,
        muted: Bool,
        gated: Bool,
        rate: Float = 0,
        pip: Bool = false,
        headersJson: String = ""
    ) {
        guard !src.isEmpty else { return }

        self.autoplay = autoplay
        self.loop = loop
        self.gated = gated
        self.rate = rate
        self.pip = pip && MediaPlayerManager.supportsBackgroundAudioPip

        let headers = MediaPlayerManager.parseHeaders(headersJson)
        let key = MediaPlayerManager.makeSourceKey(source: src, headers: headers)
        if player == nil || key != configuredKey {
            if let old = player {
                if let controller = pipController, controller.isPictureInPictureActive {
                    MediaPlayerManager.shared.endPip(controller)
                }
                MediaPlayerManager.shared.release(player: old)
            }
            configuredSource = src
            configuredKey = key
            configuredHeaders = headers
            playing = false
            playWhenReady = false
            readyFallback?.cancel()

            player = makePlayer(src: src, headers: headers)
        } else {
            configuredHeaders = headers
        }

        player?.isMuted = muted
        if rate != configuredRate {
            if rate > 0 {
                let clamped = MediaPlayerManager.clamped(rate)
                player?.defaultRate = clamped
                if let player, MediaPlayerManager.shared.isAdopted(player) {
                    MediaPlayerManager.shared.setRate(clamped)
                }
            } else if configuredRate > 0 {
                player?.defaultRate = 1.0
                if let player, MediaPlayerManager.shared.isAdopted(player) {
                    MediaPlayerManager.shared.setRate(1.0)
                }
            }
            configuredRate = rate
        }
        apply()
    }

    func setPipController(_ controller: AVPictureInPictureController?) {
        pipController = controller
        if pip, let controller, let player, MediaPlayerManager.shared.isAdopted(player) {
            MediaPlayerManager.shared.registerPipController(controller)
        }
    }

    func setVisibleFraction(_ fraction: Double) {
        let was = visibleFraction
        visibleFraction = fraction

        if fraction > 0, let player {
            MediaPlayerManager.shared.clearPipSurfaceGone(for: player)
        }

        if let player, MediaPlayerManager.shared.isPipActive(for: player) {
            if !attached {
                attached = true
            }
            return
        }

        let onScreen = fraction >= Self.attachAt
        if attached != onScreen {
            attached = onScreen
        }
        // Act on a change of state, not on every layout tick.
        let wasShown = (was ?? 0) >= Self.playAt
        let wasHidden = (was ?? 0) < Self.pauseBelow
        let wasGone = was == nil || was == 0
        let transition = wasShown != (fraction >= Self.playAt) || wasHidden != (fraction < Self.pauseBelow) || wasGone != (fraction == 0)
        reassess(transition: transition)
    }

    /// Runs on every visibility sample and whenever the shared slot changes
    /// hands. A neighbour crossing the threshold adopts the slot and the
    /// manager pauses this player — not this model — so first notice that.
    /// Then reclaim if this surface is still (or again) the one mostly on
    /// screen and the slot is free because that neighbour dropped back
    /// below the crossover without this one ever leaving. An explicit
    /// `stop()` from PHP leaves the slot empty but not reclaimable.
    private func reassess(transition: Bool = false) {
        guard let player, let fraction = visibleFraction else { return }

        if playing, !MediaPlayerManager.shared.isAdopted(player) {
            playing = false
            playWhenReady = false
            readyFallback?.cancel()
        }

        let pipActive = MediaPlayerManager.shared.isPipActive(for: player)
        let onScreen = fraction >= Self.attachAt || pipActive
        if attached != onScreen {
            attached = onScreen
        }

        let shouldRelease = playing && fraction < Self.pauseBelow && !pipActive
        let reclaim = !playing && fraction >= Self.playAt && MediaPlayerManager.shared.isReclaimable
        if transition || reclaim || shouldRelease {
            apply()
        }
    }

    /// The hand-off happens at the crossover, like Instagram's feed: the
    /// incoming page starts as soon as it is ~45% on screen, and that is the
    /// moment the outgoing page (now ~55% and shrinking) pauses. One
    /// threshold for both directions, so a drag that wobbles never has two
    /// pages playing or none.
    static let playAt = 0.45
    static let pauseBelow = 0.45
    static let attachAt = 0.01

    /// The attached layer's readiness edge. On the rising edge, start a
    /// playback that was held back waiting for frame 0.
    func layerReady(_ ready: Bool) {
        layerLive = ready
        guard ready, playWhenReady else { return }
        playWhenReady = false
        readyFallback?.cancel()
        startHeldPlayback()
    }

    private func startHeldPlayback() {
        guard let player, playing, MediaPlayerManager.shared.isAdopted(player) else { return }
        MediaPlayerManager.shared.startHeldAutoplay(player: player)
    }

    /// Half or more on screen → adopt (the facade drives this surface) and
    /// honour autoplay — but with a poster to reveal from, hold play() until
    /// the layer holds a frame, so the reveal always lands on a paused
    /// frame 0 and never on a clip already in motion. Less than half → let
    /// go and pause where it is. Fully off screen → rewind, so it starts
    /// clean when it scrolls back in and the rewind is never seen mid-swipe.
    private func apply() {
        guard let player, let fraction = visibleFraction else { return }

        if fraction >= Self.playAt {
            if !playing {
                playing = true
                // The page being watched may buffer as far as it likes; a
                // neighbour only holds a short lead so several of them
                // don't starve it on a slow connection.
                player.currentItem?.preferredForwardBufferDuration = 0
                let holdPlay = autoplay && gated && !layerLive
                MediaPlayerManager.shared.adopt(
                    player: player,
                    source: configuredSource,
                    loop: loop,
                    autoplay: autoplay && !holdPlay,
                    rate: rate > 0 ? rate : nil,
                    pip: pip,
                    headers: configuredHeaders,
                    pipController: pip ? pipController : nil
                )
                if holdPlay {
                    playWhenReady = true
                    // A layer that never reports (failed decode, audio-only)
                    // must not leave the page silent: start regardless after
                    // a second.
                    let fallback = DispatchWorkItem { [weak self] in
                        guard let self, self.playWhenReady else { return }
                        self.playWhenReady = false
                        self.startHeldPlayback()
                    }
                    readyFallback = fallback
                    DispatchQueue.main.asyncAfter(deadline: .now() + 1.0, execute: fallback)
                }
            } else if MediaPlayerManager.shared.isAdopted(player) {
                MediaPlayerManager.shared.adopt(
                    player: player,
                    source: configuredSource,
                    loop: loop,
                    autoplay: false,
                    rate: rate > 0 ? rate : nil,
                    pip: pip,
                    headers: configuredHeaders,
                    pipController: pip ? pipController : nil
                )
            }
        } else if fraction < Self.pauseBelow {
            if MediaPlayerManager.shared.isPipActive(for: player) {
                return
            }
            if playing {
                playing = false
                playWhenReady = false
                readyFallback?.cancel()
                MediaPlayerManager.shared.release(player: player)
                player.pause()
            }
            if fraction == 0 {
                player.seek(to: .zero)
            }
        }
    }

    private func makePlayer(src: String, headers: [String: String]) -> AVPlayer? {
        guard let item = MediaPlayerManager.makePlayerItem(
            source: src,
            headers: headers
        ) else {
            return nil
        }

        // A short lead: enough to start instantly when the surface scrolls
        // in, small enough that four buffering neighbours don't starve the
        // page being watched. Lifted to "as much as you like" on adoption.
        item.preferredForwardBufferDuration = 1.5

        let player = AVPlayer(playerItem: item)
        player.automaticallyWaitsToMinimizeStalling = true
        if rate > 0 {
            player.defaultRate = MediaPlayerManager.clamped(rate)
        }
        return player
    }

    func surfaceGone() {
        guard let player else { return }
        if MediaPlayerManager.shared.isPipActive(for: player) {
            playing = false
            playWhenReady = false
            readyFallback?.cancel()
            visibleFraction = nil
            MediaPlayerManager.shared.markPipSurfaceGone(for: player)
            return
        }
        playing = false
        playWhenReady = false
        readyFallback?.cancel()
        visibleFraction = nil
        attached = false
        MediaPlayerManager.shared.release(player: player)
        player.pause()
    }
}

/// Inline AVPlayerViewController-backed surface for `controls=true`. Exposes
/// system transport controls, respects `fit` video gravity, and supports
/// Picture-in-Picture when `pip=true` and the host app opted into background
/// audio.
private struct MediaPlayerInlineControlsSurface: UIViewControllerRepresentable {
    let player: AVPlayer
    let gravity: AVLayerVideoGravity
    let pip: Bool

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let controller = AVPlayerViewController()
        let effectivePip = pip && MediaPlayerManager.supportsBackgroundAudioPip
        controller.showsPlaybackControls = true
        controller.player = player
        controller.videoGravity = gravity
        controller.allowsPictureInPicturePlayback = effectivePip
        controller.canStartPictureInPictureAutomaticallyFromInline = effectivePip
        controller.delegate = context.coordinator
        return controller
    }

    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {
        let effectivePip = pip && MediaPlayerManager.supportsBackgroundAudioPip
        MediaPlayerManager.shared.setInlinePipAllowed(effectivePip, for: uiViewController)
        if uiViewController.player !== player {
            uiViewController.player = player
        }
        if uiViewController.videoGravity != gravity {
            uiViewController.videoGravity = gravity
        }
        if !uiViewController.showsPlaybackControls {
            uiViewController.showsPlaybackControls = true
        }
        if uiViewController.allowsPictureInPicturePlayback != effectivePip {
            uiViewController.allowsPictureInPicturePlayback = effectivePip
        }
        if uiViewController.canStartPictureInPictureAutomaticallyFromInline != effectivePip {
            uiViewController.canStartPictureInPictureAutomaticallyFromInline = effectivePip
        }
    }

    final class Coordinator: NSObject, AVPlayerViewControllerDelegate {
        func playerViewControllerWillStartPictureInPicture(_ playerViewController: AVPlayerViewController) {
            MediaPlayerManager.shared.setInlinePipActive(true, for: playerViewController)
        }

        func playerViewController(
            _ playerViewController: AVPlayerViewController,
            failedToStartPictureInPictureWithError error: Error
        ) {
            MediaPlayerManager.shared.setInlinePipActive(false, for: playerViewController)
        }

        func playerViewControllerDidStopPictureInPicture(_ playerViewController: AVPlayerViewController) {
            MediaPlayerManager.shared.setInlinePipActive(false, for: playerViewController)
        }

        func playerViewController(
            _ playerViewController: AVPlayerViewController,
            restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
        ) {
            MediaPlayerManager.shared.handleInlinePipRestore(
                for: playerViewController.player,
                completionHandler: completionHandler
            )
        }
    }
}

/// Bare AVPlayerLayer-backed surface for `controls=false`. Using the layer
/// directly (rather than AVKit's VideoPlayer with hidden chrome) guarantees
/// no system controls, gestures, or status overlays intercept touches meant
/// for the developer's own overlaid Element UI.
private struct MediaPlayerBareSurface: UIViewRepresentable {
    let player: AVPlayer?
    let gravity: AVLayerVideoGravity
    let pip: Bool
    var onReadyForDisplay: ((Bool) -> Void)? = nil
    var onVisibleFraction: ((Double) -> Void)? = nil
    var onPipControllerChange: ((AVPictureInPictureController?) -> Void)? = nil

    func makeUIView(context: Context) -> MediaPlayerLayerView {
        let view = MediaPlayerLayerView()
        view.playerLayer.player = player
        view.playerLayer.videoGravity = gravity
        view.backgroundColor = .clear
        // Cover / fill overflow the frame; keep the crop inside it.
        view.clipsToBounds = true
        view.onReadyForDisplay = onReadyForDisplay
        view.onVisibleFraction = onVisibleFraction
        view.onPipControllerChange = onPipControllerChange
        view.configurePip(enabled: pip)
        return view
    }

    func updateUIView(_ uiView: MediaPlayerLayerView, context: Context) {
        if !uiView.isPipActive && uiView.playerLayer.player !== player {
            uiView.playerLayer.player = player
        }
        if uiView.playerLayer.videoGravity != gravity {
            uiView.playerLayer.videoGravity = gravity
        }
        uiView.onReadyForDisplay = onReadyForDisplay
        uiView.onVisibleFraction = onVisibleFraction
        uiView.onPipControllerChange = onPipControllerChange
        uiView.configurePip(enabled: pip)
    }
}

/// Transparent view that only measures. Overlaid on AVKit's `VideoPlayer`
/// (the `controls=true` surface) so both variants feed the same
/// visibility state machine.
private struct MediaPlayerVisibilityProbe: UIViewRepresentable {
    var onVisibleFraction: ((Double) -> Void)? = nil

    func makeUIView(context: Context) -> MediaPlayerVisibilityView {
        let view = MediaPlayerVisibilityView()
        view.backgroundColor = .clear
        view.isUserInteractionEnabled = false
        view.onVisibleFraction = onVisibleFraction
        return view
    }

    func updateUIView(_ uiView: MediaPlayerVisibilityView, context: Context) {
        uiView.onVisibleFraction = onVisibleFraction
    }
}

/// UIView that reports how much of itself is actually visible: inside the
/// window AND inside every clipping ancestor (a pager or scroll view
/// smaller than the screen clips its neighbours, and a clipped-away
/// neighbour must not count as on screen, adopt playback and pause the
/// page really being watched). Measured on a light timer in window
/// coordinates: SwiftUI's geometry only re-evaluates on layout passes and
/// its scroll-visibility callbacks proved unreliable across re-renders,
/// while a UIView's position in the window is always exact, scrolling
/// included.
class MediaPlayerVisibilityView: UIView {
    var onVisibleFraction: ((Double) -> Void)?

    private var visibilityTimer: Timer?
    private var lastFraction: Double = -1

    override func didMoveToWindow() {
        super.didMoveToWindow()
        visibilityTimer?.invalidate()
        visibilityTimer = nil
        guard window != nil else {
            report(0)
            return
        }
        // `.common` so it keeps firing while the scroll view is tracking.
        let timer = Timer(timeInterval: 1.0 / 20.0, repeats: true) { [weak self] _ in
            self?.measure()
        }
        RunLoop.main.add(timer, forMode: .common)
        visibilityTimer = timer
        measure()
    }

    private func measure() {
        guard let window, bounds.width > 0, bounds.height > 0 else {
            report(0)
            return
        }
        let inWindow = convert(bounds, to: window)

        // The region anything can be seen in: the window, narrowed by every
        // ancestor that clips its subviews (UIScrollView always does).
        var container = window.bounds
        var ancestor = superview
        while let view = ancestor, !container.isNull {
            if view.clipsToBounds || view.layer.masksToBounds {
                container = container.intersection(view.convert(view.bounds, to: window))
            }
            ancestor = view.superview
        }

        let shown = container.isNull ? CGRect.null : inWindow.intersection(container)
        // Against the smaller of the view and the container: a cover-fitted
        // surface is wider than the screen, and "fully on screen" must
        // still read as 1.
        let reference = container.isNull
            ? 0
            : min(inWindow.width * inWindow.height, container.width * container.height)
        let fraction = shown.isNull || reference <= 0 ? 0 : Double((shown.width * shown.height) / reference)
        report(min(1, max(0, fraction)))
    }

    private func report(_ fraction: Double) {
        // Quantise so steady scrolling doesn't spam the model; the state
        // machine only cares about a few thresholds anyway.
        let q = (fraction * 100).rounded() / 100
        guard q != lastFraction else { return }
        lastFraction = q
        onVisibleFraction?(q)
    }

    deinit {
        visibilityTimer?.invalidate()
    }
}

/// UIView whose backing layer is an AVPlayerLayer, so the video always
/// tracks the view's bounds without manual layout. Reports the layer's
/// `isReadyForDisplay` so a poster can be dropped exactly when the first
/// frame is drawable, manages an optional `AVPictureInPictureController`
/// when `pip` is enabled, and inherits the visibility measurement.
final class MediaPlayerLayerView: MediaPlayerVisibilityView {
    override class var layerClass: AnyClass { AVPlayerLayer.self }

    var playerLayer: AVPlayerLayer { layer as! AVPlayerLayer }

    var onReadyForDisplay: ((Bool) -> Void)?
    var onPipControllerChange: ((AVPictureInPictureController?) -> Void)?

    var isPipActive: Bool {
        if let pipController, pipController.isPictureInPictureActive {
            return true
        }
        if let player = playerLayer.player {
            return MediaPlayerManager.shared.isPipActive(for: player)
        }
        return false
    }

    private var readyObservation: NSKeyValueObservation?
    private var pipController: AVPictureInPictureController?
    private var pipEnabled = false

    override init(frame: CGRect) {
        super.init(frame: frame)
        readyObservation = playerLayer.observe(\.isReadyForDisplay, options: [.initial, .new]) { [weak self] layer, _ in
            let ready = layer.isReadyForDisplay
            DispatchQueue.main.async { self?.onReadyForDisplay?(ready) }
        }
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configurePip(enabled: Bool) {
        let effectiveEnabled = enabled && MediaPlayerManager.supportsBackgroundAudioPip
        let enabledChanged = pipEnabled != effectiveEnabled
        pipEnabled = effectiveEnabled

        guard effectiveEnabled, let player = playerLayer.player else {
            if let existing = pipController, !existing.isPictureInPictureActive {
                existing.canStartPictureInPictureAutomaticallyFromInline = false
                MediaPlayerManager.shared.unregisterPipController(existing)
                pipController = nil
                onPipControllerChange?(nil)
            }
            return
        }

        let isAdopted = MediaPlayerManager.shared.isAdopted(player)

        if let existing = pipController {
            if existing.canStartPictureInPictureAutomaticallyFromInline != isAdopted {
                existing.canStartPictureInPictureAutomaticallyFromInline = isAdopted
            }
            if enabledChanged {
                onPipControllerChange?(existing)
            }
            if isAdopted {
                MediaPlayerManager.shared.registerPipController(existing)
            } else {
                MediaPlayerManager.shared.unregisterPipController(existing)
            }
            return
        }

        if let controller = AVPictureInPictureController(playerLayer: playerLayer) {
            controller.canStartPictureInPictureAutomaticallyFromInline = isAdopted
            pipController = controller
            onPipControllerChange?(controller)
            if isAdopted {
                MediaPlayerManager.shared.registerPipController(controller)
            }
        }
    }

    deinit {
        if let pipController {
            MediaPlayerManager.shared.unregisterPipController(pipController)
        }
    }
}
