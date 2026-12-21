package com.rabbitc.subway.jd

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File

/**
 * 简历图片素材：`filesDir/jd/images/`。
 *
 * md 里只写文件名（`![证件照](avatar.jpg)`），导出 PDF 时按目录解析，
 * 这样 md 可以随便复制/同步，不会因为绝对路径变化而丢图。
 */
class JdImages(private val context: Context) {

    val dir: File = File(context.filesDir, "jd/images").apply { mkdirs() }

    /**
     * 列表。
     */
    fun list(): List<File> = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name } ?: emptyList()

    /** 把相册 URI 拷进素材目录，返回落库后的文件名。 */
    fun import(uri: Uri): String? {
        val name = queryName(uri) ?: "img_${System.currentTimeMillis()}.jpg"
        val safe = name.replace(Regex("""[\\/:*?"<>|]"""), "_")
        val target = uniqueFile(safe)
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { out -> input.copyTo(out) }
            } ?: return null
            target.name
        }.getOrNull()
    }

    /**
     * 文件。
     *
     * @param name 名称
     */
    fun file(name: String): File = File(dir, File(name).name)

    /**
     * unique文件。
     *
     * @param name 名称
     */
    private fun uniqueFile(name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ".jpg"
        var i = 2
        while (f.exists()) {
            f = File(dir, "$base-$i$ext")
            i++
        }
        return f
    }

    /**
     * 查询名称。
     *
     * @param uri 地址
     */
    private fun queryName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
}
