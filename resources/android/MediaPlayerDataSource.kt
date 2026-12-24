package com.nativephp.plugins.media_player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Shared helpers for parsing `headers` and boolean options, encoding header
 * maps, fetching remote poster bitmaps, and configuring OkHttp-backed Media3
 * [ExoPlayer] / [MediaSource] instances with origin-scoped sensitive headers.
 */
object MediaPlayerDataSource {

    // RFC 9110 Section 5.6.2 token characters for HTTP header field names.
    private val HEADER_NAME_REGEX = Regex("^[!#\$%&'*+\\-.^_`|~0-9A-Za-z]+\$")

    private val FORBIDDEN_HEADERS = setOf(
        "host",
        "connection",
        "content-length",
        "transfer-encoding",
        "range",
        "accept-encoding",
    )

    private val SENSITIVE_HEADERS = setOf(
        "authorization",
        "cookie",
        "proxy-authorization",
    )

    private val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun parseHeaders(raw: Any?): Map<String, String> {
        if (raw == null || raw === JSONObject.NULL) return emptyMap()

        return when (raw) {
            is String -> {
                if (raw.isBlank()) return emptyMap()
                runCatching { jsonObjectToHeaders(JSONObject(raw)) }.getOrDefault(emptyMap())
            }
            is JSONObject -> jsonObjectToHeaders(raw)
            is Map<*, *> -> {
                val out = LinkedHashMap<String, String>()
                for ((k, v) in raw) {
                    putValidatedHeader(out, k?.toString(), v)
                }
                out
            }
            else -> emptyMap()
        }
    }

    fun encodeJsonMap(map: Map<String, Any?>?): String? {
        if (map.isNullOrEmpty()) return null
        return runCatching { mapToJsonObject(map).toString() }.getOrNull()
    }

    fun parseBool(raw: Any?, default: Boolean = false): Boolean = when (raw) {
        is Boolean -> raw
        is Number -> raw.toInt() != 0
        is String -> when (raw.trim().lowercase(Locale.ROOT)) {
            "true", "1" -> true
            "false", "0" -> false
            else -> default
        }
        else -> default
    }

    /**
     * Allow sensitive headers (`Authorization`, `Cookie`, `Proxy-Authorization`)
     * only when [targetUrl] matches [sourceUri]'s origin (scheme, host, port),
     * or is a standard HTTP:80 -> HTTPS:443 upgrade on the same host.
     */
    internal fun shouldSendSensitiveHeaders(sourceUri: Uri?, targetUrl: HttpUrl): Boolean {
        if (sourceUri == null) return false
        val sourceScheme = sourceUri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (sourceScheme != "http" && sourceScheme != "https") return false
        val rawHost = sourceUri.host ?: return false
        if (rawHost.isEmpty()) return false
        val sourceHost = if (rawHost.startsWith("[") && rawHost.endsWith("]")) {
            rawHost.substring(1, rawHost.length - 1)
        } else {
            rawHost
        }
        if (!targetUrl.host.equals(sourceHost, ignoreCase = true)) return false

        val sourcePort = if (sourceUri.port > 0) {
            sourceUri.port
        } else if (sourceScheme == "https") {
            443
        } else {
            80
        }

        val targetScheme = targetUrl.scheme.lowercase(Locale.ROOT)
        return (targetScheme == sourceScheme && targetUrl.port == sourcePort) ||
            (sourceScheme == "http" && sourcePort == 80 && targetScheme == "https" && targetUrl.port == 443)
    }

    @OptIn(UnstableApi::class)
    fun buildMediaSourceFactory(
        context: Context,
        sourceUri: Uri? = null,
        headers: Map<String, String> = emptyMap(),
    ): DefaultMediaSourceFactory {
        val partitioned = partitionHeaders(headers)
        val client = buildOkHttpClient(sourceUri, partitioned.sensitiveHeaders)
        val httpFactory = OkHttpDataSource.Factory(client)

        if (!partitioned.userAgent.isNullOrEmpty()) {
            httpFactory.setUserAgent(partitioned.userAgent)
        }
        if (partitioned.nonSensitiveHeaders.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(partitioned.nonSensitiveHeaders)
        }

        val dataSourceFactory = DefaultDataSource.Factory(context.applicationContext, httpFactory)
        return DefaultMediaSourceFactory(dataSourceFactory)
    }

    @OptIn(UnstableApi::class)
    fun buildMediaSource(
        context: Context,
        uri: Uri,
        headers: Map<String, String> = emptyMap(),
        mimeType: String? = null,
    ): MediaSource {
        val itemBuilder = MediaItem.Builder().setUri(uri)
        if (!mimeType.isNullOrEmpty()) {
            itemBuilder.setMimeType(mimeType)
        }
        return buildMediaSourceFactory(context, uri, headers)
            .createMediaSource(itemBuilder.build())
    }

    fun movieAudioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .setUsage(C.USAGE_MEDIA)
            .build()

    @OptIn(UnstableApi::class)
    fun buildExoPlayer(
        context: Context,
        sourceUri: Uri? = null,
        headers: Map<String, String> = emptyMap(),
        handleAudioFocus: Boolean = true,
    ): ExoPlayer {
        val appContext = context.applicationContext
        return ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(buildMediaSourceFactory(appContext, sourceUri, headers))
            .setAudioAttributes(movieAudioAttributes(), handleAudioFocus)
            .build()
    }

