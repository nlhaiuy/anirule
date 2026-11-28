package rulegen

/** 注入脚本 capture.js 抓到的一条网络记录。page 是发出请求时所在页面的网址。 */
data class CaptureRecord(
    val type: String,
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: String = "",
    val status: Int? = null,
    val response: String = "",
    val page: String = "",
)
