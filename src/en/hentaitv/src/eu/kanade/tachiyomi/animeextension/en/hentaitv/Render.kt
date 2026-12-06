package eu.kanade.tachiyomi.animeextension.en.hentaitv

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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/** [media] holds the video / playlist addresses the page requested while it ran (only when sniffing). */
class RenderResult(val finalUrl: String, val html: String, val ok: Boolean, val media: List<String> = emptyList())

/**
 * Loads a page in a hidden WebView, lets its JavaScript run, and returns the rendered HTML.
 * With [sniffMedia] it also taps the player's play button and records every .m3u8 / .mp4 request the page
 * makes, which finds streams that are only revealed by JavaScript.
 * Used by the app and by generated extensions. Must be called from a background thread.
 */
object Render {
    private val gate = Semaphore(2)
    private val BLOCKED = Regex("(?i)\\.(jpe?g|png|gif|webp|avif|svg|ico|woff2?|ttf|otf|mp4|webm|mp3)$")
    private val MEDIA = Regex("(?i)\\.(m3u8|mp4|webm)(\\?|$)")
    private const val SEP = "\n<<<SEP>>>\n"
    private const val POLL_MS = 700L
    private const val MIN_SETTLE_MS = 2500L
    private const val STABLE_POLLS = 3
    private const val PLAY_JS = """(function(){
  try {
    document.querySelectorAll('video').forEach(function(v){
      v.muted = true;
      var p = v.play();
      if (p && p.catch) { p.catch(function(){}); }
    });
    var sels = ['.jw-display-icon-container','.jw-icon-display','.vjs-big-play-button','.plyr__control--overlaid',
      '.play-button','.btn-play','.fp-play','.mejs__overlay-button','button[class*=play]','div[class*=play]','#player'];
    sels.forEach(function(s){ var e = document.querySelector(s); if (e) { e.click(); } });
  } catch (e) {}
})();"""

    fun render(
        context: Context,
        url: String,
        userAgent: String? = null,
        timeoutMs: Long = 35_000L,
        sniffMedia: Boolean = false,
    ): RenderResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Render must not run on the main thread" }
        gate.acquire()
        try {
            return renderLocked(context.applicationContext, url, userAgent, timeoutMs, sniffMedia)
        } finally {
            gate.release()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun renderLocked(context: Context, url: String, userAgent: String?, timeoutMs: Long, sniffMedia: Boolean): RenderResult {
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<RenderResult>(1)
        val holder = arrayOfNulls<WebView>(1)
        val handler = Handler(Looper.getMainLooper())
        val sniffed = CopyOnWriteArrayList<String>()

        handler.post {
            val web = WebView(context)
            holder[0] = web
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.mediaPlaybackRequiresUserGesture = false
            if (!userAgent.isNullOrBlank()) web.settings.userAgentString = userAgent

            val start = SystemClock.elapsedRealtime()
            var done = false
            var loadedAt = 0L
            var lastLength = -1
            var stable = 0
            var polls = 0
            var firstSniffAt = 0L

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
                            polls++
                            if (sniffMedia) {
                                if (sniffed.isNotEmpty() && firstSniffAt == 0L) firstSniffAt = now
                                if (polls == 2 || polls == 6 || polls == 12 || polls == 20) web.evaluateJavascript(PLAY_JS, null)
                                if (sniffed.isNotEmpty() && now - firstSniffAt >= 1200) {
                                    finish(RenderResult(web.url ?: url, html, true, sniffed.toList()))
                                } else if (now - start > timeoutMs) {
                                    finish(RenderResult(web.url ?: url, html, html.length > 500 && !challenge, sniffed.toList()))
                                } else {
                                    handler.postDelayed(this, POLL_MS)
                                }
                            } else {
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
            }

            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, pageUrl: String?) {
                    loadedAt = SystemClock.elapsedRealtime()
                    if (sniffMedia) view?.evaluateJavascript(PLAY_JS, null)
                    handler.removeCallbacks(poller)
                    handler.postDelayed(poller, POLL_MS)
                }

                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val full = request?.url?.toString().orEmpty()
                    if (sniffMedia && full.isNotEmpty() && MEDIA.containsMatchIn(full) && !sniffed.contains(full)) {
                        sniffed.add(full)
                    }
                    val target = full.substringBefore('?')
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
            return RenderResult(url, "", false, sniffed.toList())
        }
        return out[0] ?: RenderResult(url, "", false, sniffed.toList())
    }
}
