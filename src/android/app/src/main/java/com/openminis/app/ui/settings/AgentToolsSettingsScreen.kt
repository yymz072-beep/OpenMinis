package com.openminis.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.launch
import com.openminis.app.R
import com.openminis.app.notification.NotificationPermissionFlow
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
    var autoTranslate by remember {
        mutableStateOf(
            com.openminis.app.provider.thinking.ThinkingTranslationSettings
                .autoTranslate(context)
        )
    }
    // [PAR-261102-03] Whether the notify switch can do what it says. Looked at
    // again on every return, since system settings reports nothing back.
    val notifyScope = androidx.compose.runtime.rememberCoroutineScope()
    var notifyGranted by remember { mutableStateOf(NotificationPermissionFlow.isGranted(context)) }
    var notifyWaiting by remember { mutableStateOf(false) }
    val notifyHeld by com.openminis.app.notification.UserAskNotifier.heldForPermission.collectAsState()
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                notifyGranted = NotificationPermissionFlow.isGranted(context)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val waitForNotifyPermission: (suspend () -> Unit) -> Unit = { ask ->
        notifyWaiting = true
        notifyScope.launch {
            try {
                ask()
            } finally {
                notifyGranted = NotificationPermissionFlow.isGranted(context)
                notifyWaiting = false
            }
        }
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
                    subtitle = when {
                        !userAskNotify || notifyGranted -> null
                        notifyWaiting -> stringResource(R.string.user_ask_notify_waiting)
                        notifyHeld.isNotEmpty() -> stringResource(R.string.user_ask_notify_unsent)
                        else -> stringResource(R.string.user_ask_notify_no_permission)
                    },
                    checked = userAskNotify,
                    onCheckedChange = {
                        userAskNotify = it
                        com.openminis.app.agent.userask.UserAskSettings.setNotifyInBackground(context, it)
                        if (it && !notifyGranted && !notifyWaiting) {
                            waitForNotifyPermission { NotificationPermissionFlow.ensure(context) }
                        }
                    },
                    showDivider = userAskNotify && !notifyGranted && !notifyWaiting,
                )
                if (userAskNotify && !notifyGranted && !notifyWaiting) {
                    SettingsValueRow(
                        title = stringResource(R.string.user_ask_notify_open_settings),
                        value = "",
                        onClick = { waitForNotifyPermission { NotificationPermissionFlow.openSettings(context) } },
                        showDivider = false,
                    )
                }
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
        // [T-cc-only] No switch: this build has ONE engine.
        //
        // Minis' own loop is still compiled in — it is the chat shell (history,
        // persistence, tool rows, stop, retry, queue, compaction). What is gone
        // is the model request: every turn is handed to the kernel, which runs
        // its own multi-step loop (Bash / Read / Write / Edit / Glob / Grep /
        // Task / TodoWrite / plan mode) and returns the result.
        //
        // Device tools reach the kernel over MCP (32 of them), so a turn can
        // still read the calendar, open the browser or send a notification.
        SettingsSection(
            footer = "本构建只使用 cc-haha 内核，Minis 自己的 agent 循环不再执行模型请求。\n\n" +
                "内核自带 Bash / 读写 / 检索 / 子代理 / 计划模式 / TodoWrite，在自己的多轮循环里" +
                "把任务做完再交回结果。Minis 的设备能力（日历、相册、浏览器、通知、聊天历史、" +
                "定时任务等 32 个工具）通过 MCP 供给内核，记忆与 SOUL 通过系统提示注入。\n\n" +
                "仍然不同的地方：Minis 的技能目录内核不读取；工具调用显示为文字进度行而不是" +
                "可折叠卡片；每轮冷启动 3–5 秒。"
        ) {
            SettingsValueRow(
                title = "对话引擎",
                value = "cc-haha 内核",
                showDivider = false,
            )
        }
        // [T-bing-translate] 思考翻译：默认自动，翻译用 Bing，不经过模型。
        SettingsSection(
            footer = "思考块结束后自动翻一份译文并显示，原文随时可从块头的按钮切回。" +
                "翻译走 Bing 的公开页面接口，不消耗你自己的模型额度，也不经过对话引擎。"
        ) {
            SettingsSwitchRow(
                title = "自动翻译思考过程",
                checked = autoTranslate,
                onCheckedChange = {
                    autoTranslate = it
                    com.openminis.app.provider.thinking.ThinkingTranslationSettings
                        .setAutoTranslate(context, it)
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
