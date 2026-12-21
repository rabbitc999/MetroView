package com.rabbitc.subway.jd.parse

/**
 * 城市 / 区 / 商圈兜底。
 *
 * 图片里常见三种写法：
 * - 「深圳·南山区·西乡」这种顶部城市行；
 * - 「深圳宝安区雪花科创城 1 栋」这种详细地址；
 * - 模型只给了 address，city/district/area 为 null。
 *
 * 这里把三路信息补齐：已有字段不动，缺的从地址/原文里拆。
 */
object JdPlace {

    /**
     * parts。
     */
    data class Parts(val city: String?, val district: String?, val area: String?)

    /** 支持地铁数据的城市 + 常见周边城市；长的先匹配，避免「上海」吃掉「上海周边」之类。 */
    private val CITIES = listOf(
        "北京", "上海", "广州", "深圳", "天津", "重庆", "南京", "苏州", "杭州", "武汉",
        "西安", "郑州", "合肥", "徐州", "成都", "东莞", "佛山", "长沙", "宁波", "青岛",
        "厦门", "福州", "昆明", "南昌", "无锡", "常州", "温州", "珠海", "中山", "惠州",
    ).sortedByDescending { it.length }

    private val CITY_SUFFIX = Regex("([\\u4e00-\\u9fa5]{2,4})市")
    private val DISTRICT = Regex("([\\u4e00-\\u9fa5]{2,8}?(?:区|县))")
    private val AREA_PREFIX = listOf(
        "路", "街", "大道", "号", "大厦", "广场", "园区", "科创城", "科技园",
        "工业园", "产业园", "中心", "楼", "栋", "座",
    )
    private val AREA_AFTER_DISTRICT = Regex(
        "([\\u4e00-\\u9fa5A-Za-z0-9]{2,12}?(?:路|街|大道|号|大厦|广场|园区|科创城|科技园|工业园|产业园|中心|楼|栋|座))",
    )

    /** 只补缺失项，已有字段优先。 */
    fun complete(
        city: String?,
        district: String?,
        area: String?,
        address: String?,
        rawText: String? = null,
    ): Parts {
        val fromAddress = fromAddress(address)
        val fromText = fromText(rawText.orEmpty())
        return Parts(
            city = city?.takeIf { it.isNotBlank() } ?: fromAddress.city ?: fromText.city,
            district = district?.takeIf { it.isNotBlank() } ?: fromAddress.district ?: fromText.district,
            area = area?.takeIf { it.isNotBlank() } ?: fromAddress.area ?: fromText.area,
        )
    }

    /**
     * 从address。
     *
     * @param address address 参数
     */
    fun fromAddress(address: String?): Parts {
        val a = address?.trim().orEmpty()
        if (a.isBlank()) return Parts(null, null, null)
        val city = cityOf(a)
        // 从城市名之后找区，避免把「深圳市南山区」整段当成区名
        val afterCity = city?.let { name ->
            a.substringAfter(name).removePrefix("市")
        } ?: a
        val district = DISTRICT.find(afterCity)?.groupValues?.get(1)
        val area = district?.let { d ->
            val tail = a.substringAfter(d, "")
                .trim('·', '•', '-', ' ', ',', '，')
            areaOf(tail)
        }
        return Parts(city, district, area)
    }

    /** 扫顶部城市行：兼容 · / • / - / 空白 / 竖线分隔。 */
    fun fromText(text: String): Parts {
        val lines = text.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        for (line in lines) {
            val city = CITIES.firstOrNull { line.contains(it) } ?: continue
            val rest = line.substringAfter(city)
                .trim('市', '·', '•', '-', '|', ' ', ',', '，')
            val district = DISTRICT.find(rest)?.groupValues?.get(1) ?: continue
            val tail = rest.substringAfter(district, "")
                .trim('·', '•', '-', '|', ' ', ',', '，')
            val area = tail
                .takeIf { it.isNotBlank() }
                ?.substringBefore(' ')
                ?.takeIf { it.length in 2..12 }
            return Parts(city, district, area)
        }
        return Parts(null, null, null)
    }

    /** 地址紧跟在区后面时，商圈可能直接就是「科技园 / 科创城」这类词本身。 */
    private fun areaOf(tail: String): String? {
        val head = tail.substringBefore(' ').substringBefore('·').substringBefore('•')
        AREA_PREFIX.firstOrNull { head.startsWith(it) }?.let { return it }
        return AREA_AFTER_DISTRICT.find(head)?.value?.trim()
    }

    /**
     * 城市的。
     *
     * @param address address 参数
     */
    private fun cityOf(address: String): String? {
        CITIES.firstOrNull { address.contains(it) }?.let { return it }
        return CITY_SUFFIX.find(address)?.groupValues?.get(1)
    }
}
