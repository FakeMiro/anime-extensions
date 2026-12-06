package eu.kanade.tachiyomi.animeextension.en.hentaitv

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URI

data class Card(val url: String, val title: String, val thumbnail: String?)
data class EpisodeItem(val url: String, val name: String, val number: Float)
data class Embed(val url: String, val name: String)
data class Subtitle(val url: String, val label: String)
data class Media(val hls: List<String>, val mp4: List<String>, val subtitles: List<Subtitle>) {
    val isEmpty: Boolean get() = hls.isEmpty() && mp4.isEmpty()
}
enum class StatusGuess { UNKNOWN, ONGOING, COMPLETED }
data class Details(
    val title: String,
    val description: String?,
    val thumbnail: String?,
    val genres: List<String>,
    val status: StatusGuess,
)

/**
 * Generic, selector-driven scraping helpers. This exact file is used both inside the
 * Extension Maker app (to test a site) and inside every generated extension.
 * Only jsoup + stdlib + android.util.Base64 are used.
 */
object Scrape {

    private val WS = Regex("[\\s\\u00A0]+")
    private val ICON_FILE = Regex("(?i)(^|[-_./])(icon|logo|flag|sprite|blank|spacer|pixel|loading|loader|avatar|emoji|badge)([-_.0-9]|$)")
    private val ICON_CLASS = Regex("(?i)(icon|logo|flag|badge|avatar|emoji)")
    private val BG_URL = Regex("""url\(\s*['"]?([^'")\s]+)['"]?\s*\)""")
    private val CHROME_CLASS = Regex("(?i)(menu|sidebar|footer|navbar|dropdown)")
    private val EP_NUM_LABEL = Regex("""(?i)\b(?:episode|ep\.?|eps\.?|e)\s*[-_#:.]?\s*(\d+(?:\.\d+)?)""")
    private val LEADING_NUM = Regex("""^\W*(\d+(?:\.\d+)?)""")
    private val HREF_NUM = Regex("""(?i)\b(?:episode|ep|e)[-_/ ]?(\d+(?:[.-]\d)?)""")
    private val TRAILING_NUM = Regex("""(\d+)$""")
    private val EP_LABEL_PREFIX = Regex("""(?i)^\W*(?:episode|ep\.?|eps\.?)\s*[-_#:.]?\s*(\d+(?:\.\d+)?)""")
    private val PURE_NUM = Regex("""^\d+(\.\d+)?$""")
    private val JUNK_EMBED = Regex("(?i)(disqus|facebook\\.com|twitter\\.com|recaptcha|googletagmanager|doubleclick|adsbygoogle|youtube\\.com|youtu\\.be|about:blank|\\.(jpe?g|png|gif|webp|svg|css|js|ico)(\\?|$))")
    private val SERVER_HINT = Regex("(?i)(mirror|server|player|host|stream|source|embed|video)")
    private val BASE64_CHARS = Regex("^[A-Za-z0-9+/=_-]+$")
    private val IFRAME_SRC = Regex("""(?i)<iframe[^>]+src\s*=\s*["']([^"']+)["']""")
    private val M3U8 = Regex("""(?:https?:)?//[^\s"'<>\\()]+?\.m3u8[^\s"'<>\\()]*""")
    private val MP4 = Regex("""(?:https?:)?//[^\s"'<>\\()]+?\.mp4[^\s"'<>\\()]*""")
    private val SUB = Regex("""(?:https?:)?//[^\s"'<>\\()]+?\.(?:vtt|srt)[^\s"'<>\\()]*""")
    private val SUB_LABEL = Regex("""label\W{1,4}([A-Za-z][A-Za-z ]{1,19})""")
    private val PACKED = Regex("""\}\('(.*)',\s*(\d+),\s*(\d+),\s*'(.*?)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
    private val WORD = Regex("""\b\w+\b""")
    private val STATUS_LABEL = Regex("""(?i)\bstatus\b\s*[:：]?\s*(currently airing|ongoing|airing|releasing|completed|complete|finished airing|finished)""")
    private val ONGOING_WORD = Regex("""(?i)\b(ongoing|currently airing)\b""")
    private val DONE_WORD = Regex("""(?i)\b(completed|finished airing)\b""")
    private val DESC_LABEL = Regex("""(?i)^(synopsis|overview|description|plot|summary)\s*[:\-–]?\s*""")
    private const val GENRE_LINKS =
        "a[href*=/genre], a[href*=/genres], a[href*=genre=], a[href*=/category/], a[href*=/tag/], a[href*=/tags/]"
    private const val DESC_CANDIDATES =
        "[itemprop=description], [class*=synops], [class*=overview], [class*=plot], [class*=summary], " +
            "[class*=storyline], [class*=description], [class*=desc], [id*=synops], [id*=overview], [id*=description]"

    // ------------------------------------------------------------------ urls

    /** Text of a node with a space between every text fragment (jsoup text() glues inline tags together). */
    fun spacedText(node: Node): String {
        val sb = StringBuilder()
        collectText(node, sb)
        return clean(sb.toString())
    }

    private fun collectText(node: Node, sb: StringBuilder) {
        if (node is TextNode) {
            sb.append(node.text()).append(' ')
        } else if (node is Element) {
            val t = node.tagName()
            if (t == "script" || t == "style") return
            for (c in node.childNodes()) collectText(c, sb)
        } else {
            for (c in node.childNodes()) collectText(c, sb)
        }
    }

    fun clean(s: String?): String = WS.replace(s.orEmpty(), " ").trim()

    fun hostOf(url: String): String =
        try { URI(url).host.orEmpty().lowercase().removePrefix("www.") } catch (e: Exception) { "" }

    fun originOf(url: String): String = try {
        val u = URI(url)
        val port = if (u.port > 0) ":${u.port}" else ""
        "${u.scheme}://${u.host}$port"
    } catch (e: Exception) {
        url.substringBefore("://") + "://" + url.substringAfter("://").substringBefore('/')
    }

    fun absoluteUrl(href: String, baseUrl: String): String {
        val h = href.trim()
        if (h.isEmpty()) return h
        if (h.startsWith("http://") || h.startsWith("https://")) return h
        if (h.startsWith("//")) return "https:$h"
        return try {
            URI(baseUrl).resolve(h).toString()
        } catch (e: Exception) {
            if (h.startsWith("/")) baseUrl.trimEnd('/') + h else baseUrl.trimEnd('/') + "/" + h
        }
    }

    /** Same-site urls become "/path?query" so a domain change does not break saved entries. */
    fun relativeUrl(url: String, baseUrl: String): String {
        val u = try { URI(url) } catch (e: Exception) { return url }
        val uh = u.host?.lowercase()?.removePrefix("www.") ?: return url
        if (uh != hostOf(baseUrl)) return url
        val path = u.rawPath.orEmpty().ifEmpty { "/" }
        val q = u.rawQuery?.let { "?$it" }.orEmpty()
        return path + q
    }

    private fun linkHref(a: Element, baseUrl: String): String =
        a.absUrl("href").ifEmpty { absoluteUrl(a.attr("href"), baseUrl) }

    fun validHref(raw: String): Boolean {
        val h = raw.trim()
        return h.isNotEmpty() && !h.startsWith("#") && !h.startsWith("javascript:") &&
            !h.startsWith("mailto:") && !h.startsWith("tel:")
    }

    fun inChrome(el: Element): Boolean = el.parents().any {
        val t = it.tagName()
        t == "nav" || t == "footer" || t == "aside" || CHROME_CLASS.containsMatchIn(it.className())
    }

    // ---------------------------------------------------------------- images

    fun imageUrl(img: Element): String? {
        for (a in listOf("data-src", "data-lazy-src", "data-original", "data-cfsrc", "data-lazy", "data-img", "src")) {
            val v = img.attr(a).trim()
            if (v.isNotEmpty() && !v.startsWith("data:")) {
                return img.absUrl(a).ifEmpty { v }
            }
        }
        for (a in listOf("data-srcset", "srcset")) {
            val v = img.attr(a).trim()
            if (v.isNotEmpty()) {
                val first = v.split(",").first().trim().substringBefore(" ")
                if (first.isNotEmpty() && !first.startsWith("data:")) return absoluteUrl(first, img.baseUri())
            }
        }
        return null
    }

    fun isIconImg(img: Element): Boolean {
        val src = imageUrl(img) ?: return true
        val noQuery = src.lowercase().substringBefore('?')
        if (noQuery.endsWith(".svg")) return true
        if (ICON_FILE.containsMatchIn(noQuery.substringAfterLast('/'))) return true
        if (ICON_CLASS.containsMatchIn(img.className())) return true
        val w = img.attr("width").toIntOrNull()
        val h = img.attr("height").toIntOrNull()
        if ((w != null && w in 1..48) || (h != null && h in 1..48)) return true
        return false
    }

    fun cardThumb(el: Element): String? {
        for (img in el.select("img")) {
            if (isIconImg(img)) continue
            imageUrl(img)?.let { return it }
        }
        val keys = listOf("data-bg", "data-background", "data-image", "data-thumb", "data-poster")
        for (e in el.allElements) {
            for (k in keys) {
                val v = e.attr(k).trim()
                if (v.isNotEmpty() && !v.startsWith("data:")) return absoluteUrl(v, e.baseUri())
            }
            val st = e.attr("style")
            if (st.contains("url(")) {
                val u = BG_URL.find(st)?.groupValues?.get(1)
                if (u != null && !u.startsWith("data:")) return absoluteUrl(u, e.baseUri())
            }
        }
        return null
    }

    // ----------------------------------------------------------------- cards

    fun cardLink(card: Element): Element? {
        val valid = card.select("a[href]").filter { validHref(it.attr("href")) }
        return valid.firstOrNull { it.selectFirst("img") != null }
            ?: valid.firstOrNull { it.hasAttr("title") }
            ?: valid.firstOrNull { it.text().isNotBlank() }
            ?: valid.firstOrNull()
    }

    fun cardTitle(card: Element, link: Element?): String {
        clean(card.selectFirst("h1, h2, h3, h4, h5, h6")?.text()).takeIf { it.length >= 2 }?.let { return it }
        for (e in card.select("[class*=title], [class*=name]")) {
            val t = clean(e.text())
            if (t.length in 2..200) return t
        }
        clean(link?.attr("title")).takeIf { it.length >= 2 }?.let { return it }
        clean(card.selectFirst("img[alt]")?.attr("alt")).takeIf { it.length >= 2 }?.let { return it }
        clean(link?.text()).takeIf { it.length >= 2 }?.let { return it }
        return spacedText(card).take(120)
    }

    fun parseCard(el: Element, baseUrl: String): Card? {
        val link = cardLink(el) ?: return null
        val abs = linkHref(link, baseUrl)
        if (abs.isEmpty()) return null
        val rel = relativeUrl(abs, baseUrl)
        if (rel == "/" || rel.isEmpty()) return null
        val title = dedupeDouble(cardTitle(el, link))
        if (title.isBlank()) return null
        return Card(rel, title, cardThumb(el))
    }

    fun parseCards(doc: Document, itemSelector: String, baseUrl: String): List<Card> {
        if (itemSelector.isBlank()) return emptyList()
        val elements = try { doc.select(itemSelector) } catch (e: Exception) { return emptyList() }
        val seen = HashSet<String>()
        val out = ArrayList<Card>()
        for (el in elements) {
            val card = parseCard(el, baseUrl) ?: continue
            if (seen.add(card.url)) out.add(card)
        }
        return out
    }

    fun hasNextPage(doc: Document, nextSelector: String, itemCount: Int, pageSize: Int): Boolean {
        if (itemCount == 0) return false
        if (nextSelector.isNotBlank()) {
            return try { doc.selectFirst(nextSelector) != null } catch (e: Exception) { true }
        }
        val min = if (pageSize > 0) (pageSize * 3 / 4).coerceAtLeast(1) else 1
        return itemCount >= min
    }

    // --------------------------------------------------------------- details

    private fun isLogoHeading(h: Element, baseUrl: String): Boolean {
        val a = h.selectFirst("a[href]") ?: return false
        val href = a.absUrl("href").trimEnd('/')
        return href.isEmpty() || href.equals(originOf(baseUrl), true) || href.equals(baseUrl.trimEnd('/'), true)
    }

    fun titleElement(doc: Document, baseUrl: String, selector: String): Element? {
        if (selector.isNotBlank()) {
            val el = try { doc.selectFirst(selector) } catch (e: Exception) { null }
            if (el != null) return el
        }
        return doc.select("h1").firstOrNull { clean(it.text()).length >= 2 && !isLogoHeading(it, baseUrl) }
    }

    private fun metaContent(doc: Document, query: String): String =
        clean(doc.selectFirst(query)?.attr("content"))

    private val STATS_TITLE = Regex("""(?i)\d[\d,]*\s*(titles|episodes|videos|results|items)""")
    private val TITLE_SPLIT = Regex("""\s+[-|–—·»]\s+""")
    private val WATCH_TAIL = Regex("""(?i)\s+online(\s+free)?$|\s+free(\s+online)?$""")

    /** "Title Title" (the same text twice, e.g. heading plus image alt) becomes "Title". */
    fun dedupeDouble(s: String): String {
        val t = s.trim()
        if (t.length < 5) return t
        val half = t.length / 2
        if (t.length % 2 == 1 && t[half] == ' ' && t.substring(0, half).equals(t.substring(half + 1), ignoreCase = true)) {
            return t.substring(0, half)
        }
        if (t.length % 2 == 0 && t.substring(0, half).equals(t.substring(half), ignoreCase = true)) return t.substring(0, half)
        return t
    }

    private fun cleanMetaTitle(raw: String, site: String): String {
        var t = clean(raw)
        val parts = t.split(TITLE_SPLIT)
        if (parts.size > 1) {
            val kept = parts.filter { it.isNotBlank() && (site.isEmpty() || !it.contains(site, ignoreCase = true)) }
            t = (kept.firstOrNull() ?: parts.first()).trim()
        }
        if (t.startsWith("Watch ", ignoreCase = true)) t = WATCH_TAIL.replace(t.substring(6).trim(), "")
        return dedupeDouble(t.trim())
    }

    /** Best title: the page heading unless it looks like a banner, in which case the cleaned <title>. */
    private fun pageTitle(doc: Document, titleEl: Element?, baseUrl: String): String {
        val site = hostOf(baseUrl).substringBefore('.')
        val h1 = if (titleEl != null) clean(titleEl.text()) else ""
        val meta = cleanMetaTitle(metaContent(doc, "meta[property=og:title]").ifEmpty { clean(doc.title()) }, site)
        return when {
            h1.isEmpty() -> meta
            meta.isEmpty() -> dedupeDouble(h1)
            h1.length > 90 || STATS_TITLE.containsMatchIn(h1) -> meta
            meta.contains(h1, ignoreCase = true) -> dedupeDouble(h1)
            h1.contains(meta, ignoreCase = true) -> meta
            else -> dedupeDouble(h1)
        }
    }

    private fun descriptionText(el: Element): String {
        val paragraphs = el.select("p").map { clean(it.text()) }.filter { it.isNotEmpty() }
        val text = if (paragraphs.isNotEmpty()) paragraphs.joinToString("\n\n") else clean(el.text())
        return DESC_LABEL.replace(text, "").trim()
    }

    fun description(doc: Document, selector: String): String? {
        if (selector.isNotBlank()) {
            val el = try { doc.selectFirst(selector) } catch (e: Exception) { null }
            if (el != null) descriptionText(el).takeIf { it.isNotEmpty() }?.let { return it }
        }
        val best = doc.select(DESC_CANDIDATES)
            .filter { !inChrome(it) }
            .filter { it.text().length in 100..2500 && it.select("a").size <= 3 && it.select("li").size <= 2 }
            .maxByOrNull { it.text().length }
        if (best != null) descriptionText(best).takeIf { it.isNotEmpty() }?.let { return it }
        val meta = metaContent(doc, "meta[property=og:description]").ifEmpty { metaContent(doc, "meta[name=description]") }
        return meta.takeIf { it.length >= 40 }
    }

    fun genres(doc: Document, selector: String, titleEl: Element?): List<String> {
        if (selector.isNotBlank()) {
            return try {
                doc.select(selector).map { clean(it.text()) }.filter { it.isNotEmpty() }.distinct()
            } catch (e: Exception) { emptyList() }
        }
        var scope: Element? = titleEl ?: doc.body()
        while (scope != null) {
            val found = scope.select(GENRE_LINKS).filter { !inChrome(it) }
            if (found.isNotEmpty()) {
                if (found.size > 20) return emptyList()
                return found.map { clean(it.text()) }.filter { it.isNotEmpty() && it.length < 40 }.distinct()
            }
            scope = scope.parent()
        }
        return emptyList()
    }

    fun status(titleEl: Element?, doc: Document): StatusGuess {
        var region: Element? = titleEl ?: doc.body()
        var scope: Element? = region
        var levels = 0
        while (scope != null && levels < 5) {
            if (scope.text().length > 3000) break
            region = scope
            scope = scope.parent()
            levels++
        }
        val text = region?.text().orEmpty()
        STATUS_LABEL.find(text)?.groupValues?.get(1)?.lowercase()?.let { s ->
            return if (s.contains("complet") || s.contains("finish")) StatusGuess.COMPLETED else StatusGuess.ONGOING
        }
        if (ONGOING_WORD.containsMatchIn(text)) return StatusGuess.ONGOING
        if (DONE_WORD.containsMatchIn(text)) return StatusGuess.COMPLETED
        return StatusGuess.UNKNOWN
    }

    fun thumbnail(doc: Document, selector: String, title: String, titleEl: Element?): String? {
        if (selector.isNotBlank()) {
            val el = try { doc.selectFirst(selector) } catch (e: Exception) { null }
            if (el != null) {
                val img = if (el.tagName() == "img") el else el.selectFirst("img")
                img?.let { imageUrl(it) }?.let { return it }
            }
        }
        if (title.length > 3) {
            val match = doc.select("img").firstOrNull {
                !isIconImg(it) && it.attr("alt").contains(title, ignoreCase = true)
            }
            match?.let { imageUrl(it) }?.let { return it }
        }
        metaContent(doc, "meta[property=og:image]").takeIf { it.isNotEmpty() }?.let {
            return absoluteUrl(it, doc.location())
        }
        var scope: Element? = titleEl
        while (scope != null) {
            val img = scope.select("img").firstOrNull { !isIconImg(it) }
            if (img != null) return imageUrl(img)
            scope = scope.parent()
        }
        return null
    }

    fun parseDetails(
        doc: Document,
        baseUrl: String,
        titleSel: String,
        descSel: String,
        thumbSel: String,
        genreSel: String,
    ): Details {
        val titleEl = titleElement(doc, baseUrl, titleSel)
        val title = pageTitle(doc, titleEl, baseUrl)
        return Details(
            title = title,
            description = description(doc, descSel),
            thumbnail = thumbnail(doc, thumbSel, title, titleEl),
            genres = genres(doc, genreSel, titleEl),
            status = status(titleEl, doc),
        )
    }

    // -------------------------------------------------------------- episodes

    fun episodeNumber(name: String, href: String): Float? {
        EP_NUM_LABEL.find(name)?.groupValues?.get(1)?.toFloatOrNull()?.let { return it }
        LEADING_NUM.find(name)?.groupValues?.get(1)?.toFloatOrNull()?.let { return it }
        val path = href.substringBefore('?').trimEnd('/')
        HREF_NUM.findAll(path).lastOrNull()?.groupValues?.get(1)?.replace('-', '.')?.toFloatOrNull()?.let { return it }
        TRAILING_NUM.find(path)?.groupValues?.get(1)?.toFloatOrNull()?.let { return it }
        return null
    }

    private class RawEpisode(val url: String, val name: String, val number: Float?)

    private fun fmt(f: Float): String = if (f % 1f == 0f) f.toInt().toString() else f.toString()

    private fun episodeName(text: String, number: Float?): String {
        val label = EP_LABEL_PREFIX.find(text)
        if (label != null) return "Episode " + label.groupValues[1]
        if (text.isEmpty()) return if (number != null) "Episode ${fmt(number)}" else "Episode"
        if (PURE_NUM.matches(text)) return "Episode $text"
        if (text.length > 60 && number != null) return "Episode ${fmt(number)}"
        return text.take(80)
    }

    /** Returns episodes newest first. */
    fun parseEpisodes(doc: Document, selector: String, baseUrl: String): List<EpisodeItem> {
        if (selector.isBlank()) return emptyList()
        val els = try { doc.select(selector) } catch (e: Exception) { return emptyList() }
        val raw = ArrayList<RawEpisode>()
        val seen = HashSet<String>()
        for (el in els) {
            val a = (if (el.tagName() == "a" && el.hasAttr("href")) el else el.selectFirst("a[href]")) ?: continue
            if (!validHref(a.attr("href"))) continue
            val abs = linkHref(a, baseUrl)
            if (abs.isEmpty()) continue
            val rel = relativeUrl(abs, baseUrl)
            if (!seen.add(rel)) continue
            var text = spacedText(el)
            if (text.isEmpty()) text = clean(a.attr("title"))
            text = text.take(160)
            val number = episodeNumber(text, rel)
            val name = episodeName(text, number)
            raw.add(RawEpisode(rel, name, number))
        }
        if (raw.isEmpty()) return emptyList()
        if (raw.all { it.number != null }) {
            val first = raw.first().number!!
            val last = raw.last().number!!
            val ordered = if (first < last) raw.reversed() else raw
            return ordered.map { EpisodeItem(it.url, it.name, it.number!!) }
        }
        return raw.mapIndexed { i, r -> EpisodeItem(r.url, r.name, (raw.size - i).toFloat()) }
    }

    // ---------------------------------------------------------------- videos

    private fun decodeBase64Text(s: String): String? {
        if (s.length < 16 || !BASE64_CHARS.matches(s)) return null
        return try {
            val bytes = android.util.Base64.decode(s, android.util.Base64.DEFAULT)
            val text = String(bytes, Charsets.UTF_8)
            if (text.contains("http") || text.contains("<iframe", true)) text else null
        } catch (e: Exception) {
            null
        }
    }

    fun hostLabel(url: String): String {
        val h = hostOf(if (url.startsWith("//")) "https:$url" else url)
        val label = h.substringBefore('.').ifEmpty { "Server" }
        return label.replaceFirstChar { it.uppercase() }
    }

    fun findEmbeds(doc: Document, pageUrl: String): List<Embed> {
        val found = LinkedHashMap<String, String>()
        fun add(raw: String?, label: String?) {
            var u = raw?.trim().orEmpty()
            if (u.isEmpty()) return
            val decoded = decodeBase64Text(u)
            if (decoded != null) {
                val inner = IFRAME_SRC.find(decoded)?.groupValues?.get(1)
                    ?: decoded.trim().takeIf { it.startsWith("http") || it.startsWith("//") }
                if (inner != null) u = inner
            }
            if (!(u.startsWith("http") || u.startsWith("//") || u.startsWith("/"))) return
            val abs = absoluteUrl(u, pageUrl)
            if (JUNK_EMBED.containsMatchIn(abs)) return
            val l = clean(label)
            found.putIfAbsent(abs, if (l.isNotEmpty() && l.length <= 30) l else hostLabel(abs))
        }
        for (f in doc.select("iframe")) {
            add(f.attr("src").ifEmpty { f.attr("data-src") }.ifEmpty { f.attr("data-lazy-src") }, f.attr("title"))
        }
        val dataAttrs = listOf("data-src", "data-video", "data-embed", "data-url", "data-link", "data-iframe", "data-player", "data-stream")
        for (el in doc.allElements) {
            val tag = el.tagName()
            if (tag == "iframe" || tag == "img" || tag == "source" || tag == "script" || tag == "link") continue
            if (tag == "option") {
                val select = el.parent()
                val hint = select?.className().orEmpty() + " " + select?.id().orEmpty() + " " + select?.attr("name").orEmpty()
                if (SERVER_HINT.containsMatchIn(hint)) add(el.attr("value"), el.text())
                continue
            }
            val raw = dataAttrs.map { el.attr(it) }.firstOrNull { it.isNotBlank() } ?: continue
            val r = raw.trim()
            if (r.startsWith("http") || r.startsWith("//") || decodeBase64Text(r) != null) add(r, el.text())
        }
        val names = HashMap<String, Int>()
        val out = ArrayList<Embed>()
        for ((url, name) in found) {
            val n = (names[name] ?: 0) + 1
            names[name] = n
            out.add(Embed(url, if (n > 1) "$name $n" else name))
        }
        return out
    }

    private fun decodeBase(s: String, radix: Int): Int? {
        if (radix < 2 || radix > 62) return null
        var result = 0L
        for (ch in s) {
            val d = when (ch) {
                in '0'..'9' -> ch - '0'
                in 'a'..'z' -> ch - 'a' + 10
                in 'A'..'Z' -> ch - 'A' + 36
                else -> return null
            }
            if (d >= radix) return null
            result = result * radix + d
            if (result > Int.MAX_VALUE) return null
        }
        return result.toInt()
    }

    private fun unpackPacked(script: String): List<String> {
        val out = ArrayList<String>()
        for (m in PACKED.findAll(script)) {
            val payload = m.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val radix = m.groupValues[2].toIntOrNull() ?: continue
            val dict = m.groupValues[4].split("|")
            out.add(
                WORD.replace(payload) { mr ->
                    val idx = decodeBase(mr.value, radix)
                    if (idx != null && idx < dict.size && dict[idx].isNotEmpty()) dict[idx] else mr.value
                },
            )
        }
        return out
    }

    /** Original text plus the output of any Dean Edwards packed scripts found in it. */
    fun expand(text: String): String {
        var current = text
        val sb = StringBuilder(text)
        for (round in 0 until 3) {
            val unpacked = unpackPacked(current)
            if (unpacked.isEmpty()) break
            current = unpacked.joinToString("\n")
            sb.append('\n').append(current)
        }
        return sb.toString()
    }

    /** Streams the page requested while it ran ([sniffed]) first, then those found in its text. */
    fun mediaFrom(sniffed: List<String>, text: String, pageUrl: String): Media {
        val base = findMedia(text, pageUrl)
        if (sniffed.isEmpty()) return base
        val hls = LinkedHashSet<String>()
        val mp4 = LinkedHashSet<String>()
        for (u in sniffed) {
            val path = u.substringBefore('?').lowercase()
            if (path.endsWith(".m3u8")) hls.add(u) else if (path.endsWith(".mp4") || path.endsWith(".webm")) mp4.add(u)
        }
        hls.addAll(base.hls)
        mp4.addAll(base.mp4)
        return Media(hls.toList(), mp4.toList(), base.subtitles)
    }

    fun findMedia(raw: String, pageUrl: String): Media {
        val text = raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val hls = M3U8.findAll(text).map { absoluteUrl(it.value, pageUrl) }.distinct().toList()
        val mp4 = MP4.findAll(text).map { absoluteUrl(it.value, pageUrl) }
            .filter { !it.contains("preview", true) && !it.contains("trailer", true) }
            .distinct().toList()
        val subs = ArrayList<Subtitle>()
        var i = 0
        for (m in SUB.findAll(text)) {
            val url = absoluteUrl(m.value, pageUrl)
            if (subs.any { it.url == url }) continue
            i++
            val window = text.substring(m.range.last + 1, minOf(text.length, m.range.last + 160))
            val label = SUB_LABEL.find(window)?.groupValues?.get(1)?.trim()
            subs.add(Subtitle(url, label ?: "Subtitle $i"))
        }
        return Media(hls, mp4, subs)
    }
}
