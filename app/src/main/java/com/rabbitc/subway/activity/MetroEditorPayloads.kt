package com.rabbitc.subway.activity

/** 地图编辑与实测页面间通过 Intent 传递的轻量数据结构。 */

data class LapRow(
    val index: Int,
    var seconds: Double,
    val cumulativeMillis: Long,
    val title: String,
)

/**
 * 圈/段结果。
 */
data class LapResult(
    val index: Int,
    val seconds: Double,
)

/**
 * review行。
 */
data class ReviewRow(
    val index: Int,
    val title: String,
    val detail: String,
    val samples: List<Double>,
    var value: Double,
    var selected: Boolean = true,
)

/**
 * review结果。
 */
data class ReviewResult(
    val index: Int,
    val value: Double,
)
