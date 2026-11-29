package com.ghostreborn.akira.features.player.services

import android.net.Uri
import com.ghostreborn.akira.features.player.models.StreamSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException

/**
 * Resolves MKissa's internal /apivtwo/.../clock links into media URLs.
 *
 * The site returns a small JSON manifest from the corresponding clock.json endpoint.
 * ExoPlayer cannot play the clock endpoint itself; it needs the media URL in the manifest.
 */
internal class MkissaInternalStreamResolver(
    private val client: OkHttpClient,
    private val playerBaseUrl: String = "https://allanime.day",
    private val siteOrigin: String = "https://mkissa.to"
) {
    suspend fun resolve(sources: List<StreamSource>): List<StreamSource> = withContext(Dispatchers.IO) {
        buildList {
            sources.forEach { source ->
                if (source.url.startsWith("/apivtwo/")) {
                    addAll(resolveClock(source))
                } else {
                    add(source)
                }
            }
        }
    }

    private fun resolveClock(source: StreamSource): List<StreamSource> {
        val clockPath = source.url
            .replace("/clock?", "/clock.json?")
            .let { if (it.endsWith("/clock")) it + ".json" else it }
        val requestUrl = if (clockPath.startsWith("http://") || clockPath.startsWith("https://")) {
            clockPath
        } else {
            playerBaseUrl.trimEnd('/') + if (clockPath.startsWith("/")) clockPath else "/$clockPath"
        }

        val request = Request.Builder()
            .url(requestUrl)
            .header("Accept", "*/*")
            .build()

        val body = client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("MKissa internal stream lookup failed (HTTP ${response.code}): $responseBody")
            }
            responseBody
        }

        val links = JSONObject(body).optJSONArray("links")
            ?: throw IOException("MKissa internal stream response did not contain a links array")
        val resolved = mutableListOf<StreamSource>()

        for (index in 0 until links.length()) {
            val item = links.optJSONObject(index) ?: continue
            val link = item.optString("link").takeIf { it.startsWith("http://") || it.startsWith("https://") }
            val resolution = item.optString("resolutionStr").takeIf { it.isNotBlank() }
            val suffix = resolution?.let { " ($it)" }.orEmpty()

            if (link != null && item.optBoolean("mp4")) {
                resolved += StreamSource(
                    sourceName = "${source.sourceName} - Original$suffix",
                    url = link,
                    priority = source.priority,
                    fileExtension = "mp4",
                    isDirect = true,
                    headers = mediaHeaders(link, hls = false)
                )
            }

            if (link != null && item.optBoolean("hls")) {
                resolved += StreamSource(
                    sourceName = "${source.sourceName} - HLS$suffix",
                    url = link,
                    priority = source.priority,
                    isHls = true,
                    type = "hls",
                    fileExtension = "m3u8",
                    isDirect = true,
                    headers = mediaHeaders(link, hls = true)
                )
            }

            if (item.optBoolean("crIframe")) {
                val streams = item.optJSONObject("portData")?.optJSONArray("streams") ?: continue
                for (streamIndex in 0 until streams.length()) {
                    val stream = streams.optJSONObject(streamIndex) ?: continue
                    if (!stream.optString("format").equals("adaptive_hls", ignoreCase = true)) continue
                    val streamUrl = stream.optString("url")
                        .takeIf { it.startsWith("http://") || it.startsWith("https://") }
                        ?: continue
                    val language = stream.optString("hardsub_lang").takeIf { it.isNotBlank() }
                    val label = language?.let { " - Hardsub: $it" }.orEmpty()
                    resolved += StreamSource(
                        sourceName = "${source.sourceName} - HLS$label$suffix",
                        url = streamUrl,
                        priority = source.priority,
                        isHls = true,
                        type = "hls",
                        fileExtension = "m3u8",
                        isDirect = true,
                        headers = mediaHeaders(streamUrl, hls = true)
                    )
                }
            }
        }

        return resolved.distinctBy { it.url }
    }

    private fun mediaHeaders(url: String, hls: Boolean): Map<String, String> {
        val headers = linkedMapOf("Accept" to "*/*")
        if (hls) {
            Uri.parse(url).host?.let { headers["Host"] = it }
            headers["Origin"] = playerBaseUrl
            headers["Referer"] = "${playerBaseUrl.trimEnd('/')}/"
        } else {
            headers["Origin"] = siteOrigin
            headers["Referer"] = "${siteOrigin.trimEnd('/')}/anime/"
        }
        return headers
    }
}
