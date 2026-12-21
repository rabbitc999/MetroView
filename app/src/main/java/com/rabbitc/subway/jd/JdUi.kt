package com.rabbitc.subway.jd

import android.app.Activity
import android.widget.Toast

/** 求职助手页面的通用线程/提示小工具（与工程既有的 Thread + runOnUiThread 写法保持一致）。 */
object JdUi {

    /**
     * bg。
     *
     * @param name 名称
     * @param block block 参数
     */
    fun bg(name: String = "jd-io", block: () -> Unit) {
        Thread(block, name).start()
    }

    /**
     * ui。
     *
     * @param activity 宿主 Activity
     * @param block block 参数
     */
    fun ui(activity: Activity, block: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread(block)
    }

    /**
     * 显示轻量提示。
     *
     * @param activity 宿主 Activity
     * @param msg msg 参数
     */
    fun toast(activity: Activity, msg: String) {
        ui(activity) { Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show() }
    }

    /** BOSS 的公司阶段标签自带括号（如 "( B轮 )"），统一成 "(B轮)"。 */
    fun stageLabel(raw: String?): String {
        val core = raw.orEmpty().trim().trim('(', ')', ' ', ' ')
        return if (core.isEmpty()) "" else "($core)"
    }

    /** 分数展示：整数不带小数点。 */
    fun fmt(v: Double): String =
        if (v == v.toLong().toDouble()) v.toLong().toString() else String.format("%.1f", v)
}
