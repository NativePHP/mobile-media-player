package com.nativephp.plugins.media_player

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Full-screen playback Activity used by `MediaPlayer.Present`. Hosts a
 * Media3 PlayerView: the video keeps its shape in either orientation
 * (letterboxed, never stretched), the system bars are hidden while it
 * plays, and close + optional Picture-in-Picture buttons sit with the
 * transport controls, showing and hiding with them. Finishes when
 * playback completes, errors, or the user closes it, navigates back, or
 * dismisses PiP (declared in `resources/android/AndroidManifest.xml`).
 */
@OptIn(UnstableApi::class)
class FullscreenPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private var playerView: PlayerView? = null
    private var closeButton: ImageButton? = null
    private var pipButton: ImageButton? = null

    private var source: String = ""
    private var pipEnabled: Boolean = false
    private var wasInPip: Boolean = false
    private var pausedByStopInPip: Boolean = false
    private var pipReceiverRegistered: Boolean = false
    private var finished = false
    private var reported = false
    private var lastPosition = 0L
    private var lastDuration = 0L

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_TOGGLE_PLAY) return
            val activePlayer = player ?: return
            if (isActivelyPlaying(activePlayer)) {
                pausedByStopInPip = false
                activePlayer.pause()
            } else {
                if (activePlayer.playbackState == Player.STATE_ENDED) {
                    activePlayer.seekToDefaultPosition()
                }
                if (activePlayer.playbackState == Player.STATE_IDLE) {
                    activePlayer.prepare()
                }
                activePlayer.play()
            }
            updatePipParams(autoEnter = pipEnabled && activePlayer.isPlaying)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val source = intent.getStringExtra(EXTRA_SOURCE)
        if (source.isNullOrEmpty()) {
            finish()
            return
        }
        this.source = source
        val position = intent.getDoubleExtra(EXTRA_POSITION, 0.0)
        val rate = intent.getFloatExtra(EXTRA_RATE, 1.0f).coerceIn(0.25f, 4.0f)
        this.pipEnabled = intent.getBooleanExtra(EXTRA_PIP, false)
        val headers = MediaPlayerDataSource.parseHeaders(intent.getStringExtra(EXTRA_HEADERS_JSON))

        MediaPlayerManager.attachPresentedActivity(this)

        if (pipEnabled) {
            ContextCompat.registerReceiver(
                this,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_TOGGLE_PLAY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }

        hideSystemBars()

        val playableUri = MediaPlayerManager.resolveUri(source)

        val player = MediaPlayerDataSource.buildExoPlayer(this, playableUri, headers).also {
            this.player = it
        }
        player.setPlaybackSpeed(rate)

        val playerView = PlayerView(this).apply {
            setBackgroundColor(Color.BLACK)
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowNextButton(false)
            setShowPreviousButton(false)
            keepScreenOn = true
            this.player = player
        }.also { this.playerView = it }

        val closeBtn = createCloseButton().also { this.closeButton = it }
        val pipBtn = if (pipEnabled && MediaPlayerManager.supportsPip(this)) {
            createPipButton().also { this.pipButton = it }
        } else {
            null
        }

        // The overlay buttons belong to the controls: they appear and fade
        // with them, and stay hidden while in Picture-in-Picture mode.
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                val effective = if (isCurrentlyInPip()) View.GONE else visibility
                closeBtn.visibility = effective
                pipBtn?.visibility = effective
            }
        )

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                playerView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(closeBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START))
            if (pipBtn != null) {
                addView(pipBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END))
            }
        }

        // Keep overlay buttons clear of the camera cutout and the edge
        // gesture areas in either orientation.
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemGestures())
            (closeBtn.layoutParams as FrameLayout.LayoutParams).setMargins(safe.left + dp(16), safe.top + dp(16), 0, 0)
            closeBtn.requestLayout()
            if (pipBtn != null) {
                (pipBtn.layoutParams as FrameLayout.LayoutParams).setMargins(0, safe.top + dp(16), safe.right + dp(16), 0)
                pipBtn.requestLayout()
            }
            insets
        }

        setContentView(container)

        var retriedAsHls = false
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (this@FullscreenPlayerActivity.player !== player) return
                playerView.keepScreenOn = isActivelyPlaying(player)
                if (playbackState == Player.STATE_ENDED) {
                    finished = true
                    snapshotProgress()
                    updatePipParams(autoEnter = false)
                    finish()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (this@FullscreenPlayerActivity.player !== player) return
                updatePipParams(autoEnter = pipEnabled && player.isPlaying)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (this@FullscreenPlayerActivity.player !== player) return
                playerView.keepScreenOn = isActivelyPlaying(player)
                updatePipParams(autoEnter = pipEnabled && player.isPlaying)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (this@FullscreenPlayerActivity.player !== player) return
                updatePipParams(autoEnter = pipEnabled && isPlaying)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (this@FullscreenPlayerActivity.player !== player) return
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && !retriedAsHls) {
                    retriedAsHls = true
                    val hlsItem = MediaItem.Builder()
                        .setUri(playableUri)
                        .setMimeType(MimeTypes.APPLICATION_M3U8)
                        .build()
                    if (position.isFinite() && position > 0.0) {
                        player.setMediaItem(hlsItem, (position * 1000.0).toLong())
                    } else {
                        player.setMediaItem(hlsItem)
                    }
                    player.prepare()
                    return
                }
                updatePipParams(autoEnter = false)
                MediaPlayerManager.onPresentedPlayerError(source, error.message ?: "Playback failed")
                finish()
            }
        })

        val mediaItem = MediaItem.fromUri(playableUri)
        if (position.isFinite() && position > 0.0) {
            player.setMediaItem(mediaItem, (position * 1000.0).toLong())
        } else {
            player.setMediaItem(mediaItem)
        }
        player.prepare()
        player.playWhenReady = true
        updatePipParams(autoEnter = false)
    }

    internal fun enterPipMode(): Boolean {
        if (!pipEnabled || !MediaPlayerManager.supportsPip(this)) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        if (isFinishing || isDestroyed) {
            return false
        }
        if (isCurrentlyInPip()) {
            return true
        }

        val controllerWasVisible = playerView?.isControllerFullyVisible == true
        closeButton?.visibility = View.GONE
        pipButton?.visibility = View.GONE
        playerView?.hideController()

        val autoEnter = pipEnabled && (player?.isPlaying == true)
        val entered = runCatching {
            enterPictureInPictureMode(buildPipParams(player, autoEnter))
        }.getOrDefault(false)
        if (!entered && !isCurrentlyInPip() && controllerWasVisible) {
            playerView?.showController()
        }
        return entered
    }

    internal fun closeFromPip() {
        closeImmediately()
    }

    internal fun closeImmediately() {
        unregisterPipReceiver()
        snapshotProgress()
        wasInPip = false
        pausedByStopInPip = false
        reportClosed()
        MediaPlayerManager.detachPresentedActivity(this)
        playerView?.player = null
        val activePlayer = player
        player = null
        if (activePlayer != null) {
            runCatching { activePlayer.stop() }
            runCatching { activePlayer.release() }
        }
        if (!isFinishing && !isDestroyed) {
            finish()
        }
    }

    override fun onUserLeaveHint() {
        if (pipEnabled &&
            Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.S &&
            player?.isPlaying == true &&
            !isFinishing
        ) {
            enterPipMode()
        }
        super.onUserLeaveHint()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            wasInPip = true
            playerView?.useController = false
            playerView?.hideController()
            closeButton?.visibility = View.GONE
            pipButton?.visibility = View.GONE
        } else if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            // Dismissed: Android stops the activity before this callback.
            wasInPip = false
            pausedByStopInPip = false
            snapshotProgress()
            reportClosed()
            finish()
        } else {
            wasInPip = false
            pausedByStopInPip = false
            playerView?.useController = true
            hideSystemBars()
        }
    }

    override fun onStart() {
        super.onStart()
        if (pausedByStopInPip && isCurrentlyInPip()) {
            pausedByStopInPip = false
            player?.play()
        } else if (!isCurrentlyInPip()) {
            pausedByStopInPip = false
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isCurrentlyInPip()) {
            wasInPip = false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isCurrentlyInPip()) {
            hideSystemBars()
        }
    }

    /**
     * Snapshot position while the player is alive. When entering PiP,
     * Android calls onPause() while the floating video must keep playing,
     * so do not pause or close here when in PiP.
     */
    override fun onPause() {
        snapshotProgress()
        super.onPause()
        if (isFinishing && !isCurrentlyInPip()) {
            reportClosed()
        }
    }

    /**
     * Once stopped, the activity is no longer visible (even in PiP, e.g.
     * when the screen locks or PiP is dismissed). Pause playback, remember
     * whether it was playing in PiP so unlocking can resume, and close if
     * PiP has already exited.
     */
    override fun onStop() {
        snapshotProgress()
        super.onStop()
        val activePlayer = player
        if (activePlayer != null && isActivelyPlaying(activePlayer)) {
            pausedByStopInPip = isCurrentlyInPip()
            activePlayer.pause()
        } else {
            pausedByStopInPip = false
            activePlayer?.pause()
        }
        if (wasInPip && !isCurrentlyInPip()) {
            wasInPip = false
            reportClosed()
            if (!isFinishing) {
                finish()
            }
        } else if (isFinishing) {
            reportClosed()
        }
    }

    override fun onDestroy() {
        unregisterPipReceiver()
        MediaPlayerManager.detachPresentedActivity(this)
        snapshotProgress()
        reportClosed()
        playerView?.player = null
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun unregisterPipReceiver() {
        if (pipReceiverRegistered) {
            pipReceiverRegistered = false
            runCatching { unregisterReceiver(pipActionReceiver) }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun buildPipParams(player: Player?, autoEnter: Boolean): PictureInPictureParams {
        val isPlaying = player != null && isActivelyPlaying(player)
        val iconRes = if (isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val title = if (isPlaying) "Pause" else "Play"
        val toggleIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(ACTION_PIP_TOGGLE_PLAY).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val action = RemoteAction(
            Icon.createWithResource(this, iconRes),
            title,
            title,
            toggleIntent,
        )

        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(MediaPlayerManager.computePipAspectRatio(player))
            .setActions(listOf(action))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updatePipParams(autoEnter: Boolean) {
        if (!pipEnabled || isFinishing || isDestroyed) return
        if (!MediaPlayerManager.supportsPip(this)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                setPictureInPictureParams(buildPipParams(player, autoEnter))
            }
        }
    }

    private fun isActivelyPlaying(player: Player): Boolean =
        player.isPlaying || (
            player.playWhenReady &&
                player.playbackState != Player.STATE_ENDED &&
                player.playbackState != Player.STATE_IDLE
            )

    private fun isCurrentlyInPip(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode

    private fun snapshotProgress() {
        player?.let {
            val dur = it.duration
            lastDuration = if (dur != C.TIME_UNSET && dur > 0L) dur else lastDuration
            lastPosition = if (finished) lastDuration else it.currentPosition.coerceAtLeast(0L)
        }
    }

    private fun createCloseButton(): ImageButton = ImageButton(this).apply {
        setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
        setColorFilter(Color.WHITE)
        contentDescription = "Close video"
        background = circleScrim()
        val padding = dp(8)
        setPadding(padding, padding, padding, padding)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { finish() }
    }

    private fun createPipButton(): ImageButton = ImageButton(this).apply {
        setImageDrawable(PipIconDrawable(resources.displayMetrics.density))
        contentDescription = "Picture in picture"
        background = circleScrim()
        val padding = dp(10)
        setPadding(padding, padding, padding, padding)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { enterPipMode() }
    }

    private fun circleScrim(): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.argb(140, 0, 0, 0))
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun reportClosed() {
        if (reported || source.isEmpty()) {
            return
        }
        reported = true
        MediaPlayerManager.onPresentedPlayerClosed(
            source,
            lastPosition / 1000.0,
            lastDuration / 1000.0,
            finished,
        )
    }

    /**
     * Crisp Material-style Picture-in-Picture icon (rounded frame with an
     * inset filled corner rectangle) requiring no XML drawable resource.
     */
    private class PipIconDrawable(private val density: Float) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val outer = RectF()
        private val inner = RectF()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return

            val inset = strokePaint.strokeWidth
            val vMargin = h * 0.14f
            outer.set(b.left + inset, b.top + vMargin, b.right - inset, b.bottom - vMargin)
            val radius = 2.5f * density
            canvas.drawRoundRect(outer, radius, radius, strokePaint)

            val pad = 3.0f * density
            val innerW = outer.width() * 0.42f
            val innerH = outer.height() * 0.42f
            inner.set(
                outer.right - pad - innerW,
                outer.bottom - pad - innerH,
                outer.right - pad,
                outer.bottom - pad,
            )
            canvas.drawRoundRect(inner, 1.5f * density, 1.5f * density, fillPaint)
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            fillPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            fillPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_POSITION = "position"
        const val EXTRA_RATE = "rate"
        const val EXTRA_PIP = "pip"
        const val EXTRA_HEADERS_JSON = "headers_json"
        const val ACTION_PIP_TOGGLE_PLAY = "com.nativephp.plugins.media_player.PIP_TOGGLE_PLAY"
    }
}
