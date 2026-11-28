package rulegen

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

    fun clear() {
        seen.clear()
        found = false
        nested = false
    }

    /** 返回 true 表示有新信息。 */
    fun add(url: String): Boolean {
        if (!url.startsWith("http")) return false
        // 与 Animeko 的顺序一致：先判断是否是需要继续打开的嵌套页面
        val kind = when {
            NESTED.containsMatchIn(url) -> "嵌套播放页"
            VIDEO.containsMatchIn(url) -> "视频地址"
            OTHER.containsMatchIn(url) -> "未匹配"
            else -> return false
        }
        // 查询参数里常有令牌，诊断信息里不保留
        val short = url.substringBefore('#').let { if ('?' in it) it.substringBefore('?') + "?…" else it }.take(200)
        if (short in seen) return false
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
        /** 默认规则匹配不到、但可能与播放有关的地址，只用于诊断。 */
        val OTHER = Regex("""[?&]url=|/play|player|\.flv|\.ts(\?|$)|\.m4s|/video|/jx""", RegexOption.IGNORE_CASE)
    }
}
