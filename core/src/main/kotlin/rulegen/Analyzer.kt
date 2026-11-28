package rulegen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

enum class StageState { WAITING, DONE, PROBLEM, NOT_NEEDED }

data class Stage(val state: StageState, val detail: String = "")

enum class Mode { NONE, JSON_API, HTML }

data class Progress(
    val mode: Mode,
    val search: Stage,
    val detail: Stage,
    val play: Stage,
    val rule: JsonObject?,
    /** 给用户看的下一步操作提示。 */
    val hint: String,
) {
    private fun ok(s: Stage) = s.state == StageState.DONE || s.state == StageState.NOT_NEEDED
    val complete: Boolean get() = rule != null && ok(search) && ok(detail) && ok(play)
}

/**
 * 边浏览边识别：不关心页面是自动操作的还是用户手动点的，只看抓到的请求和看到过的页面。
 * 每个阶段一旦识别出来就保留，卡住时继续浏览即可，不需要从头再来。
 * 非线程安全，调用方需要在同一个线程里使用。
 */
class Analyzer(val keyword: String, var siteName: String = "示例动漫", var iconUrl: String = "") {

    private class Api(val record: CaptureRecord, val data: JsonElement)

    private class SearchHit(val api: Api, val ids: List<String>, val count: Int)

    private class HtmlSearch(val pageUrl: String, val rule: JsonObject, val report: TestReport)

    private class HtmlDetail(val config: Map<String, JsonElement>, val message: String, val note: String?)

    private val apis = ArrayList<Api>()
    private val pageUrls = LinkedHashSet<String>()
    private val rawPages = HashMap<String, String?>() // 值为 null 表示取过但失败

    private var search: SearchHit? = null
    private var htmlSearch: HtmlSearch? = null
    private var htmlDetail: HtmlDetail? = null
    private val probe = VideoProbe()
    private var searchProblem = ""
    private var detailProblem = ""

    private var progress = Progress(
        Mode.NONE, Stage(StageState.WAITING), Stage(StageState.WAITING), Stage(StageState.WAITING), null, searchHint(),
    )

    fun snapshot(): Progress = progress

    /** 收到一条网络记录。只保留成功的 JSON 响应。 */
    fun add(record: CaptureRecord) {
        if (record.page.isNotEmpty()) rememberPage(record.page)
        if (record.type !in setOf("fetch", "xhr") || record.status !in 200..299) return
        val data = parse(record.response) ?: return
        apis += Api(record, data)
        // 控制内存：超出时丢掉最早的、且不是已选中搜索接口的记录
        while (apis.size > MAX_APIS) apis.removeAt(if (apis[0] === search?.api) 1 else 0)
        rebuild()
    }

    /** 页面（含内嵌框架）加载了一个资源。只在网页规则的详情识别完成后记录。 */
    fun resource(url: String) {
        if (search == null && htmlDetail != null && probe.add(url)) rebuild()
    }

    /** 给诊断信息用：播放时看到的相关地址（查询参数已去掉）。 */
    fun resourceReport(): List<String> = probe.report()

    /** 当前页面是否需要原始 HTML（不执行 JS 的版本）。只在需要时请求，避免触发站点的频率限制。 */
    fun needsRaw(url: String): Boolean {
        if (search != null || !url.startsWith("http")) return false
        if (Templates.samePageKey(url) in rawPages) return false
        val found = htmlSearch ?: return "{keyword}" in Templates.subKeyword(url, keyword)
        return htmlDetail == null && isDetailCandidate(found, url)
    }

    /** 原始 HTML 的获取结果；null 表示获取失败。 */
    fun raw(url: String, html: String?) {
        rawPages[Templates.samePageKey(url)] = html
    }

    /** 看到了一个页面。rendered 是渲染后的 DOM。 */
    fun page(url: String, rendered: String) {
        if (!url.startsWith("http")) return
        rememberPage(url)
        if (search == null && rendered.isNotBlank()) {
            if (htmlSearch == null) readSearchPage(url, rendered) else readDetailPage(url, rendered)
        }
        rebuild()
    }

    private fun rememberPage(url: String) {
        pageUrls += url
        while (pageUrls.size > MAX_PAGES) pageUrls.remove(pageUrls.first())
    }

    // ---------- HTML 站点 ----------

