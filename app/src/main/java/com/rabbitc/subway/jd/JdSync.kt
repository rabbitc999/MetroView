package com.rabbitc.subway.jd

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 求职助手数据的同步出入口：投递记录、个人信息/评分口径/AI 端点/解析规则/招呼语模板、简历主稿。
 *
 * <p>合并口径按「不破坏本机已有内容」来定，三种数据三种规则：</p>
 * <ul>
 *   <li>投递记录：按 id 合并，[JdRecord.updatedAt] 新的胜出（两台都改过同一条时以时间晚的为准）</li>
 *   <li>配置文件：逐字段补缺 —— 本机缺的用对方的，本机已有的一律保留</li>
 *   <li>简历主稿：本机没有才接收对方的；本机已经改过就保留本机（日志里说明，不弹窗）</li>
 * </ul>
 *
 * <p>API Key 不参与同步：`ai.json` 导出时会把 `apiKey` 摘掉，
 * 对方合并后仍然要自己填一遍，免得一个明文密钥在局域网里来回复制。</p>
 */
object JdSync {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** 配置文件名 → 同步载荷里的键 + 中文名。顺序即合并顺序。 */
    private val CONFIG_FILES = linkedMapOf(
        "profile" to ("profile.json" to "个人信息"),
        "ai" to ("ai.json" to "AI 端点"),
        "scoring" to ("scoring.json" to "评分口径"),
        "rules" to ("jd_rules.json" to "解析规则"),
        "templates" to ("templates.json" to "招呼语模板"),
    )

    private const val RESUME_FILE = "resume_main.md"

    /** 一次合并的结果，Java 侧直接用 [ok] / [message]。 */
    class Outcome(@JvmField val ok: Boolean, @JvmField val message: String)

    /**
     * ok。
     *
     * @param message 消息
     */
    private fun ok(message: String) = Outcome(true, message)

    /**
     * fail。
     *
     * @param message 消息
     */
    private fun fail(message: String) = Outcome(false, message)

    /**
     * 返回方向标识。
     *
     * @param context 上下文
     */
    private fun dir(context: Context): File = JdStores.dir(context).apply { mkdirs() }

    /**
     * 读取文本。
     *
     * @param file 文件
     */
    private fun readText(file: File): String? =
        runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * 解析object。
     *
     * @param raw raw 参数
     */
    private fun parseObject(raw: String): JsonObject? =
        runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()

    // ==================== 投递记录 ====================

    /** 全量投递记录，格式与打卡/行程导出一致：`{"count":n,"records":[...]}`。 */
    @JvmStatic
    fun exportRecords(context: Context): String {
        val list = JdStores.records(context).all()
        val body = json.encodeToString(ListSerializer(JdRecord.serializer()), list)
        return """{"count":${list.size},"records":$body}"""
    }

