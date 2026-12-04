package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.openminis.app.R
import com.openminis.app.tools.AgentToolSwitch

/**
 * [T-tools-granular-switches] Settings › Agent Runtime › Tools — port of iOS
 * `ToolsSettingsView`.
 *
 * One switch per optional capability. The switches gate the tool SCHEMA, so a
 * disabled tool is not merely refused at call time — the model never sees it
 * and cannot plan around it. The remaining tools (shell, files, memory) are
 * core to the agent and deliberately have no switch.
 *
 * The title stays "Tools" in English to sit alongside Skills and Memory in the
 * Agent Runtime section; locales whose bare "tools" reads as hardware render
 * it as "available tools" instead.
 */
@Composable
fun AgentToolsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var browserEnabled by remember {
        mutableStateOf(AgentToolSwitch.BROWSER.isEnabled(context))
    }
    var userAskEnabled by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.isEnabled(context))
    }
    var userAskTimeout by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.timeoutMinutes(context))
    }
    var userAskNotify by remember {
        mutableStateOf(com.openminis.app.agent.userask.UserAskSettings.notifyInBackground(context))
    }
    var showWaitPicker by remember { mutableStateOf(false) }
    var kernelEnabled by remember {
        mutableStateOf(com.openminis.app.provider.cchaha.KernelSettings.isEnabled(context))
    }
    var thinkingTranslate by remember {
        mutableStateOf(com.openminis.app.provider.thinking.ThinkingTranslator.isEnabled(context))
    }

    SettingsScaffold(title = stringResource(R.string.settings_agent_tools), onBack = onBack) {
        SettingsSection(footer = stringResource(R.string.agent_tools_browser_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.agent_tools_browser),
                checked = browserEnabled,
                onCheckedChange = {
                    browserEnabled = it
                    AgentToolSwitch.BROWSER.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-port-user-ask] user_ask: on/off plus how long a question waits
        // (iOS ToolsSettingsView.userAskSections), and whether a question asked
        // while the app is away is posted as a notification.
        SettingsSection(footer = stringResource(R.string.user_ask_setting_footer)) {
            SettingsSwitchRow(
                title = stringResource(R.string.user_ask_setting_title),
                checked = userAskEnabled,
                onCheckedChange = {
                    userAskEnabled = it
                    com.openminis.app.agent.userask.UserAskSettings.setEnabled(context, it)
                },
                showDivider = userAskEnabled,
            )
            if (userAskEnabled) {
                SettingsValueRow(
                    title = stringResource(R.string.user_ask_setting_wait),
                    value = userAskWaitLabel(userAskTimeout),
                    onClick = { showWaitPicker = true },
                    showDivider = true,
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.user_ask_setting_notify),
                    checked = userAskNotify,
                    onCheckedChange = {
                        userAskNotify = it
                        com.openminis.app.agent.userask.UserAskSettings.setNotifyInBackground(context, it)
                    },
                    showDivider = false,
                )
            }
        }
        if (showWaitPicker) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showWaitPicker = false },
                title = { androidx.compose.material3.Text(stringResource(R.string.user_ask_setting_wait)) },
                text = {
                    androidx.compose.foundation.layout.Column {
                        for (m in com.openminis.app.agent.userask.UserAskSettingsSpec.TIMEOUT_CHOICES) {
                            SettingsChoiceRow(
                                title = userAskWaitLabel(m),
                                selected = m == userAskTimeout,
                                onSelect = {
                                    userAskTimeout = m
                                    com.openminis.app.agent.userask.UserAskSettings.setTimeoutMinutes(context, m)
                                    showWaitPicker = false
                                },
                                showDivider = false,
                            )
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    androidx.compose.material3.TextButton(onClick = { showWaitPicker = false }) {
                        androidx.compose.material3.Text(stringResource(R.string.user_ask_cancel))
                    }
                },
            )
        }
        // [T-cchaha-kernel] Drive chats through the bundled cc-haha kernel.
        // The kernel is a full [CC] agent (its own Bash / Read / Write / Edit /
        // Glob / Grep / Task / TodoWrite loop) running against this device's
        // sandbox. Turn it on to get [CC]-style autonomous runs, plan mode and
        // CLAUDE.md project behaviour; turn it off to get Minis' own loop, with
        // its device tools (calendar, photos, browser, memory) and skills.
        // Either way history, persistence, stop and retry are Minis'.
        SettingsSection(
            footer = "开启后，每一轮对话都由 APK 内置的 cc-haha 内核驱动：它自带 Bash / 读写 / 检索 / " +
                "子代理 / 计划模式等 [CC] 工具，在自己的多轮循环里执行，最终只把结果交回。\n\n" +
                "代价：内核不认识 Minis 的设备工具（日历、相册、浏览器、记忆、技能），" +
                "这些能力在开启期间不可用。关闭即恢复。"
        ) {
            SettingsSwitchRow(
                title = "cc-haha 内核驱动对话",
                checked = kernelEnabled,
                onCheckedChange = {
                    kernelEnabled = it
                    com.openminis.app.provider.cchaha.KernelSettings.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-thinking-translate] Same idea as DeepSeek's client: the reasoning
        // streams in the model's working language (usually English) and the
        // finished block gets its translation appended. One extra request per
        // thinking block, made through the chat's own model after the block
        // ends — the stream itself is never delayed.
        SettingsSection(
            footer = "开启后，思考内容会在该思考块结束后自动追加一份译文（用你当前对话的模型翻译，" +
                "不走内核，也不额外收费）。原文保留在上面。流式输出期间不翻译，所以不影响响应速度。"
        ) {
            SettingsSwitchRow(
                title = "翻译思考过程",
                checked = thinkingTranslate,
                onCheckedChange = {
                    thinkingTranslate = it
                    com.openminis.app.provider.thinking.ThinkingTranslator.setEnabled(context, it)
                },
                showDivider = false,
            )
        }
        // [T-android-subagent-settings-parity] The agents switch is NOT here.
        //
        // It lives on Settings > Agents > Sub Agents, which is also where the
        // roster is configured — one place to look, and no second copy of the
        // switch to drift out of sync with it. Mirrors iOS, whose
        // ToolsSettingsView likewise only migrates the legacy key and shows no
        // agents row.
    }
}

/** "5 min", or "Indefinitely" for 0. */
@Composable
private fun userAskWaitLabel(minutes: Int): String =
    if (minutes == 0) stringResource(R.string.user_ask_setting_indefinitely)
    else stringResource(R.string.user_ask_setting_minutes, minutes)
