package com.openminis.app.provider.thinking

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * [T-bing-translate] Translates a thinking block through **Bing**, the way the
 * official DeepSeek client does — no chat model, no token cost, and no extra
 * round-trip on the user's own provider.
 *
 * Uses the same web endpoint bing.com/translator itself calls:
 *   GET  /translator            -> scrape IG, IID and params_AbusePreventionHelper
 *   POST /ttranslatev3          -> { fromLang, to, text, token, key }
 *
 * The scrape is not an API contract, so every failure path returns null and the
 * caller keeps showing the original text. Results are cached per text+target;
 * a page token is reused across calls for a while and refreshed on rejection.
 */
object BingTranslator {

    private const val TAG = "BingTranslator"
    private const val BASE = "https://www.bing.com"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val CACHE_SIZE = 64
    private val cache = object : LinkedHashMap<String, String>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) =
            size > CACHE_SIZE
    }

    /** Cached translation for this exact text, if any. */
    fun cached(text: String, target: String): String? =
        synchronized(cache) { cache["$target\u0000$text"] }

    /** "zh-Hans" / "en" … the Bing language code for the device locale. */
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

        val result = withContext(Dispatchers.IO) {
            withTimeoutOrNull(30_000) { runCatching { fetch(text, target) }.getOrNull() }
        } ?: return null

        if (result.isNotBlank()) synchronized(cache) { cache["$target\u0000$text"] = result }
        return result.ifBlank { null }
    }

    private fun fetch(text: String, target: String): String? {
        val page = client.newCall(
            Request.Builder()
                .url("$BASE/translator")
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .build()
        ).execute()

        return page.use { resp ->
            if (!resp.isSuccessful) return null
            val html = resp.body?.string().orEmpty()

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

            val body = FormBody.Builder()
                .add("fromLang", "auto-detect")
                .add("to", target)
                .add("text", text)
                .add("token", token)
                .add("key", key)
                .build()

            val url = "$BASE/ttranslatev3?isVertical=1&IG=$ig&IID=$iid.${System.currentTimeMillis()}"
            client.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Referer", "$BASE/translator")
                    .header("Origin", BASE)
                    .post(body)
                    .build()
            ).execute().use { r ->
                val json = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    Log.w(TAG, "ttranslatev3 ${r.code}")
                    return null
                }
                // [{"translations":[{"text":"…"}]}]
                Regex("\"translations\":\\[\\{\"text\":\"(.*?)\"\\}").find(json)
                    ?.groupValues?.get(1)
                    ?.replace("\\\"", "\"")
                    ?.replace("\\n", "\n")
            }
        }
    }
}
