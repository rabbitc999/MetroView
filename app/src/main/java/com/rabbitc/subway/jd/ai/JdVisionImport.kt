package com.rabbitc.subway.jd.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.rabbitc.subway.jd.JdPipeline
import com.rabbitc.subway.jd.JdStores
import com.rabbitc.subway.jd.parse.JdRules
import com.rabbitc.subway.jd.prompt.Prompts
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * 图片导入 JD：用视觉模型把招聘截图转成纯文本，再交给现有 JdParser 建档案。
 *
 * OCR 模块已删除，这里不再走本地识别；所有识别都在用户配置的 OpenAI 兼容端点上完成。
 * 图片先压到最长边 1600、JPEG 85，再按 vision 要求编码成 base64 data-url，避免请求过大。
 *
 * 抽取用的提示词在 `resources/prompts/task_jd_vision.tmpl`，字段改动去那边改。
 */
object JdVisionImport {

    private const val MAX_EDGE = 1600

    /** 阻塞调用，调用方放后台线程；返回结构化字段 + 合并后的原文。 */
    fun recognize(context: Context, uri: Uri, rules: JdRules = JdRules.DEFAULT): JdVisionImportParser.Result {
        val dataUrl = imageDataUrl(context, uri)
            ?: throw IllegalStateException("图片读取失败")
        val cfg = JdStores.profile(context).loadAiConfig()
        val endpoint = cfg.copy(apiKey = JdPipeline.resolveKey(context, cfg.apiKey))
        if (endpoint.apiKey.isBlank()) throw IllegalStateException("先在设置里填 AI API Key")
        val answer = AiClient().complete(
            endpoint,
            listOf(AiClient.Message("user", Prompts.jdVision(), listOf(dataUrl))),
        )
        if (answer.isBlank()) throw IllegalStateException("没有识别到内容")
        return JdVisionImportParser.parse(answer, rules)
    }

    /**
     * 图片数据链接。
     *
     * @param context 上下文
     * @param uri 地址
     */
    private fun imageDataUrl(context: Context, uri: Uri): String? {
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it)
        } ?: return null
        val scaled = scale(bitmap, MAX_EDGE)
        val bytes = ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
            out.toByteArray()
        }
        if (scaled !== bitmap) scaled.recycle()
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }

    /**
     * scale。
     *
     * @param src src 参数
     * @param maxEdge max边 参数
     */
    private fun scale(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxEdge) return src
        val ratio = maxEdge.toFloat() / longest
        return Bitmap.createScaledBitmap(
            src,
            (src.width * ratio).toInt().coerceAtLeast(1),
            (src.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

}
