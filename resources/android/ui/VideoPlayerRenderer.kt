package com.nativephp.plugins.media_player.ui

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.nativephp.mobile.ui.nativerender.NativeUINode
import com.nativephp.plugins.media_player.MediaPlayerDataSource
import com.nativephp.plugins.media_player.MediaPlayerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Renderer for the `video_player` element type. Registered by the generated
 * `PluginRendererRegistration` via `NativeRendererRegistry.register`
 * (declared under `components[].android_renderer` in the plugin manifest).
 *
 * One Media3 `ExoPlayer` per node, shown through a `PlayerView`. The
 * incoming `modifier` carries the element's layout (width / height /
 * aspect) resolved by core, so the renderer only draws the surface.
 *
 * Supports custom HTTP `headers` (JSON string) and `rate`.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object VideoPlayerRenderer {

    @Composable
    fun Render(node: NativeUINode, modifier: Modifier) {
        val p = node.props
        val src = p.getString("src")
        val controls = p.getBool("controls", true)
        val autoplay = p.getBool("autoplay")
        val loop = p.getBool("loop")
        val muted = p.getBool("muted")
        val poster = p.getString("poster")
        val rate = p.getFloat("rate", 0f)
        val headersJson = p.getString("headers")
        // 1 contain (default), 2 cover, 3 fill — the Image `fit` contract.
        val fit = p.getInt("fit", 1)
        val resizeMode = when (fit) {
            2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            3 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }

        if (src.isEmpty()) {
            return
        }

        val context = LocalContext.current
        val activity = remember(context) { findActivity(context) }
        val currentSrc = rememberUpdatedState(src)
        val headers = remember(headersJson) { MediaPlayerDataSource.parseHeaders(headersJson) }
        val currentHeaders = rememberUpdatedState(headers)

        val player = remember(context) {
            MediaPlayerDataSource.buildExoPlayer(context, handleAudioFocus = !muted)
        }
        val hlsRetryAttempted = remember(player) { booleanArrayOf(false) }

        DisposableEffect(player) {
            val listener = object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED && MediaPlayerManager.isAdopted(player)) {
                        MediaPlayerManager.onElementCompleted(currentSrc.value)
                    }
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    MediaPlayerManager.onElementPlayWhenReadyChanged(player, playWhenReady)
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    MediaPlayerManager.onElementIsPlayingChanged(player, isPlaying)
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        player.seekToDefaultPosition()
                        player.prepare()
                        return
                    }
                    if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && !hlsRetryAttempted[0]) {
                        hlsRetryAttempted[0] = true
                        val hlsSource = MediaPlayerDataSource.buildMediaSource(
                            context = context,
                            uri = MediaPlayerManager.resolveUri(currentSrc.value),
                            headers = currentHeaders.value,
                            mimeType = MimeTypes.APPLICATION_M3U8,
                        )
                        player.setMediaSource(hlsSource)
                        player.prepare()
                        return
                    }
                    if (MediaPlayerManager.isAdopted(player)) {
                        MediaPlayerManager.onElementError(
                            currentSrc.value,
                            error.message ?: "ExoPlayer error ${error.errorCodeName}"
                        )
                    }
                }
            }
            player.addListener(listener)
            onDispose {
                player.removeListener(listener)
                MediaPlayerManager.releaseElementPlayback(player)
                player.release()
            }
        }

        LaunchedEffect(player, src, headersJson) {
            hlsRetryAttempted[0] = false
            val mediaSource = MediaPlayerDataSource.buildMediaSource(
                context = context,
                uri = MediaPlayerManager.resolveUri(src),
                headers = headers,
            )
            player.setMediaSource(mediaSource)
            player.prepare()
        }

        LaunchedEffect(player, loop) {
            player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        }

        LaunchedEffect(player, muted) {
            player.volume = if (muted) 0f else 1f
            player.setAudioAttributes(MediaPlayerDataSource.movieAudioAttributes(), !muted)
        }

        var appliedCustomRate by remember(player) { mutableStateOf(false) }
        LaunchedEffect(player, rate) {
            if (rate > 0f) {
                player.setPlaybackSpeed(rate.coerceIn(0.25f, 4f))
                appliedCustomRate = true
            } else if (appliedCustomRate) {
                player.setPlaybackSpeed(1f)
                appliedCustomRate = false
            }
        }

        // Fraction of the surface inside the window; null until measured.
        var visibleFraction by remember { mutableStateOf<Float?>(null) }
        // Hand-off at the crossover, like Instagram's feed: play from ~45%
        // on screen, pause below it — one threshold for both directions.
        val shown: Boolean? = visibleFraction?.let { f -> f >= 0.45f }
        val offscreen = visibleFraction == 0f

        // Re-run when the shared slot changes hands as well as on our own
        // threshold crossings: a neighbour that crossed the threshold takes
        // the slot (the manager pauses this player), and if it then backs
        // off below the threshold without this page ever leaving, this
        // surface must take the slot back — its own `shown` never changed.
        val adoptions by MediaPlayerManager.adoptions.collectAsState()
        var lastShown by remember(player, src) { mutableStateOf<Boolean?>(null) }
        LaunchedEffect(player, src, shown, autoplay, adoptions) {
            val crossed = shown != lastShown
            lastShown = shown
            when (shown) {
                null -> return@LaunchedEffect
                true -> {
                    if (MediaPlayerManager.isAdopted(player)) {
                        return@LaunchedEffect
                    }
                    // Crossing the threshold takes the slot from whoever has
                    // it; otherwise only reclaim one a neighbour let go of —
                    // never one PHP emptied with stop().
                    if (crossed || MediaPlayerManager.isReclaimable()) {
                        player.playWhenReady = autoplay
                        MediaPlayerManager.adoptElementPlayback(
                            player = player,
                            sourceToPlay = src,
                            activity = activity,
                            playing = player.playWhenReady,
                        )
                    }
                }
                false -> if (crossed) {
                    player.pause()
                    MediaPlayerManager.releaseElementPlayback(player)
                }
            }
        }

        // Rewind only once fully off screen, so it starts clean when it
        // comes back and the rewind is never seen mid-swipe.
        LaunchedEffect(player, offscreen) {
            if (offscreen) player.seekToDefaultPosition()
        }

        // Poster on top until the first frame renders — a page then shows
        // its still the instant it exists instead of black.
        var firstFrame by remember(player, src, headersJson) { mutableStateOf(false) }
        DisposableEffect(player, src, headersJson) {
            val listener = object : Player.Listener {
                override fun onRenderedFirstFrame() { firstFrame = true }
            }
            player.addListener(listener)
            onDispose { player.removeListener(listener) }
        }
        val posterBitmap = remember(poster, src, headersJson) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(context, poster, src, headersJson) {
            posterBitmap.value = if (poster.isEmpty()) null else withContext(Dispatchers.IO) {
                runCatching {
                    MediaPlayerDataSource.loadPosterBitmap(
                        context = context,
                        poster = poster,
                        sourceUri = MediaPlayerManager.resolveUri(src),
                        headers = headers,
                    )
                }.getOrNull()
            }
        }

        Box(
            modifier = modifier.onGloballyPositioned { coords ->
                val size = coords.size
                if (size.width <= 0 || size.height <= 0) return@onGloballyPositioned
                val bounds = coords.boundsInWindow()
                val fraction = (bounds.width * bounds.height) / (size.width.toFloat() * size.height.toFloat())
                visibleFraction = fraction.coerceIn(0f, 1f)
            }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = controls
                        setShutterBackgroundColor(Color.BLACK)
                        setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                        this.resizeMode = resizeMode
                        this.player = player
                    }
                },
                update = { view ->
                    view.useController = controls
                    view.resizeMode = resizeMode
                    if (view.player !== player) {
                        view.player = player
                    }
                }
            )

            val bitmap = posterBitmap.value
            if (bitmap != null && !firstFrame) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = when (fit) {
                        2 -> ContentScale.Crop
                        3 -> ContentScale.FillBounds
                        else -> ContentScale.Fit
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    /**
     * Unwrap a Compose context to its hosting FragmentActivity (for event
     * dispatch through NativeActionCoordinator).
     */
    private fun findActivity(context: Context): FragmentActivity? {
        var current: Context = context
        while (current is ContextWrapper) {
            if (current is FragmentActivity) {
                return current
            }
            current = current.baseContext
        }
        return null
    }
}
