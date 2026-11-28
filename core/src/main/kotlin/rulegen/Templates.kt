package rulegen

import java.net.URI
import java.net.URLEncoder

/** 把实际抓到的网址、请求体、请求头换成规则里的模板。 */
internal object Templates {
    private val SKIP_HEADERS = setOf(
        "accept", "accept-language", "accept-encoding", "content-length", "user-agent", "referer", "cookie", "host", "connection",
    )
    private const val PAGE_KEYS = "page|page_number|pageNum|pageNo|pn|current"
    private const val SIZE_KEYS = "pageSize|page_size|items_per_page|limit|per_page|perPage|size"

    data class Paged(val url: String, val body: String, val size: Int?)

    private fun token(value: String) = Regex("(?<![\\w.%])" + Regex.escape(value) + "(?![\\w.%])")

    /** value 是否作为独立的一段出现（避免 ID "1" 匹配到 "v1.0" 或 "101"）。 */
    fun hasToken(text: String, value: String) = value.isNotEmpty() && token(value).containsMatchIn(text)

    /** 只在网址的路径、查询参数和 # 部分里替换，不动域名和端口。 */
    fun subIdInUrl(url: String, value: String, placeholder: String): String {
        val start = url.indexOf("://").let { if (it < 0) 0 else url.indexOf('/', it + 3) }
        if (start < 0) return url
        return url.substring(0, start) + subId(url.substring(start), value, placeholder)
    }

    fun urlHasId(url: String, value: String) = subIdInUrl(url, value, "\u0000") != url

    fun subId(text: String, value: String, placeholder: String): String =
        if (value.isEmpty()) text else token(value).replace(text) { placeholder }

    private fun forms(keyword: String): List<String> {
        val plus = URLEncoder.encode(keyword, "UTF-8")
        return listOf(keyword, plus.replace("+", "%20"), plus).distinct()
    }

    fun hasKeyword(text: String, keyword: String) = forms(keyword).any { text.contains(it, ignoreCase = true) }

    fun subKeyword(text: String, keyword: String): String =
        forms(keyword).fold(text) { acc, f -> acc.replace(f, "{keyword}", ignoreCase = true) }

    /** 把页码/每页条数换成 {page}/{pageSize}。 */
    fun paginate(url: String, body: String): Paged {
        var size: Int? = null
        val grab = { m: MatchResult -> size = m.groupValues[2].toIntOrNull(); m.groupValues[1] + "{pageSize}" }
        var b = Regex("(\"(?:$PAGE_KEYS)\"\\s*:\\s*)(\\d+)").replace(body) { it.groupValues[1] + "{page}" }
        b = Regex("(\"(?:$SIZE_KEYS)\"\\s*:\\s*)(\\d+)").replace(b, grab)
        var u = Regex("([?&](?:$PAGE_KEYS)=)\\d+").replace(url) { it.groupValues[1] + "{page}" }
        u = Regex("([?&](?:$SIZE_KEYS)=)(\\d+)").replace(u, grab)
        return Paged(u, b, size)
    }

    /** 页面 JS 自己加的请求头（如 apikey）；浏览器自动带的不要。 */
    fun headersText(records: List<CaptureRecord>): String {
        val seen = HashSet<String>()
        val lines = ArrayList<String>()
        for (r in records) for ((k, v) in r.headers) {
            val lower = k.lowercase()
            if (lower in SKIP_HEADERS || lower.startsWith("sec-")) continue
            if (lower == "content-type" && "json" in v.lowercase()) continue
            if (seen.add(lower)) lines += "$k: $v"
        }
        return lines.joinToString("\n")
    }

    fun origin(url: String): String = try {
        URI(url).let { "${it.scheme}://${it.authority}" }
    } catch (_: Exception) { "" }

    fun resolve(base: String, ref: String): String = try {
        URI(base).resolve(ref.trim().replace(" ", "%20")).toString()
    } catch (_: Exception) { ref }

    /** 用来比较两个网址是否指向同一个页面。 */
    fun samePageKey(url: String): String = url.substringBefore('#').trimEnd('/')
}
