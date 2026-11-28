package app.rulegen

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import rulegen.JsonApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 生成过的规则。每次识别对应一个文件，规则变完整时覆盖更新。 */
class RuleStore(context: Context) {
    class Item(val title: String, val file: File)

    private val dir = File(context.filesDir, "rules").apply { mkdirs() }
    private val pretty = Json { prettyPrint = true }

    /** 返回可以直接导入 Animeko 的文本。 */
    fun export(rule: JsonObject): String =
        pretty.encodeToString(JsonObject.serializer(), JsonApi.wrapExport(rule))

    fun save(sessionId: Long, rule: JsonObject, complete: Boolean) {
        val suffix = if (complete) "full" else "part"
        listOf("full", "part").forEach { File(dir, "$sessionId-$it.json").delete() }
        File(dir, "$sessionId-$suffix.json").writeText(export(rule))
    }

    fun list(): List<Item> = dir.listFiles().orEmpty().sortedByDescending { it.name }.map { file ->
        val name = runCatching {
            Json.parseToJsonElement(file.readText()).jsonObject.getValue("mediaSources").jsonArray[0]
                .jsonObject.getValue("arguments").jsonObject.getValue("name").jsonPrimitive.content
        }.getOrDefault("未命名")
        val time = file.name.substringBefore('-').toLongOrNull()
            ?.let { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(it)) }.orEmpty()
        val partial = if (file.name.endsWith("-part.json")) "（未完成）" else ""
        Item("$name  $time$partial", file)
    }
}
