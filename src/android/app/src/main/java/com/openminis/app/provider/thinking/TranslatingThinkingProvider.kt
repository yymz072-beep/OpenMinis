package com.openminis.app.provider.thinking

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * [T-thinking-translate] Wraps a provider so a finished thinking block gets its
 * translation appended to the same block, the way DeepSeek's client shows a
 * translated chain of thought.
 *
 * It sits in the provider layer on purpose: the agent loop, the thinking row,
 * persistence and the fold UI all keep working untouched, and the translation
 * arrives as one more `ThinkingDelta`, which the existing code already appends
 * to the block it belongs to.
 *
 * Timing: the original deltas are emitted as they arrive (no added latency),
 * the accumulated text is held, and the translation is emitted *before* the
 * first non-thinking chunk — i.e. exactly at the boundary where the thinking
 * block ends. A turn that thinks and then stops is flushed at end of stream.
 *
 * The translator callable is passed in rather than taken from [delegate]
 * because when the kernel provider is the delegate, calling it would spawn a
 * second kernel turn.
 */
class TranslatingThinkingProvider(
    private val delegate: LLMProvider,
    private val translate: suspend (String) -> String?,
    private val label: String = "译文",
) : LLMProvider {

    override val name: String get() = delegate.name
    override var model: LLMModel
        get() = delegate.model
        set(value) { delegate.model = value }

    override val defaultMaxOutputTokens: Int get() = delegate.defaultMaxOutputTokens
    override val streamTextIsMonolithic: Boolean get() = delegate.streamTextIsMonolithic

    override fun echoesReasoningContent(thinkingLevel: ThinkingLevel): Boolean =
        delegate.echoesReasoningContent(thinkingLevel)

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse = delegate.sendMessageClamped(
        messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
    )

    override fun streamMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = flow {
        var pending: StringBuilder? = null

        suspend fun flush() {
            val buf = pending ?: return
            pending = null
            val original = buf.toString()
            if (original.isBlank()) return
            val translated = try {
                translate(original)
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                null
            }
            if (!translated.isNullOrBlank() && translated.trim() != original.trim()) {
                emit(LLMStreamChunk.ThinkingDelta("\n\n**[$label]**\n\n$translated"))
            }
        }

        delegate.streamMessageClamped(
            messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
        ).collect { chunk ->
            if (chunk is LLMStreamChunk.ThinkingDelta) {
                val buf = pending ?: StringBuilder().also { pending = it }
                buf.append(chunk.text)
                emit(chunk)
            } else {
                flush()
                emit(chunk)
            }
        }
        flush()
    }
}
