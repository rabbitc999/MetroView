package com.rabbitc.subway.jd

import android.content.Context
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.ProfileStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * 一条 JD 档案。
 *
 * [fields] 是解析出的原始结构化字段（改了就等于人工修正 JD）；
 * [greeting] / [tailoredResumeMd] 是 AI 产出、可人工微调后的定稿；
 * 评分快照（[scoreTotal] 等）随评估写入，列表页直接读，不必重算。
 */
@Serializable
data class JdRecord(
    val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val fields: JdFields = JdFields(),
    /** 来源：text（粘贴文本）/ manual（手填）/ shot（截图经视觉模型识别） */
    val source: String = SOURCE_TEXT,
    val rawText: String = "",
    /** 通勤模式快照：METRO / WALK / MANUAL */
    val mode: String = "METRO",
    val scoreTotal: Double = 0.0,
    val scoreMax: Double = 90.0,
    val tier: String = "",
    /** 评分结论一句话（"极其合适：…"），详情页直接展示，不必重算。 */
    val verdict: String = "",
    /** 经验缩水系数说明（"1-3年 → ×0.9"）。 */
    val expNote: String = "",
    /** 四个分项快照：「通勤 12.3 / 20」这样的可读行。 */
    val scoreParts: List<String> = emptyList(),
    val commuteMinutes: Double = 0.0,
    val commuteText: String = "",
    val matchScore: Int = 0,
    /** 匹配理由与不匹配项的快照。 */
    val matchDetail: String = "",
    /** 人工指定的公司最近地铁站（POI 定位失败/要纠偏时用），重算时优先于自动定位。 */
    val manualStation: String = "",
    /**
     * 手填的门到门单程分钟（MANUAL 模式用）。
     *
     * 这条是为了「所在城市没有地铁」：没有路网、没配住处站、公司也定位不到时，
     * 直接填一个通勤时间照样能算分，不用被迫留空。
     */
    val manualMinutes: Double = 0.0,
    val direction: String = "general",
    val greeting: String? = null,
    val tailoredResumeMd: String? = null,
    /** 投递状态：待投 / 已投 / 已读 / 面试 / 已拒 / 归档 */
    val status: String = STATUS_TODO,
) {
    val title: String get() = fields.title.orEmpty()
    val company: String get() = fields.company.orEmpty()
    val salary: String get() = fields.salary.orEmpty()
    val location: String
        get() = listOfNotNull(fields.city, fields.district, fields.area)
            .filter { it.isNotBlank() }.distinct().joinToString("·")

    companion object {
        /** 截图经视觉模型识别导入（旧版 OCR 记录也沿用此来源） */
        const val SOURCE_SHOT = "shot"
        const val SOURCE_TEXT = "text"
        const val SOURCE_MANUAL = "manual"

        const val STATUS_TODO = "待投"
        const val STATUS_SENT = "已投"
        const val STATUS_READ = "已读"
        const val STATUS_INTERVIEW = "面试"
        const val STATUS_REJECTED = "已拒"
        const val STATUS_ARCHIVED = "归档"

        val ALL_STATUS = listOf(
            STATUS_TODO, STATUS_SENT, STATUS_READ, STATUS_INTERVIEW, STATUS_REJECTED, STATUS_ARCHIVED
        )
    }
}

/**
 * JD 档案仓库：`filesDir/jd/records.jsonl`，一行一条（追加快、易导出、坏行可跳过）。
 *
 * 写入走整表重写（档案量级在几百条内），保证 upsert/delete 语义简单可靠。
 * 所有方法都是同步 IO，调用方放后台线程。
 */
class JdRecordStore(private val dir: File) {

