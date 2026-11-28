package rulegen

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 用 Animeko web-selector 的默认 matchVideo 规则检查播放页加载的地址。
 * 正则抄自 open-ani/animeko 的 SelectorSearchConfig.MatchVideoConfig（提交 da675dd）。
 * 匹配上只说明 Animeko 有机会找到视频，不代表一定能播放。
 */
internal class VideoProbe {
    private val seen = LinkedHashMap<String, String>() // 脱敏后的地址 -> 类型

    var found = false
        private set
    var nested = false
        private set

    // 默认规则匹配不到、需要写进规则里的视频地址形式
    private val extras = LinkedHashSet<String>()

    /** 需要覆盖默认值时返回要写进规则的 matchVideo，否则返回 null。 */
    fun matchVideo(): JsonObject? = if (extras.isEmpty()) null else buildJsonObject {
        put("enableNestedUrl", true)
        put("matchNestedUrl", NESTED.pattern)
        put("matchVideoUrl", (listOf(VIDEO.pattern) + extras.map { "($it)" }).joinToString("|"))
    }

    fun clear() {
        seen.clear()
        found = false
        nested = false
        extras.clear()
    }

    /** 返回 true 表示有新信息。 */
    fun add(url: String): Boolean {
        if (!url.startsWith("http")) return false
        // 与 Animeko 的顺序一致：先判断是否是需要继续打开的嵌套页面
        val extra = if (NESTED.containsMatchIn(url) || VIDEO.containsMatchIn(url)) null
        else EXTRA.firstOrNull { Regex(it).containsMatchIn(url) }
        val isNew = extra != null && extras.add(extra)
        if (extra != null) found = true
        val kind = when {
            NESTED.containsMatchIn(url) -> "嵌套播放页"
            VIDEO.containsMatchIn(url) -> "视频地址"
            extra != null -> "视频地址（已补充匹配规则）"
            OTHER.containsMatchIn(url) -> "未匹配"
            else -> return false
        }
        // 查询参数里常有令牌，诊断信息里不保留
        val short = url.substringBefore('#').let { if ('?' in it) it.substringBefore('?') + "?…" else it }.take(200)
        if (short in seen) return isNew
        if (seen.size >= MAX) {
            // 优先丢掉未匹配的
            seen.remove(seen.entries.firstOrNull { it.value == "未匹配" }?.key ?: seen.keys.first())
        }
        seen[short] = kind
        if (kind == "视频地址") found = true
        if (kind == "嵌套播放页") nested = true
        return true
    }

    fun report(): List<String> = seen.map { "${it.value} ${it.key}" }

    private companion object {
        const val MAX = 25
        val NESTED = Regex("""^.+(m3u8|vip|xigua\.php).+\?""")
        val VIDEO = Regex(
            """(^http(s)?:\/\/(?!.*http(s)?:\/\/).+((\.mp4)|(\.mkv)|(m3u8)).*(\?.+)?)|(akamaized)|(bilivideo.com)""",
        )
        /** 地址里没有扩展名的常见视频形式：字节系对象存储，以及用参数声明类型的直链。 */
        val EXTRA = listOf(
            """^https?://[^/?#]+/[^?#]*/video/tos/""",
            """^https?://[^?#]+\?([^#]*&)?mime_type=video_""",
        )

        /** 默认规则匹配不到、但可能与播放有关的地址，只用于诊断。 */
        val OTHER = Regex("""[?&]url=|/play|player|\.flv|\.ts(\?|$)|\.m4s|/video|/jx""", RegexOption.IGNORE_CASE)
    }
}
