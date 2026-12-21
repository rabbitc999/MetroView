package com.rabbitc.subway.activity

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.about.AboutStory
import com.rabbitc.subway.update.UpdateChecker

/**
 * 关于作者页（原为 dialog_about.xml + AlertDialog，现已改成独立全屏页）。
 * 页面结构由 activity_about.xml 定义：作者 / 作者的故事 / 相关链接。
 */
class AboutActivity : AppCompatActivity() {

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "关于"
        setContentView(R.layout.activity_about)

        findViewById<TextView>(R.id.editorTitle).text = "关于"
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }
        findViewById<TextView>(R.id.aboutVersion).text = appVersionName()

        findViewById<View>(R.id.aboutGithubRow).setOnClickListener {
            openUrl("https://github.com/rabbitc999/MetroAndroid")
        }
        findViewById<View>(R.id.aboutBilibiliRow).setOnClickListener { openBilibiliSpace() }

        bindStory()
        bindUpdate()
    }

    // ==================== 更新检查 ====================

    /** 进页面就静默查一次；有新版时这一行变成入口，点一下弹下载提示。 */
    private fun bindUpdate() {
        val row = findViewById<View>(R.id.aboutUpdateRow)
        if (!UpdateChecker.isEnabled(this)) {
            updateValue().text = "已在设置里关闭"
            return
        }
        runUpdateCheck()
        row.setOnClickListener {
            val info = pending
            if (info != null) UpdateChecker.showDialog(this, info) else runUpdateCheck()
        }
    }

    private var pending: UpdateChecker.Result.Newer? = null

    /**
     * 更新当前显示数值。
     */
    private fun updateValue(): TextView = findViewById(R.id.aboutUpdateValue)

    /**
     * 执行新版本检查。
     */
    private fun runUpdateCheck() {
        pending = null
        updateValue().text = "检查中…"
        val app = applicationContext
        Thread {
            val result = UpdateChecker.checkSync(app)
            UpdateChecker.markChecked(app)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                pending = null
                updateValue().text = when (result) {
                    is UpdateChecker.Result.Newer -> {
                        pending = result
                        "有新版本 ${result.version} · 去下载"
                    }
                    is UpdateChecker.Result.Latest -> "已是最新"
                    UpdateChecker.Result.NoRelease -> "还没有发布版"
                    is UpdateChecker.Result.Failed -> "检查失败（${result.reason}）· 点这里重试"
                }
            }
        }.start()
    }

    /**
     * 「作者的故事」卡片：摘要取开头两段，字数/节数当场数出来，不写死在布局里
     * （以后改文章，卡片上的数字自己会跟着变）。
     */
    private fun bindStory() {
        val blocks = runCatching {
            assets.open("about/story.md").bufferedReader().use { it.readText() }
        }.map { AboutStory.parse(it) }.getOrNull()

        val lead = findViewById<TextView>(R.id.aboutStoryLead)
        if (blocks.isNullOrEmpty()) {
            lead.text = "故事还没写。"
            findViewById<View>(R.id.aboutStoryBtn).isEnabled = false
            return
        }
        lead.text = AboutStory.lead(blocks)
        findViewById<TextView>(R.id.aboutStoryMeta).text = buildString {
            append("约 ").append(AboutStory.hanziCount(blocks)).append(" 字")
            append(" · ").append(AboutStory.sectionCount(blocks)).append(" 节")
            append(" · 一个人从四年级写到现在")
        }
        findViewById<View>(R.id.aboutStoryBtn).setOnClickListener { openStory() }
        findViewById<View>(R.id.aboutStoryLead).setOnClickListener { openStory() }
    }

    /**
     * 打开故事详情页。
     */
    private fun openStory() {
        startActivity(Intent(this, AboutStoryActivity::class.java))
    }

    /** 版本号从包信息里读，避免依赖 BuildConfig（本项目未开启 buildConfig 生成）。 */
    private fun appVersionName(): String = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        info.versionName ?: "1.0"
    } catch (error: Exception) {
        "1.0"
    }

    /**
     * 用浏览器打开链接。
     *
     * @param url 链接 参数
     */
    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (error: Exception) {
            Toast.makeText(this, "无法打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    /** 优先用 bilibili:// 拉起客户端，未安装时回退到网页。 */
    private fun openBilibiliSpace() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("bilibili://space/291318539"))
                .setPackage("tv.danmaku.bili"))
        } catch (error: Exception) {
            openUrl("https://space.bilibili.com/291318539")
        }
    }
}