    private fun generate(html: String, searchUrl: String): Pair<JsonObject, TestReport>? {
        val rule = try {
            RuleGen.generateRule(html, keyword, searchUrl, siteName)
        } catch (_: GenerateException) { return null }
        return rule to RuleGen.testRule(rule, html, keyword)
    }

    private fun readSearchPage(url: String, rendered: String) {
        val template = Templates.subKeyword(url, keyword)
        if ("{keyword}" !in template) return
        val key = Templates.samePageKey(url)
        if (key !in rawPages) return // 等原始 HTML
        val raw = rawPages[key]
        if (raw == null) {
            searchProblem = "取不到搜索页的原始内容，无法确认 Animeko 能否读到结果"
            return
        }
        val result = generate(raw, template)
        if (result != null && result.second.ok) {
            htmlSearch = HtmlSearch(url, result.first, result.second)
            searchProblem = ""
        } else {
            searchProblem = if (generate(rendered, template)?.second?.ok == true)
                "结果由网页脚本生成，原始页面里没有；暂时也没抓到可用的搜索接口"
            else "搜索页上没认出结果列表（${result?.second?.message ?: "找不到带链接的关键词"}）：" +
                "可能没有结果、需要验证、搜索太频繁，或页面结构暂不支持"
        }
    }

    private fun isDetailCandidate(found: HtmlSearch, url: String): Boolean {
        if (Templates.samePageKey(url) == Templates.samePageKey(found.pageUrl)) return false
        val key = Templates.samePageKey(url)
        if (found.report.links.any { Templates.samePageKey(Templates.resolve(found.pageUrl, it)) == key }) return true
        // 详情页可能发生过跳转：同站、不是首页、也不是另一个搜索页时同样尝试
        val path = url.substringAfter("://").substringAfter('/', "").substringBefore('?')
        return Templates.origin(url) == Templates.origin(found.pageUrl) && path.isNotEmpty() &&
            "{keyword}" !in Templates.subKeyword(url.substringAfter('?', ""), keyword)
    }

    private fun readDetailPage(url: String, rendered: String) {
        val found = htmlSearch ?: return
        if (htmlDetail != null || !isDetailCandidate(found, url)) return
        val key = Templates.samePageKey(url)
        if (key !in rawPages) return
        val raw = rawPages[key]
        val generated = raw?.let { DetailGen.generate(it) }
        if (raw == null || generated == null) {
            detailProblem = when {
                raw == null -> "取不到这个页面的原始内容"
                DetailGen.generate(rendered) != null -> "剧集列表由网页脚本生成，Animeko 的网页规则读不到"
                else -> "这个页面上没认出剧集列表"
            }
            return
        }
        val report = DetailGen.test(JsonObject(generated.config), raw)
        if (report.ok) {
            htmlDetail = HtmlDetail(generated.config, report.message, generated.note)
            probe.clear()
            detailProblem = ""
        } else detailProblem = "剧集规则测试未通过：${report.message}"
    }

    private fun htmlRule(found: HtmlSearch): JsonObject {
        val args = found.rule.getValue("arguments").jsonObject.toMutableMap()
        val config = args.getValue("searchConfig").jsonObject.toMutableMap()
        config["requestInterval"] = JsonPrimitive(3000)
        htmlDetail?.let { config.putAll(it.config) }
        probe.matchVideo()?.let { config["matchVideo"] = it }
        args["searchConfig"] = JsonObject(config)
        args["name"] = JsonPrimitive(siteName)
        args["iconUrl"] = JsonPrimitive(iconUrl)
        return JsonObject(found.rule.toMutableMap().also { it["arguments"] = JsonObject(args) })
    }

    // ---------- JSON 接口站点 ----------

    private fun findSearch(): SearchHit? {
        var best: SearchHit? = search
        for (api in apis) {
            // 请求里必须带关键词，否则生成不了 {keyword}（也能排除首页的推荐列表）
            if (!Templates.hasKeyword(api.record.url + "\n" + api.record.body, keyword)) continue
            val selected = try {
                JsonApi.inferSearch(api.data, keyword)
            } catch (_: IllegalArgumentException) { continue }
            val items = JsonApi.select(api.data, selected["selectItems"] as String)
            val ids = items.flatMap { JsonApi.select(it, selected["selectId"] as String) }
                .mapNotNull { (it as? JsonPrimitive)?.content }
            if (best == null || items.size > best.count) best = SearchHit(api, ids, items.size)
        }
        return best
    }

    private class DetailHit(val api: Api, val itemId: String, val episodeIds: List<String>)

