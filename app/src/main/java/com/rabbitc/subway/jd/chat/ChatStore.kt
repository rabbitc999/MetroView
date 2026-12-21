package com.rabbitc.subway.jd.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 会话图片存储（dsh 的 spill 思路：大内容外置，事件只记地址）。
 *
 * 图片压到最长边 1024、JPEG 0.8，存 `filesDir/jd/chats/images/<jdId>_<seq>_<n>.jpg`。
 * 发送时读回并编码为 OpenAI vision 需要的 base64 data-url。
 */
class ChatImageStore(private val dir: File) {
    private val imagesDir = File(dir, "images").apply { mkdirs() }

    /**
     * 把数据持久化到本地存储。
     *
     * @param jdId 所属岗位 ID，用作文件名前缀
     * @param seq 会话事件序号，保证同名图片不互相覆盖
     * @param index 同条消息内的图片序号
     * @param bitmap 待保存的位图
     * @return 保存到 images 目录下的文件名
     */
    fun save(jdId: String, seq: Long, index: Int, bitmap: Bitmap): String {
        // jdId 来自 AI 输出，先清洗为安全文件名，避免落到目录外
        val scaled = scale(bitmap, 1024)
        val name = "${jdId.safeName()}_${seq}_${index}.jpg"
        val out = File(imagesDir, name)
        ByteArrayOutputStream().use { bos ->
            // 最长边 1024 + JPEG 80：在视觉可读与 token/存储成本间取平衡
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos)
            out.writeBytes(bos.toByteArray())
        }
        // 缩放产生的新 Bitmap 及时回收，原图由调用方管理
        if (scaled !== bitmap) scaled.recycle()
        return name
    }

    /** 聊天里渲染缩略图 / 全屏预览用；文件被清理时返回 null。 */
    fun file(name: String): File? = File(imagesDir, name).takeIf { it.isFile }

    /**
     * 读取本地图片并编码为 vision 接口要求的 base64 data-url。
     *
     * @param name [save] 返回的文件名
     * @return `data:image/jpeg;base64,...`；文件被清理时返回 null
     */
    fun dataUrl(name: String): String? {
        val f = File(imagesDir, name)
        // 图片可能被用户清理，缺失时跳过而不是中断整次请求
        if (!f.exists()) return null
        val b64 = Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }

    /**
     * 删除指定记录。
     */
    fun delete(vararg names: String) {
        names.forEach { File(imagesDir, it).delete() }
    }

    /**
     * 删除某个岗位的全部聊天图片（按文件名前缀匹配）。
     *
     * @param jdId 岗位 ID
     */
    fun deleteJd(jdId: String) {
        imagesDir.listFiles { f -> f.name.startsWith(jdId.safeName() + "_") }?.forEach { it.delete() }
    }

    /**
     * 按最长边等比缩放位图，已足够小时直接复用原图避免额外分配。
     *
     * @param src 原始位图
     * @param max 允许的最大边长
     * @return 缩放后的位图（可能与 src 相同）
     */
    private fun scale(src: Bitmap, max: Int): Bitmap {
        val w = src.width; val h = src.height
        if (w <= max && h <= max) return src
        val ratio = if (w > h) max.toFloat() / w else max.toFloat() / h
        return Bitmap.createScaledBitmap(src, (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1), true)
    }

    /**
     * 把外部传入的 ID 清洗为安全文件名片段：只保留字母数字与 `-`/`_`。
     */
    private fun String.safeName() = map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    companion object {
        /**
         * 基于应用私有目录构造实例；`content://` URI 先由调用方复制进 filesDir。
         *
         * @param context 上下文（取 applicationContext 的 filesDir）
         * @return 绑定到 `filesDir/jd/chats` 的图片存储
         */
        fun from(context: Context) = ChatImageStore(File(context.filesDir, "jd/chats"))
    }
}

/** 每条 JD 一份会话日志。 */
class ChatSessionStore(private val dir: File) {
    init { dir.mkdirs() }

    /**
     * 打开某个岗位专属的会话事件日志（每条 JD 一个 `chats/<jdId>.jsonl`）。
     *
     * @param jdId 岗位 ID，先做文件名清洗
     * @return 绑定到本地 jsonl 文件的事件日志
     */
    fun log(jdId: String): EventLog = EventLog(File(dir, "${jdId.safeName()}.jsonl"))

    /**
     * 删除指定记录。
     *
     * @param jdId 岗位 ID
     */
    fun delete(jdId: String) {
        File(dir, "${jdId.safeName()}.jsonl").delete()
    }

    /**
     * 把外部传入的 ID 清洗为安全文件名片段：只保留字母数字与 `-`/`_`。
     */
    private fun String.safeName() = map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }.joinToString("")

    companion object {
        /**
         * 从。
         *
         * @param context 上下文
         */
        fun from(context: Context) = ChatSessionStore(File(context.filesDir, "jd/chats"))
    }
}
