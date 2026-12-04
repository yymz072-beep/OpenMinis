package com.openminis.app.provider.cchaha

import android.content.Context
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMError
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.LLMUsage
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.provider.LLMProvider
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.sandbox.KernelBootstrap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.toList
import org.json.JSONObject

/**
 * [T-cchaha-kernel] Drives a chat turn through the bundled cc-haha agent kernel
 * instead of an HTTP model endpoint.
 *
 * ## Why a provider, and not a second agent loop
 *
 * `ChatViewModel` already owns everything around a turn: history, persistence,
 * tool cards, stop, retry, the prompt queue, auto-compaction, usage meters.
 * That state machine is ~20k lines and has no clean seam to fork at. But the
 * only thing it asks of a backend is [LLMProvider] — so the kernel is
 * implemented *as* one and the whole surrounding machinery is reused unchanged.
 *
 * ## What the kernel does with the turn
 *
 * The kernel is a complete agent: it runs its own multi-step loop with its own
 * tools (Bash / Read / Write / Edit / Glob / Grep / Task / TodoWrite / …), and
 * its Bash *is* this device's sandbox. So this provider does NOT surface
 * `tool_use` blocks as Minis tool calls — that would execute every tool twice
 * and mismatch ids. Instead the kernel's intermediate steps are rendered as
 * plain text progress lines in the transcript, and the turn ends with the
 * kernel's final answer.
 *
 * ## Session continuity
 *
 * Minis sends the full history every turn, but the kernel keeps its own. Only
 * the newest user message is forwarded, with `--continue` so the kernel resumes
 * the session it built for this chat's workspace directory. Minis' workspace is
 * per-session, so the mapping is 1:1. A retried or edited turn therefore leaves
 * the kernel's history one step ahead — accepted for v1.
 */