    private fun findDetail(found: SearchHit): DetailHit? {
        detailProblem = ""
        for (api in apis) {
            if (api === found.api) continue
            val request = api.record.body
            if (Templates.hasKeyword(api.record.url + "\n" + request, keyword)) continue
            val itemId = found.ids.firstOrNull {
                Templates.urlHasId(api.record.url, it) || Templates.hasToken(request, it)
            } ?: continue
            val inferred = try {
                JsonApi.inferSubject(api.data)
            } catch (_: IllegalArgumentException) {
                // 详情接口通常最先返回；后面的评论等接口不覆盖它
                if (detailProblem.isEmpty()) detailProblem = "抓到了带结果 ID 的接口 ${api.record.url.substringBefore('?')}，但没认出支持的剧集格式"
                continue
            }
            val selectId = inferred.episodes["selectId"] as String
            val episodeIds = if (selectId.isEmpty()) emptyList() else
                JsonApi.select(api.data, inferred.episodes["selectEpisodes"] as String)
                    .flatMap { JsonApi.select(it, selectId) }.mapNotNull { (it as? JsonPrimitive)?.content }
            return DetailHit(api, itemId, episodeIds)
        }
        return null
    }

    private fun findPlay(found: SearchHit, detail: DetailHit): Pair<Api, String>? {
        for (api in apis) {
            if (api === found.api || api === detail.api) continue
            val episodeId = detail.episodeIds.firstOrNull {
                Templates.urlHasId(api.record.url, it) || Templates.hasToken(api.record.body, it)
            }
            if (detail.episodeIds.isNotEmpty() && episodeId == null) continue
            // 没有剧集 ID 可核对时，只接受详情之后发出的请求
            if (episodeId == null && apis.indexOf(api) < apis.indexOf(detail.api)) continue
            try { JsonApi.inferPlay(api.data) } catch (_: IllegalArgumentException) { continue }
            return api to (episodeId ?: "")
        }
        return null
    }

    // 已通过测试的结果单独保存：之后记录被清理也不会倒退
    private var detailHit: DetailHit? = null
    private var playHit: Pair<Api, String>? = null

    private fun buildJson(found: SearchHit): Progress {
        val detail = detailHit ?: findDetail(found).also { detailHit = it }
        val play = detail?.let { d -> playHit ?: findPlay(found, d).also { playHit = it } }

        val paged = Templates.paginate(found.api.record.url, found.api.record.body)
        val searchRequest = JsonApi.Request(
            Templates.subKeyword(paged.url, keyword), found.api.record.method,
            body = Templates.subKeyword(paged.body, keyword),
        )
        val subjectRequest = detail?.let {
            JsonApi.Request(
                Templates.subIdInUrl(it.api.record.url, it.itemId, "{id}"), it.api.record.method,
                body = Templates.subId(it.api.record.body, it.itemId, "{id}"),
            )
        }
        val playRequest = play?.let { (api, episodeId) ->
            JsonApi.Request(
                Templates.subIdInUrl(api.record.url, episodeId, "{id}"), api.record.method,
                body = Templates.subId(api.record.body, episodeId, "{id}"),
            )
        }

        var subjectTemplate = ""
        var episodeTemplate = ""
        if (detail != null) {
            val episodeId = play?.second.orEmpty()
            val withItem = pageUrls.filter {
                Templates.urlHasId(it, detail.itemId) && !Templates.hasKeyword(it, keyword)
            }
            val playPage = if (episodeId.isEmpty()) null else
                withItem.lastOrNull { Templates.urlHasId(it, episodeId) }
            withItem.firstOrNull { it != playPage }?.let {
                subjectTemplate = Templates.subIdInUrl(it, detail.itemId, "{id}")
            }
            playPage?.let {
                episodeTemplate = Templates.subIdInUrl(
                    Templates.subIdInUrl(it, detail.itemId, "{subjectId}"), episodeId, "{id}",
                )
            }
        }

        val rule = JsonApi.generate(
            siteName, searchRequest, found.api.data, keyword, subjectRequest, detail?.api?.data,
            playRequest, play?.first?.data,
            headers = Templates.headersText(listOfNotNull(found.api.record, detail?.api?.record, play?.first?.record)),
            baseUrl = Templates.origin(found.api.record.url), pageSize = paged.size,
            subjectUrlTemplate = subjectTemplate, episodeUrlTemplate = episodeTemplate,
        ).let { withIcon(it) }

        // 逐阶段测试，失败的阶段单独标出来
        val searchTest = JsonApi.test(rule, keyword, found.api.data)
        val detailTest = detail?.let { JsonApi.test(rule, keyword, found.api.data, it.api.data) }
        val playTest = play?.let { JsonApi.test(rule, keyword, found.api.data, detail?.api?.data, it.first.data) }
        fun stage(report: TestReport?, text: String) = when {
            report == null -> Stage(StageState.WAITING)
            report.ok -> Stage(StageState.DONE, text)
            else -> Stage(StageState.PROBLEM, report.message)
        }
        val searchStage = stage(searchTest, "接口，${found.count} 个结果")
        val detailStage = if (detail == null && detailProblem.isNotEmpty()) Stage(StageState.PROBLEM, detailProblem)
        else stage(detailTest, "剧集接口")
        val playStage = stage(playTest, "播放接口")
        return Progress(
            Mode.JSON_API, searchStage, detailStage, playStage, rule.takeIf { searchTest.ok },
            when {
                !searchTest.ok -> searchHint()
                detail == null && detailProblem.isNotEmpty() ->
                    "如果这就是详情页，说明暂时不支持这个站点的接口，重复点击没有用；请把诊断信息发给开发者"
                detailStage.state != StageState.DONE -> "请在网页里点进任意一个搜索结果"
                playStage.state != StageState.DONE -> "请点任意一集开始播放（如有“播放”按钮也点一下）"
                else -> "规则已完整，可以复制或分享"
            },
        )
    }

