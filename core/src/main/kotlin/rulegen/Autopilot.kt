package rulegen

/** 自动操作需要的页面能力，由应用实现。所有方法都在自动操作线程上调用。 */
interface Pilot {
    /** 调用 capture.js 的 __rg.<fn>(...)，返回字符串结果。 */
    fun call(fn: String, vararg args: String): String

    /** 回到站点首页并等待加载完。 */
    fun openHome()

    /** 等到 until 成立或超时，返回最新进度。被取消时应立即返回。 */
    fun await(timeoutMs: Long, until: (Progress) -> Boolean): Progress

    fun cancelled(): Boolean

    fun status(text: String)
}

/**
 * 替用户做三个动作：搜索、点进结果、点第一集。识别工作全部交给 Analyzer，
 * 所以任何一步没成功时停下来即可，用户手动做完这一步，进度照常推进。
 */
object Autopilot {
    private const val SEARCH_WAIT = 12_000L
    private const val STEP_WAIT = 10_000L

    private fun searched(p: Progress) = p.search.state == StageState.DONE
    private fun detailed(p: Progress) = p.detail.state == StageState.DONE
    private fun played(p: Progress) = p.play.state == StageState.DONE || p.play.state == StageState.NOT_NEEDED

    /** 返回结束时给用户看的一句话。 */
    fun run(pilot: Pilot, keyword: String): String {
        var now = pilot.await(0) { true }
        if (!searched(now)) {
            pilot.status("正在打开首页……")
            pilot.openHome()
            if (pilot.cancelled()) return STOPPED
            pilot.status("正在搜索「$keyword」……")
            var typed = pilot.call("fillSearch", keyword)
            if (typed == "no-input" && pilot.call("openSearch") == "ok") {
                pilot.await(1_500) { false }
                typed = pilot.call("fillSearch", keyword)
            }
            if (pilot.cancelled()) return STOPPED
            if (!typed.startsWith("ok")) return "没找到搜索框。${now.hint}"
            now = pilot.await(SEARCH_WAIT, ::searched)
            if (pilot.cancelled()) return STOPPED
            if (!searched(now)) return "自动搜索没认出结果。${now.hint}"
            // 接口站点常常稍后才返回数量更多的结果，再等一下页面稳定
            now = pilot.await(1_500) { false }
        }
        if (!detailed(now)) {
            pilot.status("正在点进搜索结果……")
            pilot.call("clickResult", keyword)
            now = pilot.await(STEP_WAIT, ::detailed)
            if (pilot.cancelled()) return STOPPED
            if (!detailed(now)) return "自动进入详情没成功。${now.hint}"
        }
        if (!played(now)) {
            pilot.status("正在点第一集……")
            pilot.await(1_000) { false }
            pilot.call("clickEpisode")
            now = pilot.await(STEP_WAIT / 2, ::played)
            if (!played(now) && !pilot.cancelled() && pilot.call("clickPlay") == "ok") {
                now = pilot.await(STEP_WAIT, ::played)
            }
            if (pilot.cancelled()) return STOPPED
            if (!played(now)) return "没抓到播放地址。${now.hint}"
        }
        return "识别完成，可以复制或分享规则；能否播放请在 Animeko 里确认"
    }

    private const val STOPPED = "已停止自动操作，可以继续手动浏览"
}
