package com.rabbitc.subway.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 检查 GitHub 上的发行版（release），有新版本时提示去下载。
 *
 * 这个应用不上架商店，所以「装完就定格」是它最实际的问题：作者修了 bug、补了线路，
 * 拿到 APK 的人不会知道。这里用 GitHub 的 releases 接口补上这一环。
 *
 * 边界（与「不统计用户」一致）：
 * - 只发一个 GET，读 tag_name 与 .apk 资产地址，不上传任何内容；
 * - 没有服务器，请求直达 api.github.com，作者的服务器不存在；
 * - 只在设置里开启时检查，启动时一天最多一次。
 */
object UpdateChecker {

    const val REPO = "rabbitc999/MetroAndroid"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"

    /** 没有 .apk 资产时退回到发行版页面。 */
    const val PAGE = "https://github.com/$REPO/releases/latest"

    private const val PREFS = "update_check"
    private const val KEY_LAST_AT = "last_check_at"
    private const val KEY_PROMPTED = "prompted_version"
    const val KEY_ENABLED = "enabled"

    /** 启动时静默检查的间隔：一天最多一次。 */
    private const val LAUNCH_INTERVAL_MS = 24L * 60 * 60 * 1000

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 结果。
     */
    sealed class Result {
        /** 有更新：[apkUrl] 为空表示发行版只挂了页面，没有直链安装包。 */
        data class Newer(val version: String, val pageUrl: String, val apkUrl: String?) : Result()

        /**
         * latest。
         */
        data class Latest(val version: String) : Result()

        /** 仓库还没有发布过 release。 */
        object NoRelease : Result()

        /**
         * failed。
         */
        data class Failed(val reason: String) : Result()
    }

    // ==================== 版本比较 ====================

    /** "v1.2.3" / "1.2.3-full" → [1, 2, 3]：只取数字段，前缀 v 与 -full/-lite 后缀自然被忽略。 */
    private fun versionParts(raw: String?): List<Int> =
        Regex("""\d+""").findAll(raw.orEmpty())
            .map { it.value.toIntOrNull() ?: 0 }
            .toList()

    /** 远端版本是否比本机新；任一侧解析不出数字时一律当作「不新」，避免误报。 */
    fun isNewer(remote: String?, local: String?): Boolean {
        val r = versionParts(remote)
        val l = versionParts(local)
        if (r.isEmpty()) return false
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    /**
     * local版本。
     *
     * @param context 上下文
     */
    fun localVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0"
    } catch (error: Exception) {
        "1.0"
    }

    /**
     * 当前包属于哪个 flavor，用来从发行版附件里挑对应的安装包。
     *
     * 不能只判断「是不是 lite」：lite 记 false 时 tiny 会被判成 full，
     * 于是 tiny 用户点「去下载」拿到的是一份 80 MB 的 full 包。
     */
    private fun flavorKey(context: Context): String {
        val version = localVersion(context)
        return when {
            version.endsWith("-tiny") -> "tiny"
            version.endsWith("-lite") -> "lite"
            else -> "full"
        }
    }

    // ==================== 请求 ====================

