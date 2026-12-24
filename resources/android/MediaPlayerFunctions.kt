package com.nativephp.plugins.media_player

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.bridge.BridgeFunction
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Functions related to media playback operations
 * Namespace: "MediaPlayer.*"
 */
object MediaPlayerFunctions {

    /**
     * Start or replace playback of a file path or URL on the shared player
     * Parameters:
     *   - source: string - File path or URL to play
     *   - loop: (optional) boolean - Restart playback when the item ends (default: false)
     *   - volume: (optional) float - Playback volume 0.0 - 1.0 (default: 1.0)
     *   - rate: (optional) float - How fast it plays, 1.0 being normal speed (default: 1.0, clamped 0.25..4.0)
     *   - position: (optional) float - Seconds in to start from (default: 0)
     *   - headers: (optional) map<string, string> - Custom HTTP request headers
     * Returns:
     *   - success: boolean - True if playback started
     * Events:
     *   - Fires "NativePHP\MediaPlayer\Events\PlaybackEnded" when playback finishes
     *   - Fires "NativePHP\MediaPlayer\Events\PlaybackError" on failure
     */
    class Play(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val source = parameters["source"] as? String
            if (source.isNullOrEmpty()) {
                return mapOf("success" to false)
            }

            val loop = MediaPlayerDataSource.parseBool(parameters["loop"], default = false)
            val volume = (parameters["volume"] as? Number)?.toFloat() ?: 1.0f
            val rate = ((parameters["rate"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.25f, 4.0f)
            val position = (parameters["position"] as? Number)?.toDouble() ?: 0.0
            val headers = MediaPlayerDataSource.parseHeaders(parameters["headers"])

            val success = runOnMainSync(timeoutSeconds = 2) {
                MediaPlayerManager.play(
                    activity = activity,
                    sourceToPlay = source,
                    loop = loop,
                    volume = volume,
                    rate = rate,
                    position = position,
                    headers = headers,
                )
            } ?: false

            return mapOf("success" to success)
        }
    }

    /**
     * Pause the current playback
     */
    class Pause(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.pause()
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Resume paused playback
     */
    class Resume(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.resume()
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Stop playback and release the shared player
     */
    class Stop(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.stop()
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Seek to a position in seconds
     * Parameters:
     *   - seconds: float - Position to seek to
     */
    class Seek(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val seconds = (parameters["seconds"] as? Number)?.toDouble() ?: 0.0

            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.seek(seconds)
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Set playback volume
     * Parameters:
     *   - volume: float - Volume 0.0 - 1.0
     */
    class SetVolume(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val volume = (parameters["volume"] as? Number)?.toFloat() ?: 1.0f

            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.setVolume(volume)
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Set how fast playback goes
     * Parameters:
     *   - rate: float - 1.0 is normal speed, 2.0 twice as fast
     */
    class SetRate(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val rate = (parameters["rate"] as? Number)?.toFloat() ?: 1.0f

            Handler(Looper.getMainLooper()).post {
                try {
                    MediaPlayerManager.setRate(rate)
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return emptyMap()
        }
    }

    /**
     * Get current playback status (synchronous)
     * Returns:
     *   - state: string - "idle", "playing", "paused", "ended" or "error"
     *   - position: float - Current position in seconds
     *   - duration: float - Item duration in seconds
     *   - source: string - Currently loaded source ("" when idle)
     */
    class GetStatus(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            // ExoPlayer only answers on the thread it was created on (the
            // main looper); read from the PHP thread it throws and the
            // status would come back as zeros.
            return runOnMainSync(timeoutSeconds = 1) {
                MediaPlayerManager.getStatus()
            } ?: MediaPlayerManager.getStatus()
        }
    }

    /**
     * Present a full-screen playback activity for a file path or URL.
     * The user dismisses it natively (back gesture / playback end).
     * Parameters:
     *   - source: string - File path or URL to play
     *   - position: (optional) float - Seconds in to start from (default: 0)
     *   - rate: (optional) float - Playback rate (default: 1.0, clamped 0.25..4.0)
     *   - pip: (optional) boolean - Allow Picture-in-Picture (default: false)
     *   - headers: (optional) map<string, string> - Custom HTTP request headers
     * Returns:
     *   - success: boolean - True if the player activity was launched
     */
    class Present(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val source = parameters["source"] as? String
            if (source.isNullOrEmpty()) {
                return mapOf("success" to false)
            }

            val position = (parameters["position"] as? Number)?.toDouble() ?: 0.0
            val rate = ((parameters["rate"] as? Number)?.toFloat() ?: 1.0f).coerceIn(0.25f, 4.0f)
            val pip = MediaPlayerDataSource.parseBool(parameters["pip"], default = false)
            val headers = MediaPlayerDataSource.parseHeaders(parameters["headers"])
            val headersJson = MediaPlayerDataSource.encodeJsonMap(headers)

            Handler(Looper.getMainLooper()).post {
                try {
                    // Don't fight the shared player or an existing presented / PiP player.
                    MediaPlayerManager.attach(activity)
                    MediaPlayerManager.stop()
                    MediaPlayerManager.closePresentedPlayer()

                    val intent = Intent(activity, FullscreenPlayerActivity::class.java).apply {
                        putExtra(FullscreenPlayerActivity.EXTRA_SOURCE, source)
                        putExtra(FullscreenPlayerActivity.EXTRA_POSITION, position)
                        putExtra(FullscreenPlayerActivity.EXTRA_RATE, rate)
                        putExtra(FullscreenPlayerActivity.EXTRA_PIP, pip)
                        if (headersJson != null) {
                            putExtra(FullscreenPlayerActivity.EXTRA_HEADERS_JSON, headersJson)
                        }
                    }
                    activity.startActivity(intent)
                } catch (e: Exception) {
                    // Silent failure
                }
            }

            return mapOf("success" to true)
        }
    }

    /**
     * Enter Picture-in-Picture mode for the active presented player.
     * Returns:
     *   - success: boolean
     */
    class StartPip(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val success = runOnMainSync(timeoutSeconds = 2) {
                MediaPlayerManager.startPip()
            } ?: false

            return mapOf("success" to success)
        }
    }

    /**
     * Close the active Picture-in-Picture player if currently in PiP mode.
     * Returns:
     *   - success: boolean
     */
    class StopPip(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val success = runOnMainSync(timeoutSeconds = 2) {
                MediaPlayerManager.stopPip()
            } ?: false

            return mapOf("success" to success)
        }
    }

    private fun <T> runOnMainSync(timeoutSeconds: Long, block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                block()
            } catch (e: Exception) {
                null
            }
        }

        var result: T? = null
        val latch = CountDownLatch(1)

        Handler(Looper.getMainLooper()).post {
            try {
                result = block()
            } catch (e: Exception) {
                // Silent failure
            }
            latch.countDown()
        }

        latch.await(timeoutSeconds, TimeUnit.SECONDS)
        return result
    }
}
