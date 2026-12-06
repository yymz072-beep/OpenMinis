package com.openminis.app.provider.thinking

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * [T-bing-translate] 译文缓存与分段，按 DeepSeek 官方客户端的做法：
 *
 *  - **分段**：思考不是等全部结束才翻。已完成的段落（空行分隔）一成形就翻，
 *    正在流式的那一段保留原文，等它结束再翻。
 *  - **持久化**：译文以"与服务商无关"的形式落盘（纯文本，key 是
 *    sha1(目标语言 + 原文)），刷新页面、重开会话都不用重新请求。
 *  - **内存**：一层 LRU 挡住重复的段落（流式时同一段会被查很多次）。
 */
object ThinkingTranslation {

    private const val TAG = "ThinkingTranslation"
    private const val MEM_CACHE = 256
    private const val DISK_CACHE = 2000
    private const val FILE_NAME = "thinking-translations.json"

    /** 短于这个长度的段落不值得发一次请求，直接显示原文。 */
    const val MIN_PARAGRAPH_CHARS = 24

    private val mem = object : LinkedHashMap<String, String>(MEM_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) =
            size > MEM_CACHE
    }

    private val disk = object : LinkedHashMap<String, String>(DISK_CACHE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) =
            size > DISK_CACHE
    }

    @Volatile private var diskLoaded = false
    @Volatile private var diskDirty = false

    private fun file(context: Context) =
        File(File(context.filesDir, "cache").apply { mkdirs() }, FILE_NAME)

    private fun key(target: String, text: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(target.toByteArray())
        md.update(0)
        md.update(text.toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    private fun loadDisk(context: Context) {
        if (diskLoaded) return
        diskLoaded = true
        runCatching {
            val f = file(context)
            if (!f.isFile) return@runCatching
            val obj = JSONObject(f.readText())
            for (k in obj.keys()) disk[k] = obj.optString(k)
        }.onFailure { Log.w(TAG, "cache load failed: ${it.message}") }
    }

    @Synchronized
    private fun persist(context: Context) {
        if (!diskDirty) return
        diskDirty = false
        runCatching {
            val obj = JSONObject()
            for ((k, v) in disk) obj.put(k, v)
            val f = file(context)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(obj.toString())
            tmp.renameTo(f)
        }.onFailure { Log.w(TAG, "cache persist failed: ${it.message}") }
    }

    fun cached(context: Context, target: String, text: String): String? {
        val k = key(target, text)
        synchronized(this) {
            mem[k]?.let { return it }
            loadDisk(context)
            disk[k]?.let { mem[k] = it; return it }
        }
        return null
    }

    fun put(context: Context, target: String, text: String, translated: String) {
        val k = key(target, text)
        synchronized(this) {
            mem[k] = translated
            disk[k] = translated
            diskDirty = true
        }
        persist(context)
    }

    /**
     * 按行攒成目标大小的块，分隔符跟着前一块走，join 回去和原文一模一样。
     *
     * [T-thinking-stream-chunks] 以前按"空行"分段，结果模型整段思考都不空行时
     * 整块只有 1 段，而流式期间最后一段永远不算写完——于是整块要等到思考结束
     * 才开始翻（用户看到的就是"思考中没反应"）。改成按行攒块后边写边翻，只有
     * 最后那个还没写完的块留原文。
     */
    fun split(text: String, target: Int = 600): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        val sb = StringBuilder()
        val lines = text.split("\n")
        for ((idx, line) in lines.withIndex()) {
            val piece = if (idx == lines.lastIndex) line else line + "\n"
            sb.append(piece)
            // 攒够目标大小、且停在换行处才切，避免把半行交给翻译
            if (sb.length >= target && piece.endsWith("\n")) {
                out.add(sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.isNotEmpty()) out.add(sb.toString())
        return out
    }

    /** 这一段是否已经写完（流式时最后一段不算）。 */
    fun isComplete(index: Int, count: Int, streaming: Boolean): Boolean =
        !streaming || index < count - 1
}
