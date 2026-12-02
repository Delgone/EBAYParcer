import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.time.LocalTime
import java.time.format.DateTimeFormatter

// ───────────────────────────── Настройки ─────────────────────────────
const val APP_NAME = "EbayImagePipeline"
const val CANVAS_SIZE = 2000
const val OBJECT_RATIO = 0.85
const val JPEG_QUALITY = 0.95f
const val MIN_DELAY = 2.0
const val MAX_DELAY = 5.0
const val DEFAULT_MAX_PAGES = 20

val IMG_SELECTORS = listOf(
    "div.ux-image-carousel-item.active img",
    "div.ux-image-carousel img",
    "[class*='gallery'] img",
    "[class*='image-viewer'] img"
)

val NEXT_PAGE_SELECTORS = listOf(
    "a.pagination__next",
    "a[type='next']",
    "a[aria-label*='next' i]"
)

val LOCATION_MODES = linkedMapOf<String, String?>(
    "Как в ссылке" to null,
    "Весь мир (LH_PrefLoc=2)" to "2",
    "Только США (LH_PrefLoc=1)" to "1"
)

// ───────────────────────────── Логирование ─────────────────────────────
object Log {
    // GUI подписывается сюда и выводит строки в окно
    var listener: ((String) -> Unit)? = null
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss")

    private fun write(level: String, msg: String) {
        val line = "${LocalTime.now().format(timeFormat)} [$level] $msg"
        listener?.invoke(line)
    }

    fun info(msg: String) = write("INFO", msg)
    fun warning(msg: String) = write("WARNING", msg)
    fun error(msg: String) = write("ERROR", msg)
}

fun sleepRandom(min: Double, max: Double) {
    val seconds = min + Math.random() * (max - min)
    Thread.sleep((seconds * 1000).toLong())
}

// ───────────────────────── Работа со ссылками ─────────────────────────
fun cleanUrl(u: String): String {
    return u.replace("&amp;", "&").replace("&;", "&").replace(";&", "&").trim()
}

fun readUrls(file: File): List<String> {
    val result = mutableListOf<String>()
    for (line in file.readLines(Charsets.UTF_8)) {
        val l = line.removePrefix("\uFEFF").trim()
        if (l.isEmpty() || l.startsWith("#")) continue
        result.add(cleanUrl(l))
    }
    return result
}

fun classifyUrl(url: String): String {
    val uri = try {
        URI(url)
    } catch (e: Exception) {
        return "unknown"
    }
    val path = (uri.path ?: "").lowercase()
    val query = (uri.query ?: "").lowercase()

    if (path.contains("/itm/")) return "item"
    val searchParts = listOf("/sch/", "/str/", "/usr/", "/b/")
    if (searchParts.any { path.contains(it) } || query.contains("_nkw=") || query.contains("_ssn=")) {
        return "search"
    }
    return "unknown"
}

fun normalizeItemUrl(href: String): String? {
    val match = Regex("/itm/(?:[^/?#]+/)?(\\d{9,})").find(href) ?: return null
    val host = try {
        URI(href).host
    } catch (e: Exception) {
        null
    } ?: "www.ebay.com"
    return "https://$host/itm/${match.groupValues[1]}"
}

// разбираем query в список пар (ключ, значение)
private fun parseQuery(query: String?): MutableList<Pair<String, String>> {
    val result = mutableListOf<Pair<String, String>>()
    if (query.isNullOrEmpty()) return result
    for (part in query.split("&")) {
        if (part.isEmpty()) continue
        val kv = part.split("=", limit = 2)
        val key = URLDecoder.decode(kv[0], "UTF-8")
        val value = URLDecoder.decode(kv.getOrElse(1) { "" }, "UTF-8")
        result.add(key to value)
    }
    return result
}

private fun buildUrl(url: String, params: List<Pair<String, String>>): String {
    val base = url.substringBefore("#").substringBefore("?")
    val query = params.joinToString("&") {
        URLEncoder.encode(it.first, "UTF-8") + "=" + URLEncoder.encode(it.second, "UTF-8")
    }
    return if (query.isEmpty()) base else "$base?$query"
}

fun withPageNumber(url: String, n: Int): String {
    val params = parseQuery(URI(url).rawQuery).filter { it.first != "_pgn" }.toMutableList()
    params.add("_pgn" to n.toString())
    return buildUrl(url, params)
}

fun applyLocation(url: String, pref: String?): String {
    if (pref == null) return url
    val params = parseQuery(URI(url).rawQuery).filter { it.first != "LH_PrefLoc" }.toMutableList()
    params.add("LH_PrefLoc" to pref)
    return buildUrl(url, params)
}

fun extractId(pageUrl: String): String {
    val match = Regex("/(?:itm|p|dp)/(?:[^/?#]+/)?(\\d{6,})").find(pageUrl)
    if (match != null) return match.groupValues[1]

    val tail = pageUrl.replace(Regex("[?#].*$"), "").trimEnd('/').split("/").last()
    val id = tail.replace(Regex("[^\\w\\-]"), "_")
    return if (id.isEmpty()) "unknown" else id
}

fun upscaleUrl(src: String): String {
    return Regex("s-l\\d+").replace(src, "s-l1600")
}
