package com.ghostreborn.akira.features.player.services

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

/**
 * Uses MKissa's own frontend to resolve episode streams.
 *
 * The site's stream response is encrypted and its signing constants are rotated with frontend
 * deployments. Observing the response after the site's own WebCrypto decrypt operation avoids
 * coupling this fallback to those private, frequently changing constants.
 */
class MkissaWebViewResolver(
    context: Context,
    private val siteUrl: String = "https://mkissa.to",
    private val apiHost: String = "api.mkissa.net",
    private val userAgent: String? = null
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    suspend fun sourceUrls(showId: String, episode: String, translationType: String): String {
        require(showId.isNotBlank()) { "Show ID cannot be empty." }
        require(episode.isNotBlank()) { "Episode cannot be empty." }

        val state = LoadState()
        val result = withTimeoutOrNull(TIMEOUT_MS) {
            load(showId, episode, translationType, state)
        } ?: Result.failure(state.timeoutError())

        return result.getOrThrow()
    }

    private class LoadState {
        val captchaSeen = AtomicBoolean(false)
        val apiError = AtomicReference<String?>(null)

        fun timeoutError(): IOException = IOException(
            when {
                captchaSeen.get() -> "MKissa requires a CAPTCHA for this network. Open MKissa in a browser, complete the check, then retry."
                apiError.get() != null -> "MKissa: ${apiError.get()}"
                else -> "Timed out waiting for MKissa to resolve episode streams."
            }
        )
    }

    private class Bridge(
        private val token: String,
        private val onMessage: (kind: String, value: String) -> Unit
    ) {
        @JavascriptInterface
        fun post(receivedToken: String, kind: String, value: String) {
            if (receivedToken == token) onMessage(kind, value)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun load(
        showId: String,
        episode: String,
        translationType: String,
        state: LoadState
    ): Result<String> = suspendCancellableCoroutine { continuation ->
        val finished = AtomicBoolean(false)
        var webView: WebView? = null
        val token = UUID.randomUUID().toString()

        fun finish(result: Result<String>) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.post {
                webView?.apply {
                    stopLoading()
                    removeJavascriptInterface(BRIDGE_NAME)
                    destroy()
                }
                webView = null
            }
            if (continuation.isActive) continuation.resume(result)
        }

        val bridge = Bridge(token) { kind, value ->
            when (kind) {
                "result" -> finish(Result.success(value))
                "captcha" -> state.captchaSeen.set(true)
                "apiError" -> {
                    if (value.contains("NEED_CAPTCHA", ignoreCase = true)) {
                        state.captchaSeen.set(true)
                    } else if (state.apiError.compareAndSet(null, value)) {
                        mainHandler.postDelayed(
                            { finish(Result.failure(state.timeoutError())) },
                            errorGraceMs(value)
                        )
                    }
                }
            }
        }

        val target = JSONObject().apply {
            put("showId", showId)
            put("episode", episode)
            put("translationType", translationType.lowercase())
            put("path", "/anime/$showId/p-$episode-${translationType.lowercase()}")
            put("apiHost", apiHost)
            put("token", token)
        }.toString()

        val script = RESOLVE_SCRIPT
            .replace("__TARGET__", target)
            .replace("__BRIDGE__", BRIDGE_NAME)

        continuation.invokeOnCancellation {
            finished.set(true)
            mainHandler.post {
                webView?.apply {
                    stopLoading()
                    removeJavascriptInterface(BRIDGE_NAME)
                    destroy()
                }
                webView = null
            }
        }

        mainHandler.post {
            if (finished.get()) return@post
            try {
                webView = WebView(appContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.blockNetworkImage = true
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    userAgent?.let { settings.userAgentString = it }
                    addJavascriptInterface(bridge, BRIDGE_NAME)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView,
                            request: WebResourceRequest
                        ): Boolean {
                            return request.isForMainFrame &&
                                request.url.host != siteUrl.removePrefix("https://").removePrefix("http://").substringBefore('/')
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            if (!finished.get()) view.evaluateJavascript(script, null)
                        }
                    }
                    loadUrl("$siteUrl/")
                }
            } catch (error: Exception) {
                finish(Result.failure(IOException("Could not start MKissa WebView: ${error.message}", error)))
            }
        }
    }

    private fun errorGraceMs(message: String): Long {
        val retrySeconds = Regex("""try again in (\\d+) seconds""", RegexOption.IGNORE_CASE)
            .find(message)
            ?.groupValues
            ?.getOrNull(1)
            ?.toLongOrNull()
        return retrySeconds?.let { (it + 1).coerceAtMost(60L) * 1000L } ?: 5_000L
    }

    companion object {
        private const val BRIDGE_NAME = "MkissaBridge"
        private const val TIMEOUT_MS = 60_000L

        private val RESOLVE_SCRIPT = """
            (function () {
              if (window.__akiraMkissaHooked || window._cf_chl_opt) return;
              window.__akiraMkissaHooked = true;
              var bridge = window.__BRIDGE__;
              var target = __TARGET__;
              var parse = JSON.parse, stringify = JSON.stringify, done = false;
              function post(kind, value) {
                try { bridge.post(target.token, kind, String(value || '')); } catch (e) {}
              }
              function inspect(obj) {
                if (done || !obj || typeof obj !== 'object') return;
                var data = obj.data || obj;
                var ep = data.episode || (data.data && data.data.episode);
                if (ep && Array.isArray(ep.sourceUrls) &&
                    String(ep.episodeString) === target.episode &&
                    !(ep.show && ep.show._id && String(ep.show._id) !== target.showId)) {
                  done = true;
                  post('result', stringify(ep.sourceUrls));
                  return;
                }
                (Array.isArray(obj.errors) ? obj.errors : []).forEach(function (e) {
                  if (e && e.message && e.path && e.path[0] === 'episode') {
                    post('apiError', e.message);
                  }
                });
              }
              function inspectText(value) {
                if (done || typeof value !== 'string' ||
                    !/sourceUrls|"errors"/.test(value)) return;
                try { inspect(parse(value)); } catch (e) {}
              }
              var subtle = window.crypto && window.crypto.subtle;
              if (subtle) {
                var decrypt = subtle.decrypt;
                subtle.decrypt = function () {
                  return decrypt.apply(subtle, arguments).then(function (buffer) {
                    try { inspectText(new TextDecoder().decode(buffer)); } catch (e) {}
                    return buffer;
                  });
                };
              }
              var responseText = Response.prototype.text;
              var responseJson = Response.prototype.json;
              Response.prototype.text = function () {
                return responseText.call(this).then(function (value) {
                  inspectText(value);
                  return value;
                });
              };
              Response.prototype.json = function () {
                return responseJson.call(this).then(function (value) {
                  try { inspect(value); } catch (e) {}
                  return value;
                });
              };
              var captchaSeen = false;
              var captchaTimer = setInterval(function () {
                if (!captchaSeen && document.querySelector(
                  '#captcha-root iframe, #captcha-root [id^="cf-chl-widget"]'
                )) {
                  captchaSeen = true;
                  post('captcha', '');
                }
              }, 500);
              if (location.pathname === target.path) return;
              var routeTimer = setInterval(function () {
                var apiStarted = performance.getEntriesByType('resource').some(function (entry) {
                  return entry.name.indexOf(target.apiHost) >= 0;
                });
                if (!apiStarted) return;
                clearInterval(routeTimer);
                var anchor = document.createElement('a');
                anchor.href = target.path;
                document.body.appendChild(anchor);
                anchor.click();
              }, 200);
            })();
        """.trimIndent()
    }
}