class CchahaKernelProvider(
    private val context: Context,
    override var model: LLMModel,
    private val sessionId: String,
    /** Minis session whose `/var/minis/workspace` bind the kernel works in. */
    private val workspaceSessionId: String = sessionId,
) : LLMProvider {

    override val name: String = "cc-haha"

    override val defaultMaxOutputTokens: Int get() = 64_000

    /** Ordered blocks: the kernel's wire format is genuinely sequential. */
    override val streamTextIsMonolithic: Boolean get() = false

    override fun clampThinkingLevel(level: ThinkingLevel): ThinkingLevel = level

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse {
        val chunks = streamMessageClamped(
            messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel,
        ).toList()

        val text = StringBuilder()
        var stop: String? = null
        var usage: LLMUsage? = null
        for (chunk in chunks) {
            when (chunk) {
                is LLMStreamChunk.Text -> text.append(chunk.text)
                is LLMStreamChunk.Usage -> usage = chunk.usage
                is LLMStreamChunk.Finished -> stop = chunk.stopReason
                else -> {}
            }
        }
        return LLMResponse(text = text.toString(), stopReason = stop ?: "end_turn", usage = usage)
    }

    override fun streamMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = channelFlow {
        val prompt = messages.lastOrNull { it.role == LLMMessage.Role.USER }?.content?.trim()
        if (prompt.isNullOrEmpty()) {
            throw LLMError.TransientError("cc-haha: no user message to forward")
        }

        if (!KernelBootstrap.isInstalled(context)) {
            // First run after install: unpack in-line so the very first message
            // works instead of failing while the background job is still going.
            send(LLMStreamChunk.Text("正在准备 cc-haha 内核（首次运行，约 1–2 分钟）…\n\n"))
            val ok = KernelBootstrap.ensureInstalled(context)
            if (!ok) {
                throw LLMError.TransientError(
                    "cc-haha 内核解压失败：${KernelBootstrap.lastError ?: "unknown"}"
                )
            }
        }

        send(LLMStreamChunk.Started)

        // Minis' own system prompt carries SOUL, memory and the device context.
        // Hand it to the kernel as an append so the [CC] turn keeps the same
        // persona and recall instead of starting from a bare Claude prompt.
        val promptFile = systemPrompt
            ?.takeIf { it.isNotBlank() }
            ?.let { writeSystemPromptFile(it) }

        val command = buildCommand(prompt, promptFile)
        val text = StringBuilder()

        val result = try {
            ExecutionCoordinator.execute(
                sessionId = sessionId,
                command = command,
                timeout = KernelSettings.timeoutMinutes(context) * 60_000L,
                fsSessionId = workspaceSessionId,
                lineCallback = { line ->
                    // Runs on the executor's IO thread; channelFlow.send is safe
                    // there and applies back-pressure to the child's stdout.
                    val events = KernelEventParser.parse(line)
                    for (ev in events) {
                        when (ev) {
                            is KernelEvent.AssistantText -> {
                                text.append(ev.text)
                                trySend(LLMStreamChunk.Text(ev.text))
                            }
                            is KernelEvent.Progress -> {
                                text.append(ev.markdown)
                                trySend(LLMStreamChunk.Text(ev.markdown))
                            }
                            is KernelEvent.Thinking -> {
                                trySend(LLMStreamChunk.ThinkingDelta(ev.text))
                            }
                            is KernelEvent.Usage -> trySend(LLMStreamChunk.Usage(ev.usage))
                            is KernelEvent.Failure -> {
                                trySend(LLMStreamChunk.Text("\n\n⚠️ ${ev.message}\n"))
                            }
                            KernelEvent.Done -> {}
                        }
                    }
                },
            )
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            throw LLMError.TransientError("cc-haha 内核启动失败：${t.message}")
        }

        if (result.exitCode != 0 && text.isEmpty()) {
            throw LLMError.TransientError(
                "cc-haha 内核退出码 ${result.exitCode}\n" +
                    result.output.takeLast(800).trim()
            )
        }
        if (result.exitCode != 0) {
            // Partial turn: the kernel produced output but did not finish
            // cleanly (timeout = 124, or a tool blew up at the end). Keep the
            // transcript and say so rather than passing it off as complete.
            send(
                LLMStreamChunk.Text(
                    "\n\n⚠️ 内核未正常结束（退出码 ${result.exitCode}）" +
                        if (result.exitCode == 124) "：超过 ${KernelSettings.timeoutMinutes(context)} 分钟超时。" else "。"
                )
            )
        }

        send(LLMStreamChunk.Finished(stopReason = "end_turn"))
    }

    /**
     * `cchaha --continue '<prompt>'` in the chat's workspace.
     *
     * `--continue` rather than a fresh session: the kernel keeps one session per
     * workspace directory, and each Minis chat has its own workspace, so this
     * resumes exactly this conversation. On the first turn there is nothing to
     * resume and the launcher starts one.
     */
    private fun buildCommand(prompt: String, promptFile: String?): String {
        val dist = KernelBootstrap.distDir(context)
        val guestDist = guestPath(dist.absolutePath)
        val quoted = "'" + prompt.replace("'", "'\\''") + "'"
        val append = promptFile?.let { " --append-prompt-file '$it'" } ?: ""
        val timeoutSeconds = KernelSettings.timeoutMinutes(context) * 60
        return "cd /var/minis/workspace 2>/dev/null; " +
            "CC_HAHA_TIMEOUT=$timeoutSeconds " +
            "$guestDist/bin/cchaha --continue --raw$append $quoted"
    }

    /** Map a host path under filesDir/minis-global/shared onto its guest path. */
    private fun guestPath(hostPath: String): String =
        hostPath.replace(
            context.filesDir.absolutePath + "/minis-global/shared",
            "/var/minis/shared",
        )

    /**
     * Write the system prompt where the kernel can read it, inside the chat's
     * workspace so it lands on a bind mount the shell already has. Returns the
     * GUEST path (what the shell sees), not the host path.
     */
    private fun writeSystemPromptFile(systemPrompt: String): String? = try {
        val dir = KernelBootstrap.distDir(context).parentFile ?: return null
        val file = java.io.File(dir, "system-prompt.txt")
        file.parentFile?.mkdirs()
        file.writeText(systemPrompt)
        guestPath(file.absolutePath)
    } catch (t: Throwable) {
        android.util.Log.w("CchahaKernel", "cannot write system prompt: ${t.message}")
        null
    }

}

/** One thing the kernel said, reduced to what the transcript needs. */
sealed class KernelEvent {
    /** Final or intermediate assistant prose. */
    data class AssistantText(val text: String) : KernelEvent()

    /** A tool call / result, pre-rendered as a transcript line. */
    data class Progress(val markdown: String) : KernelEvent()

    /** The model's reasoning for this step. */
    data class Thinking(val text: String) : KernelEvent()

    data class Usage(val usage: LLMUsage) : KernelEvent()

    data class Failure(val message: String) : KernelEvent()

    data object Done : KernelEvent()
}

/**
 * Parses the kernel's `--output-format stream-json` lines.
 *
 * Shapes handled (one JSON object per line):
 *  - `{"type":"assistant","message":{"content":[{"type":"text"…}|{"type":"tool_use"…}]}}`
 *  - `{"type":"user","message":{"content":[{"type":"tool_result"…}]}}`
 *  - `{"type":"result", … "usage":{…}, "is_error":…}`
 *
 * Anything else (init, stream_event, control_response) is ignored: the kernel
 * emits a lot the transcript does not need.
 */
