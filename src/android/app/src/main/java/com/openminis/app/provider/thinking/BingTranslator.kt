package com.openminis.app.provider.thinking

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * [T-bing-translate] 用 Bing 翻译思考块。
 *
 * 用的是 bing.com/translator 页面自己调的那个接口：
 *   GET  /translator      -> 抓 IG / IID / params_AbusePreventionHelper（约 450KB）
 *   POST /ttranslatev3    -> { fromLang, to, text, token, key }
 *
 * 慢在哪（实测）：GET 1.46s（页面 454KB）+ POST 0.79s，每个块都要 2.2s 左右。
 * 所以这里把 token 缓存起来（页面给的 token 有效期是分钟级），后续翻译只发一个
 * POST，约 0.8s。token 被拒时自动作废并重新抓一次。
 *
 * 请求走 OkHttp 的异步调用 + suspendCancellableCoroutine，取消时真正 cancel 掉
 * socket，而不是取消后还挂着等超时。
 */
object BingTranslator {

    private const val TAG = "BingTranslator"
    private const val BASE = "https://cn.bing.com"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    /** 页面 token 的复用窗口。页面自己给的有效期更长，取保守值。 */
    private const val SESSION_TTL_MS = 30 * 60 * 1000L

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class Session(
        val ig: String,
        val iid: String,
        val key: String,
        val token: String,
        val createdAt: Long,
    ) {
        fun fresh() = System.currentTimeMillis() - createdAt < SESSION_TTL_MS
    }

    @Volatile
    private var session: Session? = null

    private const val CACHE_SIZE = 64
    private val cache = object : LinkedHashMap<String, String>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) =
            size > CACHE_SIZE
    }

    fun cached(text: String, target: String): String? =
        synchronized(cache) { cache["$target\u0000$text"] }

    fun targetLanguage(context: Context): String {
        val tag = context.resources.configuration.locales
            ?.takeIf { it.size() > 0 }?.get(0)?.toLanguageTag()
            ?: Locale.getDefault().toLanguageTag()
        return when {
            tag.startsWith("zh-Hant") || tag.startsWith("zh-TW") || tag.startsWith("zh-HK") -> "zh-Hant"
            tag.startsWith("zh") -> "zh-Hans"
            else -> tag.substringBefore('-').ifBlank { "en" }
        }
    }

    suspend fun translate(text: String, target: String): String? {
        if (text.isBlank()) return null
        cached(text, target)?.let { return it }

        return withContext(Dispatchers.IO) {
            val result = withTimeoutOrNull(25_000) { run(text, target) }
            result?.takeIf { it.isNotBlank() }?.also { out ->
                synchronized(cache) { cache["$target\u0000$text"] = out }
            }
        }
    }

    private suspend fun run(text: String, target: String): String? {
        val existing = session?.takeIf { it.fresh() }
        if (existing != null) {
            post(existing, text, target)?.let { return it }
            // Token rejected (expired / rotated): drop it and refresh once.
            session = null
        }
        val fresh = newSession() ?: return null
        val out = post(fresh, text, target)
        if (out == null) session = null
        return out
    }

    private suspend fun newSession(): Session? {
        val html = httpGet("$BASE/translator") ?: return null

        val ig = Regex("IG:\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        val iid = Regex("data-iid=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
        val abuse = Regex("params_AbusePreventionHelper\\s*=\\s*\\[([^\\]]+)\\]")
            .find(html)?.groupValues?.get(1)
        if (ig == null || iid == null || abuse == null) {
            Log.w(TAG, "scrape failed ig=$ig iid=$iid abuse=${abuse != null}")
            return null
        }
        val parts = abuse.split(",")
        val key = parts.getOrNull(0)?.trim()?.trim('"') ?: return null
        val token = parts.getOrNull(1)?.trim()?.trim('"') ?: return null

        return Session(ig, iid, key, token, System.currentTimeMillis()).also {
            session = it
            Log.d(TAG, "new page token cached")
        }
    }

    private suspend fun post(s: Session, text: String, target: String): String? {
        val body = FormBody.Builder()
            .add("fromLang", "auto-detect")
            .add("to", target)
            .add("text", text)
            .add("token", s.token)
            .add("key", s.key)
            .build()

        val url = "$BASE/ttranslatev3?isVertical=1&IG=${s.ig}&IID=${s.iid}.${System.currentTimeMillis()}"
        val json = httpPost(url, body) ?: return null

        // [{"translations":[{"text":"…","to":"zh-Hans","transliteration":{…}}]}]
        //
        // Parsed as JSON, not with a regex. A regex that looks for `"text":"…"}`
        // cannot tell the sentence from the transliteration block that follows
        // it, so it swallowed `,"to":"zh-Hans","transliteration":{"text":"Méiyǒu…`
        // straight into the transcript (reported as "翻译多了一段话").
        return try {
            val arr = org.json.JSONArray(json)
            val first = arr.optJSONObject(0) ?: return null
            val translations = first.optJSONArray("translations") ?: return null
            val item = translations.optJSONObject(0) ?: return null
            item.optString("text").takeIf { it.isNotBlank() }
        } catch (t: Throwable) {
            Log.w(TAG, "response is not JSON: ${json.take(120)}")
            null
        }
    }

    // ── HTTP: cancellable, so "停止翻译" really stops the socket ────────────

    private suspend fun httpGet(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .build()
        return execute(request)
    }

    private suspend fun httpPost(url: String, body: FormBody): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", "$BASE/translator")
            .header("Origin", BASE)
            .post(body)
            .build()
        return execute(request)
    }

    private suspend fun execute(request: Request): String? =
        suspendCancellableCoroutine<String?> { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        if (!r.isSuccessful) {
                            Log.w(TAG, "${request.url.encodedPath} -> ${r.code}")
                            if (cont.isActive) cont.resume(null)
                            return
                        }
                        val text = runCatching { r.body?.string() }.getOrNull()
                        if (cont.isActive) cont.resume(text)
                    }
                }
            })
        }
}
