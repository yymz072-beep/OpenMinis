package com.openminis.app.provider.cchaha

import android.content.Context

/**
 * [T-cchaha-kernel] The "drive chats through the cc-haha kernel" switch.
 *
 * Off by default: the kernel has its own tool set (Bash / Read / Write / …) and
 * no Minis device tools, so it is a different product experience, not a better
 * one. When on, every agent turn in every chat is routed through
 * [CchahaKernelProvider]; Minis' own loop still owns history, persistence, stop
 * and retry, but the model round-trip and tool execution happen inside the
 * kernel.
 */
object KernelSettings {

    private const val PREFS = "cchaha_kernel"
    private const val KEY_ENABLED = "agentKernel.enabled"
    private const val KEY_TIMEOUT_MIN = "agentKernel.timeoutMinutes"

    const val DEFAULT_ENABLED = false
    const val DEFAULT_TIMEOUT_MINUTES = 30
    val TIMEOUT_CHOICES = listOf(10, 30, 60, 120)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, DEFAULT_ENABLED)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun timeoutMinutes(context: Context): Int =
        prefs(context).getInt(KEY_TIMEOUT_MIN, DEFAULT_TIMEOUT_MINUTES)

    fun setTimeoutMinutes(context: Context, minutes: Int) {
        prefs(context).edit().putInt(KEY_TIMEOUT_MIN, minutes).apply()
    }
}
