package rulegen

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnalyzerTest {
    private val kw = "葬送的芙莉莲"
    private val headers = mapOf("apikey" to "k123", "Authorization" to "Bearer k123", "Content-Type" to "application/json")
    private val results = """[{"id":101,"title":"$kw"},{"id":102,"title":"$kw 第二季"},{"id":103,"title":"别的番"}]"""
    private val detail = """{"id":102,"sources":[{"name":"线路A"},{"name":"线路B"}],
        "episodes":[{"id":9001,"title":"冒险的结束","episode_number":1,"kind":"main"},
                    {"id":9002,"title":"下一站","episode_number":2,"kind":"main"}]}"""
    private val playJson = """{"candidates":[{"source_name":"线路A","url":"https://cdn.example.com/a.m3u8"}]}"""

    private fun rec(url: String, body: String, response: String) =
        CaptureRecord("fetch", url, "POST", headers, body, 200, response)

    private val searchRec = rec(
        "https://api.site.example/rpc/search", """{"search_term":"$kw","page_number":1,"items_per_page":50}""", results,
    )
    // 用户点的是第二个结果
    private val detailRec = rec("https://api.site.example/rpc/detail", """{"p_id":102}""", detail)
    // 点的是第 2 集
    private val playRec = rec("https://api.site.example/fn/issue", """{"episode_id":9002}""", playJson)

    private fun JsonObject.config() = this["arguments"]!!.jsonObject["searchConfig"]!!.jsonObject
    private fun JsonObject.text(vararg path: String): String {
        var current = config()
        for (key in path.dropLast(1)) current = current[key]!!.jsonObject
        return current[path.last()]!!.jsonPrimitive.content
    }

    @Test fun jsonStagesAdvanceAsUserBrowses() {
        val a = Analyzer(kw)
        a.add(searchRec)
        assertEquals(StageState.DONE, a.snapshot().search.state)
        assertEquals(StageState.WAITING, a.snapshot().detail.state)
        assertNotNull(a.snapshot().rule)

        a.add(detailRec)
        a.page("https://site.example/anime/102", "<html></html>")
        assertEquals(StageState.DONE, a.snapshot().detail.state)
        assertFalse(a.snapshot().complete)

        a.page("https://site.example/anime/102/play/9002", "<html></html>")
        a.add(playRec)
        val p = a.snapshot()
        assertTrue(p.complete, p.toString())
        val rule = p.rule!!
        assertEquals(
            """{"search_term":"{keyword}","page_number":{page},"items_per_page":{pageSize}}""",
            rule.text("search", "request", "body"),
        )
        assertEquals("""{"p_id":{id}}""", rule.text("subject", "request", "body"))
        assertEquals("""{"episode_id":{id}}""", rule.text("play", "request", "body"))
        assertEquals("https://site.example/anime/{id}", rule.text("search", "subjectUrlTemplate"))
        assertEquals(
            "https://site.example/anime/{subjectId}/play/{id}", rule.text("subject", "episodes", "episodeUrlTemplate"),
        )
        assertEquals("apikey: k123\nAuthorization: Bearer k123", rule.text("headers"))
    }

    @Test fun unsupportedEpisodeFormatIsExplained() {
        val a = Analyzer(kw)
        a.add(searchRec)
        // 剧集是 [标题, 令牌] 这样的嵌套数组，而不是对象数组
        a.add(rec("https://api.site.example/v2/detail/102", "", """{"video":{"id":102,"playlists":{"x":[["第01集","t1"]]}}}"""))
        assertEquals(StageState.PROBLEM, a.snapshot().detail.state)
        a.add(rec("https://api.site.example/v2/comment/102/", "", """{"comments":[]}"""))
        assertTrue("/v2/detail/102" in a.snapshot().detail.detail)
        a.add(detailRec) // 之后抓到支持的接口时，提示应当消失
        assertEquals(StageState.DONE, a.snapshot().detail.state)
    }

    @Test fun requestWithoutKeywordIsNotTreatedAsSearch() {
        val a = Analyzer(kw)
        a.add(rec("https://api.site.example/hot", "", results))
        assertNull(a.snapshot().rule)
    }

    @Test fun shortIdDoesNotMatchInsideOtherNumbers() {
        assertFalse(Templates.hasToken("https://a.example/v1.0/list?n=101", "1"))
        assertTrue(Templates.hasToken("""{"id":1}""", "1"))
    }

    @Test fun idReplacementNeverTouchesHostOrPort() {
        assertEquals(
            "https://127.0.0.1:8/anime/{id}", Templates.subIdInUrl("https://127.0.0.1:8/anime/8", "8", "{id}"),
        )
        assertEquals("https://a.example/#/s/{id}", Templates.subIdInUrl("https://a.example/#/s/7", "7", "{id}"))
        assertFalse(Templates.urlHasId("https://a.example:8", "8"))
    }

    @Test fun failedAndNonJsonRecordsAreIgnored() {
        val a = Analyzer(kw)
        a.add(searchRec.copy(status = 500))
        a.add(searchRec.copy(response = "<html>"))
        a.add(searchRec.copy(type = "nav"))
        assertNull(a.snapshot().rule)
    }

    @Test fun manyUnrelatedRecordsDoNotLoseProgress() {
        val a = Analyzer(kw)
        a.add(searchRec); a.add(detailRec); a.add(playRec)
        repeat(200) { a.add(rec("https://api.site.example/ping", "", """{"n":$it}""")) }
        assertTrue(a.snapshot().complete)
    }

    private val base = "https://site.example"
    private val searchUrl = "$base/search.html?wd=" + URLEncoder.encode(kw, "UTF-8")
    private val resultHtml = """<html><body><ul class="results">
        <li class="row"><a class="title" href="/v/1.html">$kw</a></li>
        <li class="row"><a class="title" href="/v/2.html">$kw 第二季</a></li></ul></body></html>"""
    private val detailHtml = """<html><body><ul class="playlist">
        <li><a href="/p/1.html">第1集</a></li><li><a href="/p/2.html">第2集</a></li>
        <li><a href="/p/3.html">第3集</a></li></ul></body></html>"""

    @Test fun htmlSite() {
        val a = Analyzer(kw, "站点", "$base/fav.ico")
        assertTrue(a.needsRaw(searchUrl))
        a.raw(searchUrl, resultHtml)
        assertFalse(a.needsRaw(searchUrl))
        a.page(searchUrl, resultHtml)
        assertEquals(Mode.HTML, a.snapshot().mode)
        assertEquals("$base/search.html?wd={keyword}", a.snapshot().rule!!.text("searchUrl"))

        val page = "$base/v/2.html"
        assertTrue(a.needsRaw(page))
        a.raw(page, detailHtml)
        a.page(page, detailHtml)
        assertEquals(StageState.WAITING, a.snapshot().play.state)
        assertFalse(a.snapshot().complete)
        a.resource("https://jx.example.com:8443/vip/?url=age_secret")
        assertEquals(StageState.WAITING, a.snapshot().play.state)
        a.resource("https://cdn.example.com/a/index.m3u8?sign=secret")
        assertTrue(a.snapshot().complete, a.snapshot().toString())
        assertTrue(a.resourceReport().none { "secret" in it })
        assertEquals(2, a.resourceReport().size)
        assertEquals("no-channel", a.snapshot().rule!!.text("channelFormatId"))
    }

    @Test fun videoWithoutExtensionIsWrittenIntoRule() {
        val a = Analyzer(kw)
        a.raw(searchUrl, resultHtml); a.page(searchUrl, resultHtml)
        a.raw("$base/v/1.html", detailHtml); a.page("$base/v/1.html", detailHtml)
        a.resource("https://jx.example.com:8443/vip/?url=age_x")
        assertFalse("matchVideo" in a.snapshot().rule!!.config())
        val video = "https://v16.muscdn.com/a896/6b0c09ff/video/tos/alisg/tos-alisg-v-0051c001-sg/okfPoV/"
        a.resource(video)
        assertEquals(StageState.DONE, a.snapshot().play.state)
        val match = a.snapshot().rule!!.config()["matchVideo"]!!.jsonObject
        val videoRegex = Regex(match["matchVideoUrl"]!!.jsonPrimitive.content)
        val nestedRegex = Regex(match["matchNestedUrl"]!!.jsonPrimitive.content)
        assertTrue(videoRegex.containsMatchIn(video))
        assertFalse(nestedRegex.containsMatchIn(video))
        assertTrue(videoRegex.containsMatchIn("https://cdn.example.com/a/index.m3u8"))
        assertFalse(videoRegex.containsMatchIn("https://cdn.example.com/player/global.min.js"))
    }

    @Test fun singleResultIsNotConfusedWithKeywordEcho() {
        val html = """<html><body><div class="box">
            <h6 class="head">关键词 <span class="kw">$kw</span> 搜索结果如下，共 1 条记录</h6>
            <div class="card">
              <a class="cover" href="/detail/1"><img src="/1.jpg" alt="$kw"></a>
              <div class="body">
                <h5 class="title"><a href="/detail/1">$kw！</a></h5>
                <a class="btn" href="/detail/1">资源详情</a><a class="btn play" href="/play/1/1/1">在线播放</a>
              </div>
            </div></div></body></html>"""
        val a = Analyzer(kw)
        a.raw(searchUrl, html)
        a.page(searchUrl, html)
        assertEquals(StageState.DONE, a.snapshot().search.state, a.snapshot().search.detail)
        assertEquals("a", a.snapshot().rule!!.text("subjectFormatId"))
        val report = RuleGen.testRule(a.snapshot().rule!!, html, kw)
        assertEquals(listOf("$kw！"), report.names)
        assertEquals(listOf("/detail/1"), report.links)
    }

    @Test fun htmlWaitsForRawPage() {
        val a = Analyzer(kw)
        a.page(searchUrl, resultHtml)
        assertNull(a.snapshot().rule)
        assertEquals(StageState.WAITING, a.snapshot().search.state)
    }

    @Test fun scriptRenderedResultsAreExplained() {
        val a = Analyzer(kw)
        a.raw(searchUrl, "<html><body><div id=app></div></body></html>")
        a.page(searchUrl, resultHtml)
        assertEquals(StageState.PROBLEM, a.snapshot().search.state)
        assertTrue("网页脚本" in a.snapshot().search.detail)
    }

    /** 假页面：自动操作调用 capture.js 时，往 Analyzer 里喂对应的请求。 */
    private inner class FakePilot(val stuckAtDetail: Boolean = false) : Pilot {
        val analyzer = Analyzer(kw)
        val calls = ArrayList<String>()
        var stop = false
        override fun call(fn: String, vararg args: String): String {
            calls += fn
            return when (fn) {
                "fillSearch" -> { analyzer.add(searchRec); "ok:enter" }
                "clickResult" -> { if (!stuckAtDetail) analyzer.add(detailRec); "ok:a" }
                "clickEpisode" -> { analyzer.add(playRec); "ok" }
                else -> "none"
            }
        }
        override fun openHome() {}
        override fun await(timeoutMs: Long, until: (Progress) -> Boolean) = analyzer.snapshot()
        override fun cancelled() = stop
        override fun status(text: String) {}
    }

    @Test fun autopilotCompletesJsonSite() {
        val pilot = FakePilot()
        Autopilot.run(pilot, kw)
        assertTrue(pilot.analyzer.snapshot().complete)
    }

    @Test fun autopilotResumesAfterManualStep() {
        val pilot = FakePilot(stuckAtDetail = true)
        assertTrue("点进" in Autopilot.run(pilot, kw))
        pilot.analyzer.add(detailRec) // 用户手动点进结果
        pilot.calls.clear()
        Autopilot.run(pilot, kw)
        assertTrue(pilot.analyzer.snapshot().complete)
        assertFalse("fillSearch" in pilot.calls)
    }

    @Test fun autopilotStopsWhenCancelled() {
        val pilot = FakePilot().apply { stop = true }
        Autopilot.run(pilot, kw)
        assertTrue(pilot.calls.isEmpty())
    }
}
