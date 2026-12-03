package eu.kanade.tachiyomi.animeextension.ar.anime3rb

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class RenderResult(val finalUrl: String, val html: String, val ok: Boolean)

/**
 * Loads a page in a hidden WebView, lets its JavaScript run, and returns the rendered HTML.
 * Used by the app (to analyse JavaScript sites) and by generated extensions in "JavaScript mode".
 * Must be called from a background thread.
 */
object Render {
    private val gate = Semaphore(2)
    private val BLOCKED = Regex("(?i)\\.(jpe?g|png|gif|webp|avif|svg|ico|woff2?|ttf|otf|mp4|webm|mp3)$")
    private const val SEP = "\n<<<SEP>>>\n"
    private const val POLL_MS = 700L
    private const val MIN_SETTLE_MS = 2500L
    private const val STABLE_POLLS = 3

    fun render(context: Context, url: String, userAgent: String? = null, timeoutMs: Long = 35_000L): RenderResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Render must not run on the main thread" }
        gate.acquire()
        try {
            return renderLocked(context.applicationContext, url, userAgent, timeoutMs)
        } finally {
            gate.release()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderLocked(context: Context, url: String, userAgent: String?, timeoutMs: Long): RenderResult {
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<RenderResult>(1)
        val holder = arrayOfNulls<WebView>(1)
        val handler = Handler(Looper.getMainLooper())

        handler.post {
            val web = WebView(context)
            holder[0] = web
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            if (!userAgent.isNullOrBlank()) web.settings.userAgentString = userAgent

            val start = SystemClock.elapsedRealtime()
            var done = false
            var loadedAt = 0L
            var lastLength = -1
            var stable = 0

            fun finish(result: RenderResult) {
                if (done) return
                done = true
                handler.removeCallbacksAndMessages(null)
                try {
                    web.stopLoading()
                    web.destroy()
                } catch (e: Exception) {
                    // ignore
                }
                out[0] = result
                latch.countDown()
            }

            val poller = object : Runnable {
                override fun run() {
                    if (done) return
                    web.evaluateJavascript(
                        "(function(){return document.title + '\\n<<<SEP>>>\\n' + document.documentElement.outerHTML;})()",
                    ) { raw ->
                        if (!done) {
                            val value = try { JSONTokener(raw).nextValue() } catch (e: Exception) { null }
                            val text = if (value is String) value else ""
                            val title = text.substringBefore(SEP)
                            val html = text.substringAfter(SEP, "")
                            val now = SystemClock.elapsedRealtime()
                            val challenge = title.contains("Just a moment", true) ||
                                title.contains("Attention Required", true) ||
                                title.contains("Checking your browser", true)
                            if (html.length == lastLength) {
                                stable++
                            } else {
                                stable = 0
                                lastLength = html.length
                            }
                            val settled = loadedAt > 0 && now - loadedAt >= MIN_SETTLE_MS && stable >= STABLE_POLLS
                            if (html.length > 500 && !challenge && settled) {
                                finish(RenderResult(web.url ?: url, html, true))
                            } else if (now - start > timeoutMs) {
                                finish(RenderResult(web.url ?: url, html, html.length > 500 && !challenge))
                            } else {
                                handler.postDelayed(this, POLL_MS)
                            }
                        }
                    }
                }
            }

            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    loadedAt = SystemClock.elapsedRealtime()
                    handler.removeCallbacks(poller)
                    handler.postDelayed(poller, POLL_MS)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val target = request?.url?.toString()?.substringBefore('?').orEmpty()
                    if (request != null && !request.isForMainFrame && BLOCKED.containsMatchIn(target)) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }
            }
            web.loadUrl(url)
            handler.postDelayed(poller, 3000)
        }

        val finished = latch.await(timeoutMs + 10_000L, TimeUnit.MILLISECONDS)
        if (!finished) {
            handler.post {
                try {
                    holder[0]?.stopLoading()
                    holder[0]?.destroy()
                } catch (e: Exception) {
                    // ignore
                }
            }
            return RenderResult(url, "", false)
        }
        return out[0] ?: RenderResult(url, "", false)
    }
}
