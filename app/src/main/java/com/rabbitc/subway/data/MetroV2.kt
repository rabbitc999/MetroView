package com.rabbitc.subway.data

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/**
 * v2 地图的入口校验与辅助查询。
 *
 * 内置 JSON 全部是 v2：stations 为数组、link/formation 为数组、换乘规则在根级
 * transfers。v1（stations 以站名为键 + 根级 facilities + 站内内联 transfers）
 * 的解析/转换代码已删除，旧结构会在这里被直接拒绝。
 */
object MetroV2 {
    /**
     * 把原始数据解析为内部模型。
     *
     * @param json  JSON 文本
     */
    fun parse(json: String): JsonObject {
        val root = JsonParser.parseString(json)
        if (!root.isJsonObject || root.asJsonObject.get("stations")?.isJsonArray != true) {
            throw JsonParseException("v2 地图必须包含 stations 数组")
        }
        return root.asJsonObject
    }

    /** 线路ID -> 在该线路上未开通（pending/closed）的站点名集合。 */
    fun closedStations(root: JsonObject): Map<String, Set<String>> {
        val result = mutableMapOf<String, MutableSet<String>>()
        for (item in root.getAsJsonArray("stations")?.asList().orEmpty()) {
            val station = item.takeIf { it.isJsonObject }?.asJsonObject ?: continue
            val name = station.string("name") ?: continue
            for (entry in station.getAsJsonArray("lines")?.asList().orEmpty()) {
                val obj = entry.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val lineId = obj.string("id") ?: continue
                val status = obj.string("status")?.lowercase() ?: continue
                if (status == "pending" || status == "closed") {
                    result.getOrPut(lineId) { mutableSetOf() }.add(name)
                }
            }
        }
        return result
    }

    /**
     * string。
     *
     * @param field field 参数
     */
    internal fun JsonObject.string(field: String): String? =
        get(field)?.takeUnless { it.isJsonNull }?.asString
}
