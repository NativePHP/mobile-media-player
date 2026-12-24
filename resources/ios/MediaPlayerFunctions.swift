import AVFoundation
import AVKit
import Foundation
import UIKit

// MARK: - MediaPlayer Function Namespace

/// Functions related to media playback operations
/// Namespace: "MediaPlayer.*"
enum MediaPlayerFunctions {

    // MARK: - MediaPlayer.Play

    /// Start or replace playback of a file path or URL on the shared player
    /// Parameters:
    ///   - source: string - File path or URL to play
    ///   - loop: (optional) boolean - Restart playback when the item ends (default: false)
    ///   - volume: (optional) float - Playback volume 0.0 - 1.0 (default: 1.0)
    ///   - rate: (optional) float - How fast it plays, 1.0 being normal speed (default: 1.0)
    ///   - position: (optional) float - Seconds in to start from (default: 0)
    ///   - headers: (optional) map<string,string> - Custom HTTP headers
    /// Returns:
    ///   - success: boolean - True if playback started
    /// Events:
    ///   - Fires "NativePHP\MediaPlayer\Events\PlaybackEnded" when playback finishes
    ///   - Fires "NativePHP\MediaPlayer\Events\PlaybackError" on failure
    class Play: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            guard let source = parameters["source"] as? String, !source.isEmpty else {
                throw BridgeError.invalidParameters("source is required")
            }

            let loop = MediaPlayerFunctions.boolParam(parameters["loop"], default: false)
            let volume = (parameters["volume"] as? NSNumber)?.floatValue ?? 1.0
            let rate = (parameters["rate"] as? NSNumber)?.floatValue ?? 1.0
            let position = (parameters["position"] as? NSNumber)?.doubleValue ?? 0
            let headers = MediaPlayerManager.parseHeaders(parameters["headers"])

            print("🎬 Starting media playback: \(source)")

            var success = false
            let semaphore = DispatchSemaphore(value: 0)

            DispatchQueue.main.async {
                success = MediaPlayerManager.shared.play(
                    source: source,
                    loop: loop,
                    volume: volume,
                    rate: rate,
                    position: position,
                    headers: headers
                )
                semaphore.signal()
            }

            _ = semaphore.wait(timeout: .now() + 2)

