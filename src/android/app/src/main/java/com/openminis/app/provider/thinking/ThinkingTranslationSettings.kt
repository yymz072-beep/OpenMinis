package com.openminis.app.provider.thinking

import android.content.Context

/**
 * [T-bing-translate] 自动翻译的开关。
 *
 * 默认开启：思考块一结束就用 Bing 翻一份，翻完直接显示译文（原文随时可切回）。
 * 关掉后只能点思考块头上的「翻译」按钮手动翻。
 *
 * 之所以默认开：思考是模型在工作语言里写的，多数人读母语更快；而 Bing 这条路
 * 不花用户自己的模型额度，多翻几个块也没有成本。
 */
object ThinkingTranslationSettings {

    private const val PREFS = "cc_thinking_translation"
    private const val KEY_AUTO = "autoTranslate"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun autoTranslate(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO, true)

    fun setAutoTranslate(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO, enabled).apply()
    }
}