    fun loadPosterBitmap(
        context: Context,
        poster: String,
        sourceUri: Uri?,
        headers: Map<String, String> = emptyMap(),
    ): Bitmap? {
        if (poster.isEmpty()) return null
        val uri = MediaPlayerManager.resolveUri(poster)
        return when (uri.scheme?.lowercase(Locale.ROOT)) {
            null, "file" -> uri.path?.let { BitmapFactory.decodeFile(it) }
            "content" -> context.applicationContext.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            }
            "http", "https" -> loadRemotePosterBitmap(poster, sourceUri, headers)
            else -> null
        }
    }

    private fun loadRemotePosterBitmap(
        posterUrl: String,
        sourceUri: Uri?,
        headers: Map<String, String>,
    ): Bitmap? {
        val httpUrl = posterUrl.toHttpUrlOrNull() ?: return null
        val partitioned = partitionHeaders(headers)
        val client = buildOkHttpClient(sourceUri, partitioned.sensitiveHeaders)

        val reqBuilder = Request.Builder().url(httpUrl)
        if (!partitioned.userAgent.isNullOrEmpty()) {
            runCatching { reqBuilder.header("User-Agent", partitioned.userAgent) }
        }
        for ((k, v) in partitioned.nonSensitiveHeaders) {
            runCatching { reqBuilder.header(k, v) }
        }

        return client.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.byteStream()?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }
    }

    private fun buildOkHttpClient(
        sourceUri: Uri?,
        sensitiveHeaders: Map<String, String>,
    ): OkHttpClient {
        return sharedHttpClient.newBuilder()
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val reqBuilder = request.newBuilder()
                reqBuilder.removeHeader("Authorization")
                reqBuilder.removeHeader("Cookie")
                reqBuilder.removeHeader("Proxy-Authorization")
                for (key in sensitiveHeaders.keys) {
                    reqBuilder.removeHeader(key)
                }
                if (sensitiveHeaders.isNotEmpty() && shouldSendSensitiveHeaders(sourceUri, request.url)) {
                    for ((k, v) in sensitiveHeaders) {
                        runCatching { reqBuilder.header(k, v) }
                    }
                }
                chain.proceed(reqBuilder.build())
            }
            .build()
    }

    private data class PartitionedHeaders(
        val userAgent: String?,
        val nonSensitiveHeaders: Map<String, String>,
        val sensitiveHeaders: Map<String, String>,
    )

    private fun partitionHeaders(headers: Map<String, String>): PartitionedHeaders {
        var userAgent: String? = null
        val nonSensitive = LinkedHashMap<String, String>()
        val sensitive = LinkedHashMap<String, String>()

        for ((rawKey, rawValue) in headers) {
            val key = rawKey.trim { it == ' ' || it == '\t' }
            if (!isValidHeaderName(key)) continue
            val value = sanitizeHeaderValue(rawValue) ?: continue

            val lower = key.lowercase(Locale.ROOT)
            when {
                lower == "user-agent" -> {
                    if (value.isNotEmpty()) {
                        userAgent = value
                    }
                }
                lower in SENSITIVE_HEADERS -> {
                    replaceCaseInsensitive(sensitive, key, value)
                }
                else -> {
                    replaceCaseInsensitive(nonSensitive, key, value)
                }
            }
        }

        return PartitionedHeaders(
            userAgent = userAgent,
            nonSensitiveHeaders = nonSensitive,
            sensitiveHeaders = sensitive,
        )
    }

    private fun isValidHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false
        if (!HEADER_NAME_REGEX.matches(name)) return false
        return name.lowercase(Locale.ROOT) !in FORBIDDEN_HEADERS
    }

    private fun sanitizeHeaderValue(raw: String): String? {
        val trimmed = raw.trim { it == ' ' || it == '\t' }
        for (ch in trimmed) {
            val code = ch.code
            if (code == 0x09) continue
            if (code < 0x20 || code >= 0x7F) return null
        }
        return trimmed
    }

    private fun putValidatedHeader(
        out: LinkedHashMap<String, String>,
        rawKey: String?,
        rawValue: Any?,
    ) {
        if (rawKey == null || rawValue == null || rawValue === JSONObject.NULL) return
        val key = rawKey.trim { it == ' ' || it == '\t' }
        if (!isValidHeaderName(key)) return
        val value = sanitizeHeaderValue(rawValue.toString()) ?: return
        replaceCaseInsensitive(out, key, value)
    }

    private fun replaceCaseInsensitive(
        out: LinkedHashMap<String, String>,
        key: String,
        value: String,
    ) {
        val existingKey = out.keys.firstOrNull { it.equals(key, ignoreCase = true) }
        if (existingKey != null && existingKey != key) {
            out.remove(existingKey)
        }
        out[key] = value
    }

    private fun jsonObjectToHeaders(obj: JSONObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val rawKey = keys.next()
            putValidatedHeader(out, rawKey, obj.opt(rawKey))
        }
        return out
    }

    private fun mapToJsonObject(map: Map<*, *>): JSONObject {
        val obj = JSONObject()
        for ((k, v) in map) {
            val key = k?.toString() ?: continue
            obj.put(key, wrapJsonValue(v))
        }
        return obj
    }

    private fun wrapJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> mapToJsonObject(value)
        is Iterable<*> -> JSONArray().apply { value.forEach { put(wrapJsonValue(it)) } }
        else -> value
    }
}