    /**
     * 合并记录。
     *
     * @param context 上下文
     * @param raw raw 参数
     */
    @JvmStatic
    fun mergeRecords(context: Context, raw: String): Outcome {
        if (raw.isBlank()) return ok("投递记录为空，跳过")
        val root = parseObject(raw) ?: return fail("投递记录 JSON 解析失败")
        val array = root["records"] as? JsonArray ?: return fail("投递记录缺少 records 字段")

        val incoming = array.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(JdRecord.serializer(), element) }.getOrNull()
        }
        if (incoming.isEmpty()) return ok("投递记录里没有可用的条目")

        val changed = JdStores.records(context).mergeIncoming(incoming)
        return ok(
            if (changed == 0) "投递记录已是最新（对方 ${incoming.size} 条）"
            else "投递记录合并完成，新增/更新 $changed 条"
        )
    }

    // ==================== 个人配置 ====================

    /**
     * 把五份配置文件原样打包（文本形式，不做 schema 转换），
     * 对方的 app 版本比本机新时，多出来的字段在导入侧会被忽略而不是整份作废。
     */
    @JvmStatic
    fun exportConfig(context: Context): String {
        val d = dir(context)
        return buildJsonObject {
            for ((key, spec) in CONFIG_FILES) {
                val text = readText(d.resolve(spec.first)).orEmpty()
                put(key, if (key == "ai") stripApiKey(text) else text)
            }
        }.toString()
    }

    /**
     * 合并配置。
     *
     * @param context 上下文
     * @param raw raw 参数
     */
    @JvmStatic
    fun mergeConfig(context: Context, raw: String): Outcome {
        if (raw.isBlank()) return ok("求职配置为空，跳过")
        val root = parseObject(raw) ?: return fail("求职配置 JSON 解析失败")

        val d = dir(context)
        val adopted = mutableListOf<String>()
        for ((key, spec) in CONFIG_FILES) {
            val remoteText = (root[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: continue
            val file = d.resolve(spec.first)
            val localText = readText(file)

            if (localText == null) {
                file.writeText(remoteText)
                adopted += spec.second
                continue
            }
            val localObj = parseObject(localText)
            val remoteObj = parseObject(remoteText)
            if (localObj == null) {
                // 本机这份坏了（手工改崩之类），用对方的顶掉
                file.writeText(remoteText)
                adopted += spec.second
                continue
            }
            if (remoteObj == null) continue

            val (merged, filled) = fillMissing(localObj, remoteObj)
            if (filled > 0) {
                file.writeText(merged.toString())
                adopted += spec.second
            }
        }
        return ok(
            if (adopted.isEmpty()) "求职配置无需更新（本机都有了）"
            else "求职配置已补全：" + adopted.joinToString("、")
        )
    }

    /** `ai.json` 里的密钥不参与同步。 */
    private fun stripApiKey(text: String): String {
        if (text.isBlank()) return ""
        val obj = parseObject(text) ?: return ""
        return JsonObject(obj.toMutableMap().apply { remove("apiKey") }).toString()
    }

    /**
     * 逐字段补缺：本机没有的键用对方的递归填入，本机已有的（含数组、空串以外的标量）一律保留。
     *
     * @return 合并后的对象 + 实际补进去的字段数
     */
    private fun fillMissing(local: JsonObject, remote: JsonObject): Pair<JsonObject, Int> {
        var filled = 0
        val out = local.toMutableMap()
        for ((key, remoteValue) in remote) {
            val localValue = out[key]
            if (localValue == null) {
                out[key] = remoteValue
                filled++
                continue
            }
            if (localValue is JsonObject && remoteValue is JsonObject) {
                val (merged, sub) = fillMissing(localValue, remoteValue)
                if (sub > 0) {
                    out[key] = merged
                    filled += sub
                }
            }
        }
        return JsonObject(out) to filled
    }

    // ==================== 简历主稿 ====================

    /** `custom=false` 表示本机压根没改过、用的还是内置稿，对方可以直接覆盖。 */
    @JvmStatic
    fun exportResume(context: Context): String {
        val text = readText(dir(context).resolve(RESUME_FILE))
        return buildJsonObject {
            put("custom", text != null)
            put("md", text.orEmpty())
        }.toString()
    }

    /**
     * 合并resume。
     *
     * @param context 上下文
     * @param raw raw 参数
     */
    @JvmStatic
    fun mergeResume(context: Context, raw: String): Outcome {
        if (raw.isBlank()) return ok("简历主稿为空，跳过")
        val root = parseObject(raw) ?: return fail("简历主稿 JSON 解析失败")
        val md = (root["md"] as? JsonPrimitive)?.content.orEmpty()
        if (md.isBlank()) return ok("对方的简历主稿是空的，未改动本机")

        val file = dir(context).resolve(RESUME_FILE)
        val local = readText(file)
        if (local == null) {
            file.writeText(md)
            return ok("简历主稿已接收（${md.length} 字）")
        }
        if (local == md) return ok("简历主稿两边一致")
        return ok("简历主稿：本机已改过，保留本机（对方 ${md.length} 字）")
    }
}
