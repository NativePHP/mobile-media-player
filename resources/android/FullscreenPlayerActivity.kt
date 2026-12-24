package com.nativephp.plugins.media_player

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Full-screen playback Activity used by `MediaPlayer.Present`. Hosts a
 * Media3 PlayerView: the video keeps its shape in either orientation
 * (letterboxed, never stretched), the system bars are hidden while it
 * plays, and a close button sits with the transport controls, showing and
 * hiding with them. Finishes when playback completes, errors, or the user
 * closes it or navigates back (declared in the plugin manifest under
 * `android.activities`).
 */
@OptIn(UnstableApi::class)
class FullscreenPlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private var source: String = ""
    private var finished = false
    private var reported = false
    private var lastPosition = 0L
    private var lastDuration = 0L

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
        val headers = MediaPlayerDataSource.parseHeaders(intent.getStringExtra(EXTRA_HEADERS_JSON))

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
            this.player = player
        }

        val closeButton = createCloseButton()

        // The close button belongs to the controls: it appears and fades
        // with them, so it never sits over a playing video on its own.
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                closeButton.visibility = visibility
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
            addView(closeButton, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START))
        }

        // Keep the close button clear of the camera cutout and the edge
        // gesture areas in either orientation.
        ViewCompat.setOnApplyWindowInsetsListener(container) { _, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.systemGestures())
            (closeButton.layoutParams as FrameLayout.LayoutParams).setMargins(safe.left + dp(16), safe.top + dp(16), 0, 0)
            closeButton.requestLayout()
            insets
        }

        setContentView(container)

        var retriedAsHls = false
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    finished = true
                    finish()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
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
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            hideSystemBars()
        }
    }

    /**
     * Read the position while the player still has it, then report once
     * the player is really closing (not just rotating or backgrounded).
     */
    override fun onPause() {
        snapshotProgress()
        super.onPause()
        if (isFinishing) {
            reportClosed()
        }
    }

    override fun onDestroy() {
        snapshotProgress()
        reportClosed()
        player?.release()
        player = null
        super.onDestroy()
    }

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
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(140, 0, 0, 0))
        }
        val padding = dp(8)
        setPadding(padding, padding, padding, padding)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setOnClickListener { finish() }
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

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_POSITION = "position"
        const val EXTRA_RATE = "rate"
        const val EXTRA_HEADERS_JSON = "headers_json"
    }
}
