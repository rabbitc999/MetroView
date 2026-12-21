package com.rabbitc.subway.activity

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rabbitc.subway.R
import com.rabbitc.subway.network.SyncProtocol
import com.rabbitc.subway.network.TcpSyncClient
import com.rabbitc.subway.network.TcpSyncServer
import com.rabbitc.subway.network.SyncCallback

/**
 * 多端同步页 —— 两台设备互换记录与求职助手的数据。
 *
 * 两端角色对称：一台开「开始接收」当服务端，另一台填它的地址点「连接」。
 * 连上后一次做完两个方向：先推自己的数据给对方，再请求对方的数据合并进本机。
 *
 * 互换内容：打卡记录、历史行程、投递记录、求职配置（个人信息/评分口径/AI 端点/解析规则/招呼语模板）、
 * 简历主稿。合并口径按「不破坏本机已有内容」定：记录按 id/时间戳去重取新，
 * 配置逐字段补缺，简历主稿本机改过就保留本机。API Key 不同步。
 *
 * 全部走局域网 TCP，不经过任何服务器；电脑端（MetroEditor）仍可用同一个协议连进来。
 */
class SyncActivity : AppCompatActivity() {

    private var server: TcpSyncServer? = null
    private var client: TcpSyncClient? = null

    private lateinit var localAddr: TextView
    private lateinit var localStatus: TextView
    private lateinit var serveBtn: Button
    private lateinit var logView: TextView

