package com.nativephp.plugins.media_player

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity

/**
 * Full-screen playback Activity used by `MediaPlayer.Present`. Hosts a
 * VideoView with system transport controls (MediaController); finishes when
 * playback completes, errors, or the user navigates back — mirroring the
 * dedicated-Activity pattern the doom-game plugin uses (declared in the
 * plugin manifest under `android.activities`).
 */
class FullscreenPlayerActivity : AppCompatActivity() {

    private lateinit var videoView: VideoView
    private var source: String = ""
    private var finished = false
    private var reported = false
    private var lastPosition = 0
    private var lastDuration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val source = intent.getStringExtra(EXTRA_SOURCE)
        if (source.isNullOrEmpty()) {
            finish()
            return
        }
        this.source = source
        val startMs = (intent.getDoubleExtra(EXTRA_POSITION, 0.0) * 1000).toInt()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        videoView = VideoView(this)

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                videoView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }

        setContentView(container)

        val controller = MediaController(this)
        controller.setAnchorView(videoView)
        videoView.setMediaController(controller)

        videoView.setOnCompletionListener {
            finished = true
            finish()
        }
        videoView.setOnErrorListener { _, what, extra ->
            MediaPlayerManager.onElementError(source, "MediaPlayer error what=$what extra=$extra")
            finish()
            true
        }
        videoView.setOnPreparedListener {
            if (startMs > 0) {
                videoView.seekTo(startMs)
            }
            videoView.start()
        }

        videoView.setVideoURI(MediaPlayerManager.resolveUri(source))
    }

    /**
     * Read the position while the VideoView still has it, then report once
     * the player is really closing (not just rotating or backgrounded).
     */
    override fun onPause() {
        if (::videoView.isInitialized) {
            lastPosition = if (finished) videoView.duration else videoView.currentPosition
            lastDuration = videoView.duration
        }
        super.onPause()
        if (isFinishing) {
            reportClosed()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        reportClosed()
        if (::videoView.isInitialized) {
            videoView.stopPlayback()
        }
    }

    private fun reportClosed() {
        if (reported || source.isEmpty()) {
            return
        }
        reported = true
        MediaPlayerManager.onPresentedPlayerClosed(
            source,
            maxOf(0, lastPosition) / 1000.0,
            maxOf(0, lastDuration) / 1000.0,
            finished,
        )
    }

    companion object {
        const val EXTRA_SOURCE = "source"
        const val EXTRA_POSITION = "position"
    }
}
