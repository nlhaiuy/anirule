package rulegen

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 解析 GitHub "latest release" 接口的响应。标签格式为 v<versionCode>，由 CI 发布。 */
object UpdateCheck {
    data class Release(val versionCode: Long, val apkUrl: String, val size: Long)

    fun parse(json: String): Release? = try {
        val root = Json.parseToJsonElement(json).jsonObject
        val code = root.getValue("tag_name").jsonPrimitive.content.removePrefix("v").toLong()
        root.getValue("assets").jsonArray.map { it.jsonObject }
            .firstOrNull { it.getValue("name").jsonPrimitive.content.endsWith(".apk") }
            ?.let {
                Release(
                    code, it.getValue("browser_download_url").jsonPrimitive.content,
                    it.getValue("size").jsonPrimitive.content.toLong(),
                )
            }?.takeIf { it.apkUrl.startsWith("https://") }
    } catch (_: Exception) { null }
}
