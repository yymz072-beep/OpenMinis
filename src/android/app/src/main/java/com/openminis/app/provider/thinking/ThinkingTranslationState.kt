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

    // [T-thinking-show-state] "现在显示译文还是原文"必须跨重排保存。之前它是
    // remember(block.id) 的局部状态，LazyColumn 滚出屏幕把这个 item 回收后状态
    // 就没了——滑回来时按钮又变成"译文"，得再点一次。用户的理解完全正确：
    // 那不是重新翻译，是状态被丢了。
    private val _shown = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val shown: StateFlow<Map<String, Boolean>> = _shown.asStateFlow()

    fun isShown(blockId: String): Boolean = _shown.value[blockId] == true

    /** 用户（或自动切换）对这块已经做过一次选择；之后不再强行覆盖。 */
    fun hasChosen(blockId: String): Boolean = _shown.value.containsKey(blockId)

    fun setShown(blockId: String, shown: Boolean) {
        _shown.value = _shown.value + (blockId to shown)
    }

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
