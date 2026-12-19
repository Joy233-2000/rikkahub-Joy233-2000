package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryFileEntity
import me.rerere.rikkahub.data.model.MemoryFile
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.io.File

private const val TAG = "MemorySnapshotStore"

private const val DIR_NAME = "memory_snapshot"

/** 回滚要做的两件事：删掉哪些、把哪些写回什么内容 */
internal data class RestorePlan(
    val deletePaths: List<String>,
    val upsert: List<MemoryFileEntity>,
)

/**
 * 算出整份写回的具体动作。抽成纯函数是为了能脱离数据库测：
 * 三种情况（新建的删掉、改过的写回、删过的重建）都在这里决定。
 *
 * 钉选沿用当前值——回滚只回内容，不回用户的操作。文件已经不在了就只能是没钉。
 */
internal fun planRestore(
    memoryId: String,
    snapshot: MemorySnapshot,
    current: List<MemoryFileEntity>,
): RestorePlan {
    val byPath = current.associateBy { it.path }
    val target = snapshot.files.associateBy { it.path }
    return RestorePlan(
        deletePaths = (byPath.keys - target.keys).filter { isLongTerm(it) },
        upsert = snapshot.files.map { file ->
            MemoryFileEntity(
                assistantId = memoryId,
                path = file.path,
                content = file.content,
                updatedAt = file.updatedAt,
                pinned = byPath[file.path]?.pinned ?: false,
            )
        },
    )
}

/**
 * 一份记忆库快照：做梦之前把长期文件整份抄下来，出事时能整份写回去。
 *
 * 只抄 [isLongTerm] 的那些——召回库只追加、结构写不坏，压缩块做梦只翻状态、正文不改，
 * 两者都不在本快照的范围内。
 */
@Serializable
data class MemorySnapshot(
    /** 拍快照的时刻（epoch millis），界面上要写明「回到这个时刻之前」 */
    val takenAt: Long,
    val files: List<MemorySnapshotFile> = emptyList(),
    /**
     * 还没收尾：做梦跑到一半崩了、或者进程被杀，收尾那段没走到。
     *
     * 这时候明细（改动几个文件）没有，但快照本身是完整的、照样能回滚——崩在半路恰恰是最需要它的时候。
     */
    val unfinished: Boolean = true,
    /** 这次做梦碰过的文件路径，只用来在界面上说清「撤了会不会白撤」 */
    val touchedPaths: List<String> = emptyList(),
) {
    val touchedCount: Int get() = touchedPaths.size

    /** 值不值得给用户一个撤销入口：今天动了东西，或者上次没收拾干净 */
    val isWorthOffering: Boolean get() = touchedCount > 0 || unfinished
}

@Serializable
data class MemorySnapshotFile(
    val path: String,
    val content: String,
    val updatedAt: Long,
)

/**
 * 快照的存盘格式。
 *
 * [Json.encodeDefaults] 必须打开：`unfinished` 的默认值是 true，收尾后写 false 时若被当成
 * 「默认值省略」，读回来就又变回 true，撤销入口会一直显示「那次没跑完」。
 */
internal val snapshotJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * 长期文件的判定：模型能自己写的那批。
 *
 * 召回库由检索独占（只追加）、日记目录只由系统写，两者都不参与回滚。
 */
internal fun isLongTerm(path: String): Boolean =
    path != RECALL_PATH && MemoryFile.diaryDateOf(path) == null && MemoryFile.diarySequenceOf(path) == null

/**
 * 立即做梦的回滚：一份快照，存在应用私有目录里，不走数据库（不为此加一次迁移）。
 *
 * 一个记忆库只留一份，新的覆盖旧的——只回滚「上一次立即做梦」，不给无限历史。
 * 自动整理不拍快照，所以这里的快照永远对应某一次手动整理。
 */
class MemorySnapshotStore(
    context: Context,
    private val memoryRepository: MemoryRepository,
    private val database: AppDatabase,
) {
    private val appContext = context.applicationContext

    private fun fileOf(memoryId: String): File {
        val safe = memoryId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(File(appContext.filesDir, DIR_NAME), "$safe.json")
    }

    /**
     * 拍快照。失败只记日志、返回 false：拍不下来不该拦住做梦本身，
     * 大不了这一次没有回滚可点。
     */
    suspend fun capture(memoryId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val files = memoryRepository.getFiles(memoryId)
                .filter { isLongTerm(it.path) }
                .map { MemorySnapshotFile(path = it.path, content = it.content, updatedAt = it.updatedAt) }
            write(memoryId, MemorySnapshot(takenAt = System.currentTimeMillis(), files = files))
        }.onFailure { Log.w(TAG, "capture $memoryId failed", it) }.isSuccess
    }

    /** 做梦收尾：把「碰过哪些文件」补进快照。没有快照时什么都不做 */
    suspend fun markOutcome(memoryId: String, touchedPaths: List<String>) = withContext(Dispatchers.IO) {
        runCatching {
            val snapshot = read(memoryId) ?: return@runCatching
            write(
                memoryId,
                snapshot.copy(unfinished = false, touchedPaths = touchedPaths.distinct().sorted()),
            )
        }.onFailure { Log.w(TAG, "mark outcome $memoryId failed", it) }
    }

    /** 界面读快照信息；文件不存在、读坏了都返回 null，不会让记忆页崩掉 */
    suspend fun load(memoryId: String): MemorySnapshot? = withContext(Dispatchers.IO) {
        runCatching { read(memoryId) }.getOrNull()
    }

    suspend fun clear(memoryId: String) = withContext(Dispatchers.IO) {
        runCatching { fileOf(memoryId).delete() }
    }

    /**
     * 整份写回。
     *
     * 三件事一起做，装在一个事务里：梦之后新建的长期文件删掉、还在的内容写回旧的、
     * 被删过的重建。中途崩掉时事务整体回退——半截状态比不撤更糟。
     *
     * 钉选不跟着回滚：写入时沿用当前值（文件已经不在了就只能是没钉）。钉选是用户的操作，
     * 不该因为模型写坏了文件连带着被撤掉。
     */
    suspend fun restore(memoryId: String): Boolean = withContext(Dispatchers.IO) {
        val snapshot = runCatching { read(memoryId) }.getOrNull() ?: return@withContext false
        runCatching {
            database.withTransaction {
                val dao = database.memoryDao()
                val plan = planRestore(memoryId, snapshot, dao.getFilesOfAssistant(memoryId))
                plan.deletePaths.forEach { dao.deleteFile(memoryId, it) }
                if (plan.upsert.isNotEmpty()) dao.upsertFiles(plan.upsert)
            }
        }.onFailure { Log.w(TAG, "restore $memoryId failed", it) }.isSuccess
    }

    private fun read(memoryId: String): MemorySnapshot? {
        val file = fileOf(memoryId)
        if (!file.isFile) return null
        return snapshotJson.decodeFromString(MemorySnapshot.serializer(), file.readText())
    }

    private fun write(memoryId: String, snapshot: MemorySnapshot) {
        val file = fileOf(memoryId)
        file.parentFile?.mkdirs()
        // 先写临时文件再改名：写到一半断电时，旧快照还在，不会变成半份 JSON
        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.writeText(snapshotJson.encodeToString(MemorySnapshot.serializer(), snapshot))
        if (!temp.renameTo(file)) {
            file.delete()
            temp.renameTo(file)
        }
    }
}