    private val file = File(dir.apply { mkdirs() }, "records.jsonl")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /**
     * all。
     */
    @Synchronized
    fun all(): List<JdRecord> {
        if (!file.exists()) return emptyList()
        return file.readLines()
            .asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                runCatching { json.decodeFromString(JdRecord.serializer(), line) }.getOrNull()
            }
            .sortedByDescending { it.createdAt }
            .toList()
    }

    /**
     * 获取数据。
     *
     * @param id 标识符
     */
    @Synchronized
    fun get(id: String): JdRecord? = all().firstOrNull { it.id == id }

    /**
     * upsert。
     *
     * @param record 记录 参数
     */
    @Synchronized
    fun upsert(record: JdRecord): JdRecord {
        val stamped = record.copy(updatedAt = System.currentTimeMillis())
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.id == stamped.id }
        if (idx >= 0) list[idx] = stamped else list.add(stamped)
        write(list)
        return stamped
    }

    /**
     * 删除指定记录。
     *
     * @param id 标识符
     */
    @Synchronized
    fun delete(id: String) {
        write(all().filterNot { it.id == id })
    }

    /**
     * 清空数据。
     */
    @Synchronized
    fun clear() {
        write(emptyList())
    }

    /**
     * 多端同步的合并入口：按 id 对齐，[JdRecord.updatedAt] 新的胜出。
     *
     * <p>不用 [upsert] 是因为它会重打 updatedAt —— 那等于「谁后同步谁的就新」，
     * 会把另一台设备上刚改成「已投」的状态按回去。这里原样保留对方的时间戳。</p>
     *
     * @return 实际新增或更新的条数
     */
    @Synchronized
    fun mergeIncoming(incoming: List<JdRecord>): Int {
        if (incoming.isEmpty()) return 0
        val byId = all().associateBy { it.id }.toMutableMap()
        var changed = 0
        for (record in incoming) {
            val local = byId[record.id]
            if (local == null || record.updatedAt > local.updatedAt) {
                byId[record.id] = record
                changed++
            }
        }
        if (changed > 0) write(byId.values.sortedByDescending { it.createdAt })
        return changed
    }

    /** 仅更新状态（列表页左滑/长按用），避免整条记录回写。 */
    @Synchronized
    fun updateStatus(id: String, status: String) {
        val list = all().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        list[idx] = list[idx].copy(status = status, updatedAt = System.currentTimeMillis())
        write(list)
    }

    /**
     * 写入数据。
     *
     * @param list 列表
     */
    private fun write(list: List<JdRecord>) {
        val text = list.joinToString("\n") { json.encodeToString(JdRecord.serializer(), it) }
        file.writeText(text)
    }
}

/**
 * 求职助手的数据入口：配置目录（`filesDir/jd/`）与档案仓库的进程级单例。
 *
 * 配置与 MetroAndroid 原有设置（`commute_settings` / `amap_settings`）互不干扰，
 * 只共享「住处位置 + 步行参数 + 高德 Key」这三样。
 */
object JdStores {

    @Volatile
    private var profileStore: ProfileStore? = null

    @Volatile
    private var recordStore: JdRecordStore? = null

    /**
     * 返回方向标识。
     *
     * @param context 上下文
     */
    fun dir(context: Context): File = File(context.filesDir, "jd")

    /**
     * 个人资料。
     *
     * @param context 上下文
     */
    fun profile(context: Context): ProfileStore {
        profileStore?.let { return it }
        return synchronized(this) {
            profileStore ?: ProfileStore(dir(context)) { readDefaultResume(context) }
                .also { profileStore = it }
        }
    }

    /**
     * 记录。
     *
     * @param context 上下文
     */
    fun records(context: Context): JdRecordStore {
        recordStore?.let { return it }
        return synchronized(this) {
            recordStore ?: JdRecordStore(dir(context)).also { recordStore = it }
        }
    }

    /** 内置简历主稿：随包 assets 里的 `resume_main.md`。 */
    fun readDefaultResume(context: Context): String = runCatching {
        context.assets.open("resume_main.md").bufferedReader().use { it.readText() }
    }.getOrDefault("")
}
