package me.rerere.rikkahub.data.ai

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.repository.MemoryRepository
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64

/**
 * 剧情原文切片的向量侧车索引，存 filesDir/story_vec/<memoryId>.json：
 * `{v, backend, dim, items: {sha256(段落文本): base64(float32[512])}}`。
 *
 * 切片不另存，段落直接从各块的 `/diary/<块>.md` 里按「经过」段序取。键是段落文本的哈希：
 * 文本变了自然对不上，新文本由 sync 增量补嵌，旧文本随整理裁掉。
 * 和 /recall.md 的索引分开放，互不影响。
 */
class StoryVectorStore(
    context: Context,
    private val memoryRepository: MemoryRepository,
    private val embedder: OnnxEmbedder,
    private val appScope: AppScope,
) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    @Serializable
    private data class IndexFile(
        val v: Int = 1,
        val backend: String = BACKEND,
        val dim: Int = OnnxEmbedder.EMBED_DIM,
        val items: Map<String, String> = emptyMap(),
    )

    private val caches = HashMap<String, Map<String, FloatArray>>()

    // 正在后台补嵌的库：同时只排一个，免得连续几轮检索都往队列里塞同一个库
    private val scheduled = HashSet<String>()

    private fun indexFile(memoryId: String): File {
        val safe = memoryId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return File(File(appContext.filesDir, DIR_NAME), "$safe.json")
    }

    private fun fp(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(text.trim().toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun load(memoryId: String): Map<String, FloatArray> {
        synchronized(caches) { caches[memoryId]?.let { return it } }
        val file = indexFile(memoryId)
        val items = if (file.isFile) {
            try {
                val parsed = json.decodeFromString(IndexFile.serializer(), file.readText())
                parsed.items.mapNotNull { (key, b64) ->
                    decodeVec(b64)?.let { key to it }
                }.toMap()
            } catch (e: Exception) {
                Log.w(TAG, "parse story vector index failed: ${file.name}", e)
                emptyMap()
            }
        } else {
            emptyMap()
        }
        synchronized(caches) { caches[memoryId] = items }
        return items
    }

    private fun decodeVec(b64: String): FloatArray? = try {
        val bytes = Base64.getDecoder().decode(b64)
        if (bytes.size % 4 != 0 || bytes.isEmpty()) null
        else {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            FloatArray(buf.remaining()) { buf.get() }
        }
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun encodeVec(vec: FloatArray): String {
        val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vec) buf.putFloat(v)
        return Base64.getEncoder().encodeToString(buf.array())
    }

    /**
     * 查询向量和每条候选段落文本的余弦，与 [texts] 对齐；NaN 表示该段还没有向量。
     * 嵌入器没就绪返回 null（本轮走词法）。
     */
    suspend fun cosines(memoryId: String, query: String, texts: List<String>): DoubleArray? =
        withContext(Dispatchers.IO) {
            if (!embedder.isReady) {
                // 模型没就绪：后台准备，好了顺带把缺的向量补上；本轮先按没有向量走
                scheduleSync(memoryId)
                return@withContext null
            }
            val qv = embedder.embedQuery(query) ?: return@withContext null
            val index = load(memoryId)
            // 索引为空或某段还没向量：本轮按无向量放行，后台补嵌一次，下一轮用上
            var missing = index.isEmpty()
            val out = DoubleArray(texts.size) { i ->
                val vec = index[fp(texts[i])]
                if (vec == null || vec.size != qv.size) {
                    missing = true
                    Double.NaN
                } else {
                    var dot = 0.0
                    for (j in qv.indices) dot += qv[j] * vec[j]
                    dot
                }
            }
            if (missing) scheduleSync(memoryId)
            out
        }

    /** 后台补准备并补嵌一次（幂等）；同一个库同时只排一个任务，失败不影响本轮检索 */
    private fun scheduleSync(memoryId: String) {
        synchronized(scheduled) { if (!scheduled.add(memoryId)) return }
        appScope.launch {
            try {
                if (embedder.prepare()) syncAfterConsolidation(memoryId)
            } finally {
                synchronized(scheduled) { scheduled.remove(memoryId) }
            }
        }
    }

    /** 把当前全部原文段落同步进索引：缺的补嵌，多余的裁掉，原子落盘。失败不影响调用方。 */
    suspend fun sync(memoryId: String, texts: List<String>) {
        if (texts.isEmpty()) return
        if (!embedder.isReady) return
        mutex.withLock {
            withContext(Dispatchers.IO) {
                try {
                    val index = load(memoryId).toMutableMap()
                    val currentFps = HashSet<String>(texts.size * 2)
                    val missing = LinkedHashMap<String, String>()
                    for (text in texts) {
                        val key = fp(text)
                        currentFps.add(key)
                        if (!index.containsKey(key)) missing[key] = text
                    }
                    if (missing.isNotEmpty()) {
                        val vecs = embedder.embedBatch(missing.values.toList())
                        if (vecs == null) {
                            Log.w(TAG, "sync story vectors: embed failed")
                            return@withContext
                        }
                        for ((i, key) in missing.keys.withIndex()) index[key] = vecs[i]
                    }
                    val pruned = HashMap<String, FloatArray>(currentFps.size)
                    for (key in currentFps) index[key]?.let { pruned[key] = it }
                    val file = indexFile(memoryId)
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.writeText(
                        json.encodeToString(
                            IndexFile.serializer(),
                            IndexFile(items = pruned.mapValues { encodeVec(it.value) }),
                        )
                    )
                    if (file.exists()) file.delete()
                    if (!tmp.renameTo(file)) {
                        Log.w(TAG, "rename failed: $file")
                        tmp.delete()
                        return@withContext
                    }
                    synchronized(caches) { caches[memoryId] = pruned }
                } catch (e: Exception) {
                    Log.w(TAG, "sync story vectors failed", e)
                }
            }
        }
    }

    /** 剧情整理写完新梗概后调用：按当前所有块重新对齐段落并补嵌 */
    suspend fun syncAfterConsolidation(memoryId: String) {
        val passages = memoryRepository.getFiles(memoryId).allStoryPassages()
        if (passages.isEmpty()) return
        sync(memoryId, passages.map { it.text })
    }

    companion object {
        const val TAG = "StoryVectorStore"
        const val DIR_NAME = "story_vec"
        const val BACKEND = "bge-small-zh-v1.5/int8/cls"
    }
}