    /** 阻塞调用，务必在工作线程执行。 */
    fun checkSync(context: Context): Result {
        val request = Request.Builder()
            .url(API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "MetroAndroid-UpdateChecker")
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 404) {
                    Result.NoRelease
                } else if (!response.isSuccessful) {
                    Result.Failed("HTTP $code")
                } else {
                    parse(response.body?.string().orEmpty(), context)
                }
            }
        } catch (error: Exception) {
            Result.Failed(error.javaClass.simpleName)
        }
    }

    /**
     * 把原始数据解析为内部模型。
     *
     * @param body body 参数
     * @param context 上下文
     */
    private fun parse(body: String, context: Context): Result {
        val root = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return Result.Failed("返回不是 JSON")
        val tag = root.string("tag_name")?.trim().orEmpty()
        if (tag.isEmpty()) return Result.Failed("发行版没有版本号")
        val page = root.string("html_url")?.takeIf { it.isNotBlank() } ?: PAGE
        val local = localVersion(context)
        return if (isNewer(tag, local)) {
            Result.Newer(tag, page, pickApk(root, flavorKey(context)))
        } else {
            Result.Latest(local)
        }
    }

    /** 优先挑与本机 flavor 同名的包（full / lite / tiny），没有就挑第一个 .apk。 */
    internal fun pickApk(root: JsonObject, flavor: String): String? {
        val list = root.get("assets")
            ?.takeIf { it.isJsonArray }
            ?.asJsonArray
            ?: return null
        val apks = list.mapNotNull { element ->
            val obj = element.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val name = obj.string("name")?.lowercase().orEmpty()
            if (!name.endsWith(".apk")) return@mapNotNull null
            val url = obj.string("browser_download_url") ?: return@mapNotNull null
            name to url
        }
        if (apks.isEmpty()) return null
        return (apks.firstOrNull { it.first.contains(flavor) } ?: apks.first()).second
    }

    /**
     * string。
     *
     * @param key 键
     */
    private fun JsonObject.string(key: String): String? =
        runCatching { get(key)?.takeIf { it.isJsonPrimitive }?.asString }.getOrNull()

    // ==================== 开关与限频 ====================

    /**
     * prefs。
     *
     * @param context 上下文
     */
    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 判断启用是否成立。
     *
     * @param context 上下文
     */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    /**
     * 设置开关状态并即时生效。
     *
     * @param context 上下文
     * @param enabled 是否启用
     */
    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * 判断检查响应launch是否成立。
     *
     * @param context 上下文
     */
    private fun shouldCheckOnLaunch(context: Context): Boolean {
        if (!isEnabled(context)) return false
        val last = prefs(context).getLong(KEY_LAST_AT, 0L)
        return System.currentTimeMillis() - last >= LAUNCH_INTERVAL_MS
    }

    /**
     * markchecked。
     *
     * @param context 上下文
     */
    fun markChecked(context: Context) {
        prefs(context).edit().putLong(KEY_LAST_AT, System.currentTimeMillis()).apply()
    }

    /**
     * alreadyprompted。
     *
     * @param context 上下文
     * @param version 版本 参数
     */
    private fun alreadyPrompted(context: Context, version: String): Boolean =
        prefs(context).getString(KEY_PROMPTED, null) == version

    /**
     * markprompted。
     *
     * @param context 上下文
     * @param version 版本 参数
     */
    private fun markPrompted(context: Context, version: String) {
        prefs(context).edit().putString(KEY_PROMPTED, version).apply()
    }

    // ==================== 启动时静默检查 ====================

    /**
     * 主线程调用即可。只在「开着开关 + 距上次检查超过一天 + 有更新 + 该版本没提示过」时才弹窗，
     * 所以正常启动不会有任何打扰，也不会每次都请求一次。
     */
    @JvmStatic
    fun checkOnLaunch(context: Context) {
        if (!shouldCheckOnLaunch(context)) return
        markChecked(context)
        val app = context.applicationContext
        Thread {
            val result = checkSync(app)
            if (result !is Result.Newer) return@Thread
            if (alreadyPrompted(app, result.version)) return@Thread
            markPrompted(app, result.version)
            Handler(Looper.getMainLooper()).post { showDialog(context, result) }
        }.start()
    }

    // ==================== 提示 ====================

    /**
     * 显示对话框。
     *
     * @param context 上下文
     * @param info 信息 参数
     */
    fun showDialog(context: Context, info: Result.Newer) {
        if (context is Activity && context.isFinishing) return
        runCatching {
            AlertDialog.Builder(context)
                .setTitle("有新版本 ${info.version}")
                .setMessage(
                    "现在装的是 ${localVersion(context)}。\n\n" +
                        "下载走浏览器，装的时候系统会问一次「允许安装未知来源的应用」。"
                )
                .setPositiveButton("去下载") { _, _ -> open(context, info.apkUrl ?: info.pageUrl) }
                .setNegativeButton("以后再说", null)
                .show()
        }
    }

    /**
     * 打开并载入指定数据。
     *
     * @param context 上下文
     * @param url 链接 参数
     */
    fun open(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (error: Exception) {
            Toast.makeText(context, "没有能打开链接的应用", Toast.LENGTH_SHORT).show()
        }
    }
}