object KernelEventParser {

    private const val MAX_PROGRESS_CHARS = 220

    fun parse(line: String): List<KernelEvent> {
        val trimmed = line.trim()
        if (!trimmed.startsWith("{")) return emptyList()

        val obj = try {
            JSONObject(trimmed)
        } catch (_: Exception) {
            return emptyList()
        }

        return when (obj.optString("type")) {
            "assistant" -> parseAssistant(obj)
            "user" -> parseToolResults(obj)
            "result" -> parseResult(obj)
            else -> emptyList()
        }
    }

    private fun parseAssistant(obj: JSONObject): List<KernelEvent> {
        val message = obj.optJSONObject("message") ?: return emptyList()
        val content = message.optJSONArray("content") ?: return emptyList()
        val out = ArrayList<KernelEvent>(content.length())

        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> {
                    val text = block.optString("text")
                    if (text.isNotEmpty()) out.add(KernelEvent.AssistantText(text))
                }
                "thinking" -> {
                    // Emitted whole: this becomes a real thinking block in the
                    // chat, so the translation wrapper can see it and the fold
                    // UI can render it like any other reasoning.
                    val t = block.optString("thinking")
                    if (t.isNotEmpty()) out.add(KernelEvent.Thinking(t))
                }
                "tool_use" -> {
                    val name = block.optString("name", "tool")
                    val input = block.optJSONObject("input")
                    val hint = toolHint(input)
                    out.add(
                        KernelEvent.Progress(
                            "\n⚙️ **$name**${if (hint.isNotEmpty()) " — $hint" else ""}\n"
                        )
                    )
                }
            }
        }
        return out
    }

    private fun parseToolResults(obj: JSONObject): List<KernelEvent> {
        val message = obj.optJSONObject("message") ?: return emptyList()
        val content = message.optJSONArray("content") ?: return emptyList()
        val out = ArrayList<KernelEvent>(content.length())

        for (i in 0 until content.length()) {
            val block = content.optJSONObject(i) ?: continue
            if (block.optString("type") != "tool_result") continue

            val isError = block.optBoolean("is_error", false)
            val raw = block.opt("content")
            val text = when (raw) {
                is String -> raw
                is org.json.JSONArray -> buildString {
                    for (j in 0 until raw.length()) {
                        val part = raw.optJSONObject(j) ?: continue
                        if (part.optString("type") == "text") append(part.optString("text"))
                    }
                }
                else -> ""
            }
            // JSON answers (every Minis device CLI) start with "{" on its own
            // line, which as a preview says nothing. Collapse the whole body to
            // one line for those so the reader sees the actual payload.
            val body = text.trim()
            val preview = if (body.startsWith("{") || body.startsWith("[")) {
                oneLine(body, MAX_PROGRESS_CHARS)
            } else {
                body.lineSequence().firstOrNull { it.isNotBlank() }
                    ?.let { oneLine(it, MAX_PROGRESS_CHARS) }
            }
            val mark = if (isError) "✗" else "✓"
            out.add(
                KernelEvent.Progress(
                    if (preview.isNullOrBlank()) "　$mark\n" else "　$mark $preview\n"
                )
            )
        }
        return out
    }

    private fun parseResult(obj: JSONObject): List<KernelEvent> {
        val out = ArrayList<KernelEvent>(2)

        obj.optJSONObject("usage")?.let { u ->
            val inTok = u.optInt("input_tokens", 0)
            val outTok = u.optInt("output_tokens", 0)
            if (inTok > 0 || outTok > 0) {
                out.add(
                    KernelEvent.Usage(
                        LLMUsage(
                            inputTokens = inTok,
                            outputTokens = outTok,
                            latestContextTokens = inTok,
                        )
                    )
                )
            }
        }

        if (obj.optBoolean("is_error", false)) {
            val msg = obj.optString("result").ifEmpty { obj.optString("subtype", "kernel error") }
            out.add(KernelEvent.Failure(msg.take(400)))
        }
        out.add(KernelEvent.Done)
        return out
    }

    private fun toolHint(input: JSONObject?): String {
        if (input == null || input.length() == 0) return ""
        for (key in listOf("command", "file_path", "path", "pattern", "url", "query", "description")) {
            val v = input.optString(key)
            if (v.isNotEmpty()) return oneLine(v, 160)
        }
        // Device tools take their own argument names (section, kind, title,
        // start, …). Rather than enumerate them, show the whole argument object
        // — it is short by construction and tells the reader what was asked.
        return oneLine(input.toString(), 140)
    }

    private fun oneLine(s: String, max: Int): String {
        val flat = s.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= max) flat else flat.take(max) + "…"
    }
}