            return ["success": success]
        }
    }

    // MARK: - MediaPlayer.Pause

    /// Pause the current playback
    class Pause: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            print("⏸️ Pausing media playback")

            DispatchQueue.main.async {
                MediaPlayerManager.shared.pause()
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.Resume

    /// Resume paused playback
    class Resume: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            print("▶️ Resuming media playback")

            DispatchQueue.main.async {
                MediaPlayerManager.shared.resume()
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.Stop

    /// Stop playback and release the shared player
    class Stop: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            print("⏹️ Stopping media playback")

            DispatchQueue.main.async {
                MediaPlayerManager.shared.stop()
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.Seek

    /// Seek to a position in seconds
    /// Parameters:
    ///   - seconds: float - Position to seek to
    class Seek: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let seconds = (parameters["seconds"] as? NSNumber)?.doubleValue ?? 0

            DispatchQueue.main.async {
                MediaPlayerManager.shared.seek(to: seconds)
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.SetVolume

    /// Set playback volume
    /// Parameters:
    ///   - volume: float - Volume 0.0 - 1.0
    class SetVolume: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let volume = (parameters["volume"] as? NSNumber)?.floatValue ?? 1.0

            DispatchQueue.main.async {
                MediaPlayerManager.shared.setVolume(volume)
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.SetRate

    /// Set how fast playback goes
    /// Parameters:
    ///   - rate: float - 1.0 is normal speed, 2.0 twice as fast
    class SetRate: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            let rate = (parameters["rate"] as? NSNumber)?.floatValue ?? 1.0

            DispatchQueue.main.async {
                MediaPlayerManager.shared.setRate(rate)
            }

            return [:]
        }
    }

    // MARK: - MediaPlayer.GetStatus

    /// Get current playback status
    /// Returns:
    ///   - state: string - "idle", "playing", "paused", "ended" or "error"
    ///   - position: float - Current position in seconds
    ///   - duration: float - Item duration in seconds
    ///   - source: string - Currently loaded source ("" when idle)
    class GetStatus: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            var status: [String: Any] = [
                "state": "idle",
                "position": 0.0,
                "duration": 0.0,
                "source": "",
            ]

            let semaphore = DispatchSemaphore(value: 0)

            DispatchQueue.main.async {
                status = MediaPlayerManager.shared.getStatus()
                semaphore.signal()
            }

            _ = semaphore.wait(timeout: .now() + 2)

            return status
        }
    }

    // MARK: - MediaPlayer.Present

    /// Present a full-screen AVPlayerViewController from the root view
    /// controller. The user dismisses it natively (same presentation
    /// boilerplate as the browser / camera plugins).
    /// Parameters:
    ///   - source: string - File path or URL to play
    ///   - position: (optional) float - Seconds in to start from (default: 0)
    ///   - rate: (optional) float - Playback speed clamped to 0.25..4.0 (default: 1.0)
    ///   - pip: (optional) boolean - Allow Picture-in-Picture (default: false)
    ///   - headers: (optional) map<string,string> - Custom HTTP headers
    /// Returns:
    ///   - success: boolean - True if the player was presented
    class Present: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            guard let source = parameters["source"] as? String, !source.isEmpty else {
                throw BridgeError.invalidParameters("source is required")
            }

            guard MediaPlayerManager.resolveURL(source) != nil else {
                throw BridgeError.invalidParameters("Could not resolve source URL")
            }

            let position = (parameters["position"] as? Double)
                ?? (parameters["position"] as? NSNumber)?.doubleValue
                ?? 0
            let rate = (parameters["rate"] as? NSNumber)?.floatValue ?? 1.0
            let clampedRate = MediaPlayerManager.clamped(rate)
            let pip = MediaPlayerFunctions.boolParam(parameters["pip"], default: false)
            let headers = MediaPlayerManager.parseHeaders(parameters["headers"])

            print("🎬 Presenting full-screen player: \(source)")

            var success = false
            let semaphore = DispatchSemaphore(value: 0)

            DispatchQueue.main.async {
                // Don't fight the shared player for audio focus.
                MediaPlayerManager.shared.stop()
                MediaPlayerManager.shared.configureAudioSession()

                MediaPlayerManager.shared.closePresentedIfNeeded {
                    guard let topVC = MediaPlayerFunctions.topViewController() else {
                        print("❌ Failed to get root view controller")
                        semaphore.signal()
                        return
                    }

                    guard let item = MediaPlayerManager.makePlayerItem(
                        source: source,
                        headers: headers
                    ) else {
                        print("❌ Failed to create player item for source: \(source)")
                        semaphore.signal()
                        return
                    }

                    let player = AVPlayer(playerItem: item)
                    player.defaultRate = clampedRate

                    let playerVC = PresentedPlayerViewController(source: source, pip: pip)
                    playerVC.player = player
                    playerVC.modalPresentationStyle = .fullScreen
                    MediaPlayerManager.shared.registerPresentedController(playerVC)

                    if position > 0 {
                        player.seek(
                            to: CMTime(seconds: position, preferredTimescale: 600),
                            toleranceBefore: .zero,
                            toleranceAfter: .zero
                        )
                    }

                    topVC.present(playerVC, animated: true) {
                        player.play()
                        if clampedRate != 1.0 {
                            player.rate = clampedRate
                        }
                        success = true
                        semaphore.signal()
                    }
                }
            }

            _ = semaphore.wait(timeout: .now() + 2)

            return ["success": success]
        }
    }

    // MARK: - MediaPlayer.StartPip

    /// Enter Picture-in-Picture on the active PiP-capable player surface.
    /// Returns:
    ///   - success: boolean - True if PiP was started or is already active
    class StartPip: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            var success = false
            let semaphore = DispatchSemaphore(value: 0)

            DispatchQueue.main.async {
                success = MediaPlayerManager.shared.startPip()
                semaphore.signal()
            }

            _ = semaphore.wait(timeout: .now() + 2)

            return ["success": success]
        }
    }

    // MARK: - MediaPlayer.StopPip

    /// Exit Picture-in-Picture if currently active.
    /// Returns:
    ///   - success: boolean - True if PiP was stopped
    class StopPip: BridgeFunction {
        func execute(parameters: [String: Any]) throws -> [String: Any] {
            var success = false
            let semaphore = DispatchSemaphore(value: 0)

            DispatchQueue.main.async {
                success = MediaPlayerManager.shared.stopPip()
                semaphore.signal()
            }

            _ = semaphore.wait(timeout: .now() + 2)

            return ["success": success]
        }
    }

    // MARK: - Parameter & Presentation Helpers

    static func boolParam(_ value: Any?, default defaultValue: Bool) -> Bool {
        if let b = value as? Bool { return b }
        if let n = value as? NSNumber { return n.boolValue }
        if let s = value as? String {
            switch s.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
            case "true", "1":
                return true
            case "false", "0":
                return false
            default:
                return defaultValue
            }
        }
        return defaultValue
    }

    static func topViewController() -> UIViewController? {
        guard let windowScene = UIApplication.shared.connectedScenes
                .compactMap({ $0 as? UIWindowScene })
                .first(where: { $0.activationState == .foregroundActive })
                ?? UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
              let rootVC = windowScene.windows
                .first(where: { $0.isKeyWindow })?
                .rootViewController
                ?? windowScene.windows.first?.rootViewController else {
            return nil
        }

        var topVC = rootVC
        while let presented = topVC.presentedViewController {
            topVC = presented
        }
        return topVC
    }
}

