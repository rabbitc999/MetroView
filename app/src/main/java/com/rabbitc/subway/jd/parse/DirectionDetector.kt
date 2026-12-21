package com.rabbitc.subway.jd.parse

/** 岗位方向检测，口径对齐 boss-agent-cli `detect_direction`（命中 >=2 才生效）。 */
object DirectionDetector {
    private val EMBEDDED_HINTS = listOf(
        "STM32", "FreeRTOS", "RTOS", "单片机", "MCU", "LVGL", "驱动", "固件",
        "I2C", "SPI", "UART", "CAN", "裸机", "外设",
    )
    private val COMPILER_HINTS = listOf(
        "编译器", "解析器", "词法", "语法分析", "LLVM", "IR", "代码生成",
        "AST", "LALR", "LL(", "DSL", "链接器", "汇编",
    )
    private val AI_HINTS = listOf("Agent", "LLM", "大模型", "MCP", "RAG", "prompt", "Prompt", "推理")
    private val BACKEND_HINTS = listOf(
        "Java", "Spring", "SpringBoot", "MyBatis", "Redis", "Kafka", "MySQL",
        "MVC", "微服务", "Dubbo", "JVM", "Mybatis",
    )

    val DIRECTIONS = listOf("embedded", "compiler", "ai", "backend", "general")

    /**
     * 检测目标条件是否成立。
     *
     * @param corpus corpus 参数
     */
    fun detect(corpus: String): String {
        val low = corpus.lowercase()
        /**
         * 计算岗位匹配评分。
         *
         * @param hints hints 参数
         */
        fun score(hints: List<String>) = hints.count { it.lowercase() in low }
        val scores = mapOf(
            "embedded" to score(EMBEDDED_HINTS),
            "compiler" to score(COMPILER_HINTS),
            "ai" to score(AI_HINTS),
            "backend" to score(BACKEND_HINTS),
        )
        val best = scores.maxByOrNull { it.value }!!
        return if (best.value >= 2) best.key else "general"
    }

    /** 各方向给分（调试/展示用）。 */
    fun detail(corpus: String): Map<String, Int> {
        val low = corpus.lowercase()
        return mapOf(
            "embedded" to EMBEDDED_HINTS.count { it.lowercase() in low },
            "compiler" to COMPILER_HINTS.count { it.lowercase() in low },
            "ai" to AI_HINTS.count { it.lowercase() in low },
            "backend" to BACKEND_HINTS.count { it.lowercase() in low },
        )
    }
}
