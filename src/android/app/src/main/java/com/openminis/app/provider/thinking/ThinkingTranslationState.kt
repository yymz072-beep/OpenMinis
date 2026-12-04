package com.openminis.app.provider.thinking

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-bing-translate] Per-thinking-block translation, kept outside the chat
 * message model on purpose: a translation is a display preference, not history.
 * Keeping it here means scrolling, folding or re-entering a chat does not
 * re-hit the network, and nothing gets written into the conversation row.
 */
object ThinkingTranslationState {

    private val _byBlock = MutableStateFlow<Map<String, String>>(emptyMap())
    val byBlock: StateFlow<Map<String, String>> = _byBlock.asStateFlow()

    private val _busy = MutableStateFlow<Set<String>>(emptySet())
    val busy: StateFlow<Set<String>> = _busy.asStateFlow()

    fun get(blockId: String): String? = _byBlock.value[blockId]

    fun isBusy(blockId: String): Boolean = blockId in _busy.value

    fun put(blockId: String, text: String) {
        _byBlock.value = _byBlock.value + (blockId to text)
    }

    fun setBusy(blockId: String, busy: Boolean) {
        _busy.value = if (busy) _busy.value + blockId else _busy.value - blockId
    }

    fun clear() {
        _byBlock.value = emptyMap()
        _busy.value = emptySet()
    }
}
