package com.nativephp.plugins.media_player

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.nativephp.mobile.utils.NativeActionCoordinator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference

/**
 * MediaPlayerManager owns the shared playback state used by the headless
 * `MediaPlayer.*` bridge functions and by the `video_player` element
 * renderer. Only one source plays at a time:
 *
 * - Headless playback runs through a Media3 ExoPlayer built by
 *   [MediaPlayerDataSource.buildExoPlayer], supporting HLS `.m3u8` and
 *   custom HTTP headers.
 * - Element playback (a Media3 Player owned by the `video_player`
 *   renderer) is "adopted" via [adoptElementPlayback], so facade calls
 *   (pause / resume / seek / volume / rate / status) drive the on-screen
 *   surface too.
 *
 * Fires "NativePHP\MediaPlayer\Events\PlaybackEnded" / "...\PlaybackError" /
 * "...\PresentedPlayerClosed" through NativeActionCoordinator.dispatchEvent.
 */
object MediaPlayerManager {

    private const val TAG = "MediaPlayerManager"

    private const val PLAYBACK_ENDED_EVENT = "NativePHP\\MediaPlayer\\Events\\PlaybackEnded"
    private const val PRESENTED_PLAYER_CLOSED_EVENT = "NativePHP\\MediaPlayer\\Events\\PresentedPlayerClosed"
    private const val PLAYBACK_ERROR_EVENT = "NativePHP\\MediaPlayer\\Events\\PlaybackError"

    private const val MIN_PIP_ASPECT = 0.42f
    private const val MAX_PIP_ASPECT = 2.38f

    private var headlessPlayer: ExoPlayer? = null
    private var headlessListener: Player.Listener? = null

    // Element playback adopted from the video_player renderer. Weak ref —
    // the Compose surface owns the player lifecycle, not us.
    private var elementPlayer: WeakReference<Player>? = null

    private var activityRef: WeakReference<FragmentActivity>? = null
    private var presentedActivityRef: WeakReference<FullscreenPlayerActivity>? = null

    @Volatile
    var source: String? = null
        private set

    @Volatile
    private var state: String = "idle"

    // Bumped whenever the shared slot changes hands (adopted, released,
    // stopped). Surfaces observe it so one that lost the slot to a
    // neighbour can take it back the moment the neighbour lets go,
    // without waiting for its own geometry to change.
    private val _adoptions = MutableStateFlow(0)
    val adoptions: StateFlow<Int> = _adoptions.asStateFlow()

    // The slot is empty because PHP asked (`stop()`), not because a
    // surface let go. Surfaces must not quietly resume after that; a
    // threshold crossing (or `play()`) starts things again.
    @Volatile
    private var stoppedByFacade = false

    // How fast playback goes, 1.0 being normal speed. Kept across play() calls until changed.
    @Volatile
    private var rate: Float = 1f

    // MARK: - Playback control