    /**
     * Activity/组件生命周期回调：创建时初始化视图、数据绑定与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "多端同步"
        setContentView(R.layout.activity_sync)

        findViewById<TextView>(R.id.editorTitle).text = "多端同步"
        findViewById<View>(R.id.editorBackBtn).setOnClickListener { finish() }

        localAddr = findViewById(R.id.syncLocalAddr)
        localStatus = findViewById(R.id.syncLocalStatus)
        serveBtn = findViewById(R.id.syncServeBtn)
        logView = findViewById(R.id.syncLog)

        localAddr.text = hostAddress()

        serveBtn.setOnClickListener {
            if (server?.isRunning() == true) toggleServer() else confirmBeforeSync(SYNC_ROLE_SERVE)
        }
        findViewById<Button>(R.id.syncConnectBtn).setOnClickListener { confirmBeforeSync(SYNC_ROLE_CONNECT) }
    }

    // ==================== 同步前的告知与确认 ====================

    /**
     * 同步是不可逆的双向互换，而且传的是明文、对方不验身份，所以两个角色都要先明确告知、由用户点确认。
     *
     * 服务端（「开始接收」）一旦监听，同网段的任何设备连上来就能把本机数据拉走；
     * 客户端（「连接」）也是连上即推即拉。这个提示不是走过场，是用户唯一能拦下来的地方。
     */
    private fun confirmBeforeSync(role: String) {
        val scope = "打卡记录、历史行程、投递记录、求职配置和简历主稿"
        val detail = if (role == SYNC_ROLE_SERVE) {
            "开启后本机会在局域网监听，「同一 Wi-Fi 下的任何设备」只要知道地址就能连上来，" +
                "把本机的${scope}读走，也会把它的数据写进本机。\n\n" +
                "同步内容是明文传输、对方不校验身份，请不要在公共 / 公司等不可信 Wi-Fi 下开启，" +
                "用完及时点「停止接收」。"
        } else {
            "连接后会与对方「双向互换」${scope}：" +
                "先把你本机的数据推给对方，再拉取对方的数据合并进来。\n\n" +
                "同步内容是明文传输、不校验对方身份，请确认这个地址（${
                    findViewById<EditText>(R.id.syncPeerIp).text.toString().trim().ifEmpty { "未填" }
                }）是你自己的设备，不要在不可信的 Wi-Fi 下操作。"
        }
        AlertDialog.Builder(this)
            .setTitle("⚠ 同步前请确认")
            .setMessage(detail)
            .setPositiveButton("我已了解，继续") { _, _ ->
                if (role == SYNC_ROLE_SERVE) toggleServer() else connectToPeer()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ==================== 本机地址 ====================

    /**
     * hostaddress。
     */
    @SuppressLint("SetTextI18n")
    private fun hostAddress(): String {
        val ip = TcpSyncServer.localIpv4()
        return if (ip == null) {
            "没取到本机 IP，确认两台设备连在同一个 Wi-Fi"
        } else {
            "$ip : ${SyncProtocol.DEFAULT_PORT}"
        }
    }

    // ==================== 接收端 ====================

    /**
     * toggle服务端。
     */
    private fun toggleServer() {
        val running = server?.isRunning() == true
        if (running) {
            server?.stop()
            server = null
            serveBtn.text = "开始接收"
            localStatus.text = "未开启"
            appendLog("已停止监听")
            return
        }
        if (server == null) {
            server = TcpSyncServer(this, object : TcpSyncServer.Callback {
                /**
                 * 响应started。
                 *
                 * @param port port 参数
                 */
                override fun onStarted(port: Int) {
                    localStatus.text = "监听中 · 等待对方连接"
                    appendLog("开始监听 $port")
                }

                /**
                 * 错误回调：记录原因并向用户提示。
                 *
                 * @param message 消息
                 */
                override fun onError(message: String) {
                    localStatus.text = "启动失败"
                    appendLog("启动失败：$message")
                    serveBtn.text = "开始接收"
                }

                /**
                 * 对端连接建立回调。
                 *
                 * @param peerName 对端名称 参数
                 * @param peerIp 对端ip 参数
                 */
                override fun onPeerConnected(peerName: String, peerIp: String) {
                    localStatus.text = "已连接 · $peerName"
                    appendLog("已连接：$peerName（$peerIp）")
                    Toast.makeText(this@SyncActivity, "已连接：$peerName", Toast.LENGTH_SHORT).show()
                }

                /**
                 * 对端连接断开回调。
                 *
                 * @param reason 原因
                 */
                override fun onPeerDisconnected(reason: String) {
                    localStatus.text = "监听中 · 等待对方连接"
                    appendLog("对方断开：$reason")
                }

                /**
                 * 日志回调：追加一条运行日志。
                 *
                 * @param message 消息
                 */
                override fun onLog(message: String) {
                    appendLog(message)
                }
            })
        }
        if (server?.start(SyncProtocol.DEFAULT_PORT) == true) {
            serveBtn.text = "停止接收"
        }
    }

    // ==================== 主动连接 ====================

    /**
     * 连接转为对端。
     */
    private fun connectToPeer() {
        val ip = findViewById<EditText>(R.id.syncPeerIp).text.toString().trim()
        val portText = findViewById<EditText>(R.id.syncPeerPort).text.toString().trim()
        if (TextUtils.isEmpty(ip)) {
            Toast.makeText(this, "先填对方设备上显示的地址", Toast.LENGTH_SHORT).show()
            return
        }
        val port = portText.toIntOrNull()
        if (port == null || port <= 0 || port > 65535) {
            Toast.makeText(this, "端口无效", Toast.LENGTH_SHORT).show()
            return
        }

        client?.disconnect()
        client = TcpSyncClient(this, object : SyncCallback {
            /**
             * 网络连接建立回调。
             *
             * @param serverName 服务端名称 参数
             */
            override fun onConnected(serverName: String) {
                appendLog("已连上：$serverName")
            }

            /**
             * 网络连接断开回调。
             *
             * @param reason 原因
             */
            override fun onDisconnected(reason: String) {
                appendLog("连接断开：$reason")
            }

            /**
             * 同步完成回调。
             *
             * @param fileName 文件名称 参数
             * @param success success 参数
             * @param message 消息
             */
            override fun onDataSynced(fileName: String, success: Boolean, message: String) {
                appendLog((if (success) "同步成功：" else "同步失败：") + fileName + " " + message)
            }

            /**
             * 日志回调：追加一条运行日志。
             *
             * @param message 消息
             */
            override fun onLog(message: String) {
                appendLog(message)
            }
        })
        client?.connect(ip, port)
        appendLog("正在连接 $ip:$port …")
    }

    // ==================== 日志 ====================

    /** 只留最近 40 行，够看清一次同步的过程，又不会把页面撑太长。 */
    private fun appendLog(line: String) {
        val old = logView.text?.toString().orEmpty()
        val lines = if (old.isEmpty() || old.startsWith("还没有记录")) {
            emptyList()
        } else {
            old.split("\n")
        }
        val merged = (lines + line).takeLast(40)
        logView.text = merged.joinToString("\n")
    }

    /**
     * 生命周期回调：销毁时释放资源、注销监听与回调。
     */
    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
        server = null
        client?.disconnect()
        client = null
    }

    private companion object {
        /** 本机当服务端「开始接收」。 */
        const val SYNC_ROLE_SERVE = "serve"

        /** 本机当客户端「去连对方」。 */
        const val SYNC_ROLE_CONNECT = "connect"
    }
}