/// The full-screen player behind MediaPlayer.Present. When it is dismissed it
/// reports where the viewer stopped as "...\PresentedPlayerClosed", so the app
/// can save progress and resume there next time. Supports Picture-in-Picture
/// without prematurely pausing or firing PresentedPlayerClosed while in PiP.
final class PresentedPlayerViewController: AVPlayerViewController, AVPlayerViewControllerDelegate {
    private let source: String
    private var finished = false
    private var reported = false
    private(set) var isInPip = false
    private var restoringFromPip = false
    private var endObserver: NSObjectProtocol?

    init(source: String, pip: Bool = false) {
        self.source = source
        super.init(nibName: nil, bundle: nil)
        let effectivePip = pip && MediaPlayerManager.supportsBackgroundAudioPip
        self.delegate = self
        self.allowsPictureInPicturePlayback = effectivePip
        self.canStartPictureInPictureAutomaticallyFromInline = effectivePip
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) is not supported")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: player?.currentItem,
            queue: .main
        ) { [weak self] _ in
            self?.finished = true
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)

        guard !isInPip, !restoringFromPip else { return }
        guard isBeingDismissed || presentingViewController == nil else { return }
        reportClosedIfNeeded()
    }

    // MARK: - AVPlayerViewControllerDelegate

    func playerViewControllerWillStartPictureInPicture(_ playerViewController: AVPlayerViewController) {
        isInPip = true
        MediaPlayerManager.shared.setPresentedControllerInPip(self, active: true)
    }

    func playerViewControllerDidStartPictureInPicture(_ playerViewController: AVPlayerViewController) {
        isInPip = true
    }

    func playerViewController(
        _ playerViewController: AVPlayerViewController,
        failedToStartPictureInPictureWithError error: Error
    ) {
        print("🎬 PresentedPlayerViewController: PiP failed to start: \(error.localizedDescription)")
        isInPip = false
        MediaPlayerManager.shared.setPresentedControllerInPip(self, active: false)
    }

    func playerViewControllerDidStopPictureInPicture(_ playerViewController: AVPlayerViewController) {
        isInPip = false
        MediaPlayerManager.shared.setPresentedControllerInPip(self, active: false)

        // If the user closed the PiP window instead of expanding back to
        // fullscreen, report closure now.
        if !restoringFromPip && presentingViewController == nil && view.window == nil {
            reportClosedIfNeeded()
        }
    }

    func playerViewController(
        _ playerViewController: AVPlayerViewController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        guard !reported else {
            completionHandler(false)
            return
        }

        if presentingViewController != nil {
            completionHandler(true)
            return
        }

        guard let topVC = MediaPlayerFunctions.topViewController(), topVC !== self else {
            completionHandler(false)
            return
        }

        restoringFromPip = true
        topVC.present(self, animated: true) { [weak self] in
            self?.restoringFromPip = false
            completionHandler(true)
        }
    }

    func closeFromPip() {
        closeAndDismiss()
    }

    func closeAndDismiss(completion: (() -> Void)? = nil) {
        isInPip = false
        restoringFromPip = false
        allowsPictureInPicturePlayback = false
        canStartPictureInPictureAutomaticallyFromInline = false
        reportClosedIfNeeded()
        player?.replaceCurrentItem(with: nil)
        player = nil

        if let presenter = presentingViewController {
            if isBeingDismissed {
                if let coordinator = transitionCoordinator {
                    coordinator.animate(alongsideTransition: nil) { _ in
                        completion?()
                    }
                } else {
                    completion?()
                }
            } else if isBeingPresented, let coordinator = transitionCoordinator {
                coordinator.animate(alongsideTransition: nil) { [weak self] _ in
                    if let presenter = self?.presentingViewController {
                        presenter.dismiss(animated: false, completion: completion)
                    } else {
                        completion?()
                    }
                }
            } else {
                presenter.dismiss(animated: false, completion: completion)
            }
        } else {
            completion?()
        }
    }

    private func reportClosedIfNeeded() {
        guard !reported else { return }
        reported = true

        let position = player?.currentTime().seconds ?? 0
        let duration = player?.currentItem?.duration.seconds ?? 0
        player?.pause()
        MediaPlayerManager.shared.unregisterPresentedController(self)

        let payload: [String: Any] = [
            "source": source,
            "position": position.isFinite ? position : 0,
            "duration": duration.isFinite ? duration : 0,
            "finished": finished,
        ]

        LaravelBridge.shared.send?("NativePHP\\MediaPlayer\\Events\\PresentedPlayerClosed", payload)
    }

    deinit {
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
        }
    }
}