    private fun withIcon(rule: JsonObject): JsonObject {
        val args = rule.getValue("arguments").jsonObject.toMutableMap()
        args["iconUrl"] = JsonPrimitive(iconUrl)
        return JsonObject(rule.toMutableMap().also { it["arguments"] = JsonObject(args) })
    }

    // ---------- 汇总 ----------

    private fun searchHint() = "请在网页里搜索「$keyword」（遇到验证码请直接完成）"

    private fun rebuild() {
        val previous = search
        search = findSearch()
        // 换了更好的搜索接口时，后面的阶段需要重新匹配
        if (search !== previous) { detailHit = null; playHit = null }

        search?.let { progress = buildJson(it); return }
        val found = htmlSearch
        progress = if (found == null) {
            val stage = if (searchProblem.isEmpty()) Stage(StageState.WAITING) else Stage(StageState.PROBLEM, searchProblem)
            Progress(Mode.NONE, stage, Stage(StageState.WAITING), Stage(StageState.WAITING), null, searchHint())
        } else {
            val detail = htmlDetail
            val detailStage = when {
                detail != null -> Stage(StageState.DONE, detail.note ?: detail.message)
                detailProblem.isNotEmpty() -> Stage(StageState.PROBLEM, detailProblem)
                else -> Stage(StageState.WAITING)
            }
            val playStage = when {
                probe.found -> Stage(
                    StageState.DONE,
                    if (probe.matchVideo() != null) "抓到视频地址，已写入匹配规则" else "抓到默认规则能匹配的视频地址",
                )
                else -> Stage(StageState.WAITING, if (probe.nested) "已打开嵌套播放页，还没看到匹配的视频地址" else "")
            }
            Progress(
                Mode.HTML, Stage(StageState.DONE, "网页，${found.report.names.size} 个结果"), detailStage,
                playStage, htmlRule(found),
                when {
                    detail == null -> "请在网页里点进任意一个搜索结果"
                    !probe.found -> "请点一集并让视频开始播放，用来检查 Animeko 能否找到视频（规则已可复制，但播放未验证）"
                    else -> "已看到可匹配的视频地址；请重新复制规则导入 Animeko，确认能否播放"
                },
            )
        }
    }

    private fun parse(text: String): JsonElement? {
        val trimmed = text.trimStart()
        if (trimmed.firstOrNull() != '{' && trimmed.firstOrNull() != '[') return null
        return try { Json.parseToJsonElement(trimmed) } catch (_: Exception) { null }
    }

    companion object {
        /** 两个网址是否指向同一个页面（忽略 # 部分和末尾斜杠）。 */
        fun samePage(a: String, b: String) = Templates.samePageKey(a) == Templates.samePageKey(b)

        private const val MAX_APIS = 60
        private const val MAX_PAGES = 40
    }
}
