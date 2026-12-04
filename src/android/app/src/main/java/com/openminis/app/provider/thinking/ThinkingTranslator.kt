package com.openminis.app.provider.thinking

import android.content.Context
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * [T-thinking-translate] Translates a model's reasoning ("thinking") into the
 * user's language, the way DeepSeek's own client does: the chain of thought is
 * generated in the model's working language (usually English) and shown
 * translated.
 *
 * Deliberately NOT streamed. Translating token-by-token would double the request
 * count and interleave two streams; instead the finished thinking block is
 * translated once, in the background, and swapped in when it lands. The user
 * reads the original while it streams, then gets the translation.
 *
 * Uses the chat's own provider/model with tools disabled and thinking off, so
 * no extra configuration and no second credential is needed.
 */
object ThinkingTranslator {

    private const val PREFS = "cc_thinking_translation"
    private const val KEY_ENABLED = "enabled"

    /** Small in-memory memo: the same block is often re-rendered (scroll, fold). */
    private const val CACHE_SIZE = 64

    private val cache = object : LinkedHashMap<String, String>(CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) =
            size > CACHE_SIZE
    }

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) synchronized(cache) { cache.clear() }
    }

    /** The user's language, e.g. "Simplified Chinese". */
    fun targetLanguage(context: Context): String {
        val tag = context.resources.configuration.locales
            ?.takeIf { it.size() > 0 }
            ?.get(0)
            ?.toLanguageTag()
            ?: Locale.getDefault().toLanguageTag()
        return when {
            tag.startsWith("zh-Hant") || tag.startsWith("zh-TW") || tag.startsWith("zh-HK") ->
                "Traditional Chinese"
            tag.startsWith("zh") -> "Simplified Chinese"
            else -> Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH)
                .ifBlank { "English" }
        }
    }

    /**
     * Translate [text] into [targetLanguage]. Returns null when translation is
     * unavailable (no provider, timeout, empty answer) — callers keep the
     * original in that case, so a failure is never worse than not translating.
     */
    suspend fun translate(
        provider: LLMProvider?,
        text: String,
        targetLanguage: String,
        timeoutMs: Long = 20_000,
    ): String? {
        if (provider == null || text.isBlank()) return null

        val key = "$targetLanguage\u0000$text"
        synchronized(cache) { cache[key] }?.let { return it }

        // Reasoning blocks are long; the prompt is mostly copied, so budget
        // roughly the same again plus headroom for a language that expands.
        val budget = (text.length / 2 + 512).coerceIn(512, 8_192)

        val prompt = buildString {
            append("Translate the following model reasoning into ")
            append(targetLanguage)
            append(".\n\nRules:\n")
            append("- Output ONLY the translation. No preamble, no quotes, no explanation.\n")
            append("- Preserve markdown structure, code, paths, identifiers, numbers and units exactly.\n")
            append("- Keep the author's hedging and uncertainty; do not tidy the logic.\n")
            append("- If a phrase is already in the target language, leave it as is.\n\n")
            append("---\n")
            append(text)
        }

        val answer = try {
            withTimeoutOrNull(timeoutMs) {
                provider.sendMessage(
                    messages = listOf(LLMMessage(LLMMessage.Role.USER, prompt)),
                    systemPrompt = null,
                    maxTokens = budget,
                    temperature = 0.0,
                    tools = emptyList(),
                    thinkingLevel = ThinkingLevel.OFF,
                ).text
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            android.util.Log.w("ThinkingTranslator", "translate failed: ${t.message}")
            null
        }

        val cleaned = answer?.trim()?.trim('"')?.trim()
        if (cleaned.isNullOrBlank()) return null

        synchronized(cache) { cache[key] = cleaned }
        return cleaned
    }

    /**
     * Render the finished thinking block with its translation appended.
     * Returning the original unchanged when there is nothing to say keeps this
     * one function usable as the "did anything change?" check too.
     */
    fun merge(original: String, translated: String?, label: String): String {
        if (translated.isNullOrBlank() || translated.trim() == original.trim()) return original
        return buildString {
            append(original.trimEnd())
            append("\n\n")
            append("**[")
            append(label)
            append("]**\n\n")
            append(translated)
        }
    }
}