    /**
     * Start (or replace) headless playback of a file path or URL, from
     * [position] seconds in, at [rate] (1.0 = normal speed).
     * Must be invoked on the main looper.
     */
    fun play(
        activity: FragmentActivity,
        sourceToPlay: String,
        loop: Boolean,
        volume: Float,
        rate: Float = 1f,
        position: Double = 0.0,
        headers: Map<String, String> = emptyMap(),
    ): Boolean {
        release()

        activityRef = WeakReference(activity)
        closePresentedPlayer()

        val clampedVolume = volume.coerceIn(0f, 1f)
        val clampedRate = rate.coerceIn(0.25f, 4f)
        this.rate = clampedRate

        var player: ExoPlayer? = null
        return try {
            val playableUri = resolveUri(sourceToPlay)

            player = MediaPlayerDataSource.buildExoPlayer(activity, playableUri, headers)
            val exo = player

            var retriedAsHls = false
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (headlessPlayer !== exo) return
                    if (playbackState == Player.STATE_ENDED) {
                        onPlaybackEnded(sourceToPlay)
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (headlessPlayer !== exo) return
                    if (!playWhenReady && state == "playing") {
                        state = "paused"
                    } else if (playWhenReady && state == "paused") {
                        state = "playing"
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (headlessPlayer !== exo) return
                    if (isPlaying) {
                        state = "playing"
                    } else if (!exo.playWhenReady && state == "playing") {
                        state = "paused"
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (headlessPlayer !== exo) return
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        exo.seekToDefaultPosition()
                        exo.prepare()
                        return
                    }
                    if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && !retriedAsHls) {
                        retriedAsHls = true
                        val hlsItem = MediaItem.Builder()
                            .setUri(playableUri)
                            .setMimeType(MimeTypes.APPLICATION_M3U8)
                            .build()
                        if (position.isFinite() && position > 0.0) {
                            exo.setMediaItem(hlsItem, (position * 1000.0).toLong())
                        } else {
                            exo.setMediaItem(hlsItem)
                        }
                        exo.prepare()
                        return
                    }
                    onPlaybackError(sourceToPlay, error.message ?: "ExoPlayer error ${error.errorCodeName}")
                }
            }

            exo.addListener(listener)
            exo.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            exo.volume = clampedVolume
            exo.setPlaybackSpeed(clampedRate)

            val mediaItem = MediaItem.fromUri(playableUri)
            if (position.isFinite() && position > 0.0) {
                exo.setMediaItem(mediaItem, (position * 1000.0).toLong())
            } else {
                exo.setMediaItem(mediaItem)
            }
            exo.prepare()
            exo.playWhenReady = true

            headlessPlayer = exo
            headlessListener = listener
            source = sourceToPlay
            state = if (exo.playWhenReady) "playing" else "paused"
            stoppedByFacade = false
            _adoptions.update { it + 1 }

            Log.d(TAG, "🎬 Playing $sourceToPlay (loop=$loop, volume=$clampedVolume, rate=${this.rate}, position=$position)")
            true
        } catch (e: Exception) {
            Log.e(TAG, "❌ Failed to start playback: ${e.message}", e)
            runCatching { player?.release() }
            onPlaybackError(sourceToPlay, e.message ?: "Failed to start playback")
            false
        }
    }

    fun pause() {
        if (state != "playing") {
            return
        }

        try {
            activeSharedPlayer()?.pause()
            state = "paused"
        } catch (e: Exception) {
            Log.e(TAG, "❌ pause failed: ${e.message}")
        }
    }

    fun resume() {
        try {
            val player = activeSharedPlayer() ?: return
            if (state == "ended") {
                player.seekToDefaultPosition()
            }
            if (player.playbackState == Player.STATE_IDLE) {
                player.prepare()
            }
            player.play()
            state = if (player.playWhenReady) "playing" else "paused"
        } catch (e: Exception) {
            Log.e(TAG, "❌ resume failed: ${e.message}")
        }
    }

    fun stop() {
        release()
        state = "idle"
        stoppedByFacade = true
    }

    fun seek(seconds: Double) {
        val ms = (seconds * 1000.0).toLong().coerceAtLeast(0L)

        try {
            val player = activeSharedPlayer() ?: return
            if (state == "ended") {
                player.pause()
                state = "paused"
            }
            player.seekTo(ms)
        } catch (e: Exception) {
            Log.e(TAG, "❌ seek failed: ${e.message}")
        }
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)

        try {
            activeSharedPlayer()?.volume = clamped
        } catch (e: Exception) {
            Log.e(TAG, "❌ setVolume failed: ${e.message}")
        }
    }

    /**
     * Change how fast playback goes (1.0 = normal speed). A paused player
     * stays paused and picks the speed up when it resumes.
     */
    fun setRate(rate: Float) {
        this.rate = rate.coerceIn(0.25f, 4f)

        try {
            activeSharedPlayer()?.setPlaybackSpeed(this.rate)
        } catch (e: Exception) {
            Log.e(TAG, "❌ setRate failed: ${e.message}")
        }
    }

    fun getStatus(): Map<String, Any> {
        var position = 0.0
        var duration = 0.0

        try {
            val player = activeSharedPlayer()
            if (player != null) {
                position = player.currentPosition.coerceAtLeast(0L) / 1000.0
                val known = player.duration
                duration = if (known == C.TIME_UNSET) 0.0 else known.coerceAtLeast(0L) / 1000.0
            }
        } catch (e: Exception) {
            Log.e(TAG, "❌ getStatus failed: ${e.message}")
        }

        return mapOf(
            "state" to state,
            "position" to position,
            "duration" to duration,
            "source" to (source ?: "")
        )
    }

    // MARK: - Picture-in-Picture (scoped to FullscreenPlayerActivity)

    fun supportsPip(context: Context): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    fun computePipAspectRatio(player: Player?, fallbackPortrait: Boolean = false): Rational {
        val size = try {
            player?.videoSize
        } catch (_: Exception) {
            null
        }
        var width = size?.width ?: 0
        var height = size?.height ?: 0
        val pixelRatio = size?.pixelWidthHeightRatio ?: 1f

        if (width > 0 && height > 0) {
            if (pixelRatio.isFinite() && pixelRatio > 0f && pixelRatio != 1f) {
                width = (width * pixelRatio).toInt().coerceAtLeast(1)
            }
        } else {
            width = if (fallbackPortrait) 9 else 16
            height = if (fallbackPortrait) 16 else 9
        }

        val ratio = width.toFloat() / height.toFloat()
        return when {
            !ratio.isFinite() || ratio <= 0f -> Rational(16, 9)
            ratio < MIN_PIP_ASPECT -> Rational(42, 100)
            ratio > MAX_PIP_ASPECT -> Rational(238, 100)
            else -> Rational(width, height)
        }
    }

    fun startPip(): Boolean {
        return presentedActivityRef?.get()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?.enterPipMode() ?: false
    }

    fun stopPip(): Boolean {
        val presented = presentedActivityRef?.get()
            ?.takeIf { !it.isFinishing && !it.isDestroyed && isInPip(it) }
            ?: return false
        presented.closeFromPip()
        return true
    }

    fun closePresentedPlayer() {
        val presented = presentedActivityRef?.get()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?: return
        presented.closeImmediately()
    }

    internal fun attachPresentedActivity(activity: FullscreenPlayerActivity) {
        if (presentedActivityRef?.get() !== activity) {
            closePresentedPlayer()
        }
        presentedActivityRef = WeakReference(activity)
    }

    internal fun detachPresentedActivity(activity: FullscreenPlayerActivity) {
        if (presentedActivityRef?.get() === activity) {
            presentedActivityRef = null
        }
    }

    private fun isInPip(activity: Activity): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && activity.isInPictureInPictureMode

    // MARK: - Element (video_player renderer) adoption

    /**
     * Adopt an on-screen player as the shared playback, replacing any
     * headless playback (and any previously adopted surface, which is
     * paused first). Called by VideoPlayerRenderer once the surface is the
     * one that should be playing, so the PHP facade keeps controlling
     * on-screen playback and events fire for element playback too.
     */
    fun adoptElementPlayback(
        player: Player,
        sourceToPlay: String,
        activity: FragmentActivity?,
        playing: Boolean,
    ) {
        releaseHeadless()

        val previous = elementPlayer?.get()
        if (previous != null && previous !== player) {
            try {
                previous.pause()
            } catch (e: Exception) {
                // Ignore — the surface may already be released
            }
        }

        elementPlayer = WeakReference(player)
        if (activity != null) {
            activityRef = WeakReference(activity)
        }
        source = sourceToPlay
        state = if (playing) "playing" else "paused"
        stoppedByFacade = false
        _adoptions.update { it + 1 }

        Log.d(TAG, "🎬 Adopted element playback for $sourceToPlay (playing=$playing)")
    }

    /** True when [player] is the surface the facade currently drives. */
    fun isAdopted(player: Player): Boolean = elementPlayer?.get() === player

    /**
     * True when a surface still mostly on screen may take the shared slot
     * without crossing a threshold: nothing holds it (no adopted surface,
     * no headless playback) and it was not emptied by an explicit [stop].
     */
    fun isReclaimable(): Boolean =
        elementPlayer?.get() == null && headlessPlayer == null && !stoppedByFacade

    /**
     * Drop the adoption of [player] if it holds it — the surface left the
     * visible page or is being disposed. Other surfaces are untouched.
     */
    fun releaseElementPlayback(player: Player) {
        if (!isAdopted(player)) {
            return
        }
        elementPlayer = null
        source = null
        state = "idle"
        _adoptions.update { it + 1 }
    }

    fun onElementPlayWhenReadyChanged(player: Player, playWhenReady: Boolean) {
        if (!isAdopted(player)) return
        if (!playWhenReady && state == "playing") {
            state = "paused"
        } else if (playWhenReady && state == "paused") {
            state = "playing"
        }
    }

    fun onElementIsPlayingChanged(player: Player, isPlaying: Boolean) {
        if (!isAdopted(player)) return
        if (isPlaying) {
            state = "playing"
        } else if (!player.playWhenReady && state == "playing") {
            state = "paused"
        }
    }

    /**
     * Completion callback for element playback (not fired while looping —
     * the renderer sets REPEAT_MODE_ONE on ExoPlayer).
     */
    fun onElementCompleted(completedSource: String) {
        state = "ended"
        onPlaybackEnded(completedSource)
    }

    fun onElementError(errorSource: String, message: String) {
        onPlaybackError(errorSource, message)
    }

    // MARK: - Helpers

    /**
     * Resolve a source string (http(s)/content URL or bare file path) to a Uri.
     */
    fun resolveUri(source: String): Uri {
        return if (source.startsWith("/")) {
            Uri.fromFile(File(source))
        } else {
            Uri.parse(source)
        }
    }

    private fun activeSharedPlayer(): Player? = elementPlayer?.get() ?: headlessPlayer

    private fun releaseHeadless() {
        val player = headlessPlayer
        val listener = headlessListener
        headlessPlayer = null
        headlessListener = null

        if (player != null) {
            try {
                if (listener != null) {
                    player.removeListener(listener)
                }
                player.stop()
            } catch (e: Exception) {
                // Ignore — player may not have started yet
            }
            try {
                player.release()
            } catch (e: Exception) {
                // Ignore
            }
        }
    }

    private fun release() {
        releaseHeadless()

        // Element playback isn't owned by the manager — drop the adoption
        // first, then pause the surface instead of tearing the player down.
        val previousElement = elementPlayer?.get()
        elementPlayer = null
        source = null
        try {
            previousElement?.pause()
        } catch (e: Exception) {
            // Ignore
        }
        _adoptions.update { it + 1 }
    }

    // MARK: - Event dispatch

    private fun onPlaybackEnded(endedSource: String) {
        state = "ended"

        val payload = JSONObject().apply {
            put("source", endedSource)
        }

        Log.d(TAG, "📤 Dispatching PlaybackEnded with source=$endedSource")
        dispatchEvent(PLAYBACK_ENDED_EVENT, payload)
    }

    private fun onPlaybackError(errorSource: String, message: String) {
        state = "error"

        val payload = JSONObject().apply {
            put("source", errorSource)
            put("message", message)
        }

        Log.d(TAG, "📤 Dispatching PlaybackError with source=$errorSource, message=$message")
        dispatchEvent(PLAYBACK_ERROR_EVENT, payload)
    }

    /**
     * Remember the host activity so events from the full-screen player have
     * somewhere to go even when nothing else has played yet.
     */
    fun attach(activity: FragmentActivity) {
        activityRef = WeakReference(activity)
    }

    /**
     * The full-screen player from MediaPlayer.Present closed. Position and
     * duration are in seconds.
     */
    fun onPresentedPlayerClosed(closedSource: String, position: Double, duration: Double, finished: Boolean) {
        val payload = JSONObject().apply {
            put("source", closedSource)
            put("position", position)
            put("duration", duration)
            put("finished", finished)
        }

        Log.d(TAG, "📤 Dispatching PresentedPlayerClosed at ${position}s of ${duration}s")
        dispatchEvent(PRESENTED_PLAYER_CLOSED_EVENT, payload)
    }

    /**
     * The full-screen player from MediaPlayer.Present failed. Dispatch the
     * error event without mutating the shared player's state.
     */
    fun onPresentedPlayerError(errorSource: String, message: String) {
        val payload = JSONObject().apply {
            put("source", errorSource)
            put("message", message)
        }

        Log.d(TAG, "📤 Dispatching PlaybackError from presented player with source=$errorSource, message=$message")
        dispatchEvent(PLAYBACK_ERROR_EVENT, payload)
    }

    private fun dispatchEvent(event: String, payload: JSONObject) {
        val activity = activityRef?.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return

        Handler(Looper.getMainLooper()).post {
            if (activity.isFinishing || activity.isDestroyed) return@post
            NativeActionCoordinator.dispatchEvent(activity, event, payload.toString())
        }
    }
}
