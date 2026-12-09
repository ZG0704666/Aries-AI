/*
 * Aries AI - Android UI Automation Framework
 * Copyright (C) 2025-2026 ZG0704666
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */
package com.ai.phoneagent.core.executor

import com.ai.phoneagent.core.automation.DispatchResult
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import com.ai.phoneagent.AutomationOverlay
import com.ai.phoneagent.LaunchProxyActivity
import com.ai.phoneagent.PhoneAgentAccessibilityService
import com.ai.phoneagent.ShizukuBridge
import com.ai.phoneagent.VirtualDisplayController
import com.ai.phoneagent.R
import com.ai.phoneagent.core.agent.ParsedAgentAction
import com.ai.phoneagent.core.automation.ScreenSnapshot
import com.ai.phoneagent.core.config.AgentConfiguration
import com.ai.phoneagent.core.input.AppClipboardTransaction
import com.ai.phoneagent.core.security.SafetyPolicyStore
import com.ai.phoneagent.core.tools.AppPackageManager
import com.ai.phoneagent.core.utils.ActionUtils
import kotlinx.coroutines.delay

/**
 * 自动化动作执行器。
 *
 * 负责将解析后的 Agent 动作分发到具体执行通道，并按环境选择：
 * 1. 虚拟屏通道
 * 2. Shizuku 通道
 * 3. 无障碍服务通道
 */
class ActionExecutor(
        private val context: Context,
        private val config: AgentConfiguration = AgentConfiguration.DEFAULT,
        private val automationOverlay: AutomationOverlay,
        private val appPackageManager: AppPackageManager,
) {
    companion object {
        private const val TAG = "ActionExecutor"
    }

    private var sessionDisplay: Int? = null
    private var sessionGuard: (() -> Boolean)? = null
    private var sessionPackage: String? = null
    private var sessionRejection: DispatchResult? = null

    internal suspend fun executeSession(
        action: ParsedAgentAction,
        service: PhoneAgentAccessibilityService?,
        snapshot: ScreenSnapshot?,
        width: Int,
        height: Int,
        displayId: Int,
        packageName: String?,
        guard: () -> Boolean,
        log: (String) -> Unit,
    ): DispatchResult {
        sessionDisplay = displayId
        sessionPackage = packageName
        sessionGuard = guard
        sessionRejection = null
        return try {
            if (execute(action, service, snapshot, snapshot?.text.orEmpty(), width, height, log)) {
                DispatchResult.DISPATCHED
            } else sessionRejection ?: DispatchResult.UNKNOWN
        } finally {
            sessionDisplay = null
            sessionPackage = null
            sessionGuard = null
        }
    }

    private fun mayDispatch(): Boolean {
        if (sessionGuard?.invoke() != false) return true
        sessionRejection = DispatchResult.STALE
        return false
    }

    private fun refuseSession(): Boolean {
        sessionRejection = DispatchResult.REFUSED
        return false
    }

    private suspend fun legacyDelay(ms: Long) {
        if (sessionDisplay == null) delay(ms)
    }

    private suspend fun legacyAwait(service: PhoneAgentAccessibilityService, baseline: Long, timeoutMs: Long) {
        if (sessionDisplay == null) service.awaitWindowEvent(baseline, timeoutMs)
    }

    private var shizukuAutoFocusConsumed = false

    private val editableFocusedNodeRegex =
            Regex("""<node[^>]*(editable="true"[^>]*focused="true"|focused="true"[^>]*editable="true")""")
    private val nodeTagRegex = Regex("""<node\b[^>]*>""")
    private val boundsAttrRegex = Regex("""\bbounds="([^"]+)"""")
    private val centerAttrRegex = Regex("""\bcenter="([^"]+)"""")
    private val classAttrRegex = Regex("""\bclass="([^"]+)"""")
    private val editableAttrRegex = Regex("""\beditable="true"""")

    // 执行通道相关辅助方法。

    /** 当前是否处于虚拟屏执行模式 */
    private fun isVirtualDisplayMode(): Boolean {
        sessionDisplay?.let { return it > 0 }
        return config.useBackgroundVirtualDisplay &&
                VirtualDisplayController.shouldUseVirtualDisplay &&
                VirtualDisplayController.isVirtualDisplayStarted()
    }

    /** 获取虚拟屏 displayId；若不可用返回 -1 */
    private fun getVirtualDisplayId(): Int {
        return sessionDisplay ?: VirtualDisplayController.getDisplayId() ?: -1
    }

    private fun shouldUseShizukuInteraction(): Boolean {
        return config.useShizukuInteraction && !isVirtualDisplayMode()
    }

    private fun isAsciiOnlyText(text: String): Boolean = text.all { it.code in 0..127 }

    private fun runShizukuTapCommand(
            x: Int,
            y: Int,
            onLog: (String) -> Unit
    ): Boolean {
        val direct = ShizukuBridge.execResult("input tap $x $y")
        if (direct.exitCode == 0) return true

        if (sessionDisplay != null) {
            onLog("Shizuku 点击结果未确认: exitCode=${direct.exitCode}")
            return false
        }
        val fallback = ShizukuBridge.execResult("input swipe $x $y $x $y 1")
        if (fallback.exitCode == 0) return true

        onLog("Shizuku 点击失败: exitCode=${direct.exitCode}/${fallback.exitCode}")
        return false
    }

    private fun runShizukuLongPressCommand(
            x: Int,
            y: Int,
            durationMs: Long,
            onLog: (String) -> Unit
    ): Boolean {
        val r = ShizukuBridge.execResult("input swipe $x $y $x $y ${durationMs.coerceAtLeast(1L)}")
        if (r.exitCode == 0) return true

        onLog("Shizuku 长按失败: exitCode=${r.exitCode}")
        return false
    }

        private fun runShizukuSwipeCommand(
            sx: Int,
            sy: Int,
            ex: Int,
            ey: Int,
            durationMs: Long,
            onLog: (String) -> Unit
    ): Boolean {
        val r = ShizukuBridge.execResult("input swipe $sx $sy $ex $ey ${durationMs.coerceAtLeast(1L)}")
        if (r.exitCode == 0) return true

        onLog("Shizuku 滑动失败: exitCode=${r.exitCode}")
        return false
    }

    private fun runShizukuKeyEventCommand(
            key: String,
            onLog: (String) -> Unit
    ): Boolean {
        val r = ShizukuBridge.execResult("input keyevent $key")
        if (r.exitCode == 0) return true

        onLog("Shizuku 按键事件($key)失败: exitCode=${r.exitCode}")
        return false
    }

    /** 预留：虚拟屏焦点准备逻辑。当前实现为 no-op。 */
    private fun ensureVdFocus() {
        // NO-OP
    }

    /**
     * 执行自动化动作前临时隐藏悬浮层，执行后恢复显示。
     * 避免悬浮层遮挡目标控件，影响点击、输入和滑动。
     */
    private suspend inline fun <T> withAutomationOverlayHidden(
            crossinline block: suspend () -> T
    ): T {
        automationOverlay.temporaryHide()
        return try {
            block()
        } finally {
            automationOverlay.restoreVisibility()
        }
    }

    private fun readField(fields: Map<String, String>, vararg keys: String): String? {
        for (key in keys) {
            val exact = fields[key]
            if (!exact.isNullOrBlank()) return exact

            val lower = fields[key.lowercase()]
            if (!lower.isNullOrBlank()) return lower
        }
        return null
    }

    internal fun resetSessionState() {
        shizukuAutoFocusConsumed = false
    }

    /** 执行单条解析动作，并路由到对应执行器。 */
    suspend fun execute(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            uiDump: String,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean = execute(action, service, null, uiDump, screenW, screenH, onLog)

    /** 安全策略适用的写入类动作。 */
    private val WRITE_ACTIONS = setOf(
            "type", "input", "text", "type_name", "tap", "click", "press",
            "longpress", "long_press", "doubletap", "double_tap", "swipe", "scroll",
            "clipboard", "notify",
    )

    /**
     * 确认回调（由 [com.ai.phoneagent.UiAutomationAgent] 绑定到 `Control.confirm`）。
     * 返回 true=用户确认；null/未绑定=不确认（安全侧拒绝）。
     */
    @Volatile var confirmHandler: (suspend (String) -> Boolean)? = null

    private suspend fun askConfirm(message: String): Boolean =
            confirmHandler?.invoke(message.take(config.confirmMessageMaxLength)) ?: false

    /**
     * 执行单条解析动作（带结构化屏幕快照，用于按 ID 寻址元素）。
     * [snapshot] 为 null 时退化为坐标/选择器路径。
     */
    suspend fun execute(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            snapshot: ScreenSnapshot?,
            uiDump: String,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        val rawName = action.actionName ?: return false
        val name = rawName.trim().trim('"', '\'', ' ').lowercase()
        val nameKey = name.replace(" ", "")

        val id = action.fields["id"]?.trim()?.toIntOrNull()

        // 安全策略（参考 phone.SafetyGate）：写入类操作对黑名单应用直接阻断；confirm 应用请求用户确认。
        if (nameKey in WRITE_ACTIONS) {
            val policy = SafetyPolicyStore.current
            val currentPkg = if (sessionDisplay != null) sessionPackage else service?.currentAppPackage()?.takeIf { it.isNotBlank() }
            if (currentPkg != null && policy.isBlocked(currentPkg)) {
                onLog("安全策略: 目标应用被策略限制（$currentPkg）")
                return refuseSession()
            }
            if (currentPkg != null && policy.needsConfirm(currentPkg) &&
                    !askConfirm("在 $currentPkg 执行「${nameKey}」需要确认，是否继续？")
            ) {
                onLog("安全策略: 目标应用需要确认，未确认（$currentPkg）")
                return refuseSession()
            }
            // 危险操作关键词：命中时也请求确认（仍尊重 autoApprove 之外的显式确认回调）。
            val actionText = (action.actionName.orEmpty() + " " + action.fields.values.joinToString(" ")).trim()
            if (config.isDangerousKeyword(actionText) && !askConfirm("检测到危险操作关键词，是否继续执行「${nameKey}」？")) {
                onLog("安全策略: 危险操作关键词未确认")
                return refuseSession()
            }
        }

        if (!mayDispatch()) return false

        return when (nameKey) {
            "launch",
            "open_app",
            "start_app" -> executeLaunch(action, service, onLog)
            "back" -> executeBack(service, onLog)
            "home" -> executeHome(service, onLog)
            "wait",
            "sleep" -> executeWait(action, onLog)
            "type",
            "input",
            "text",
            "type_name" -> executeType(action, service, uiDump, screenW, screenH, onLog)
            "tap",
            "click",
            "press" ->
                if (id != null) executeTapById(id, snapshot, service, onLog)
                else executeTap(action, service, uiDump, screenW, screenH, onLog)
            "longpress",
            "long_press" -> executeLongPress(action, service, screenW, screenH, onLog)
            "doubletap",
            "double_tap" -> executeDoubleTap(action, service, screenW, screenH, onLog)
            "swipe",
            "scroll" -> executeSwipe(action, service, screenW, screenH, onLog)
            "take_over",
            "takeover" -> executeTakeOver(action, onLog)
            "clipboard" -> executeClipboard(action, onLog)
            "notify" -> executeNotify(action, onLog)
            "finish" -> true
            else -> false
        }
    }

    // 懒获取：构造期不触达 getSystemService，避免 JVM 单测里 mock Context 返回非 ClipboardManager 导致 ClassCastException。
    private val clipboardManager: android.content.ClipboardManager by lazy {
        context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
    }

    /** 剪贴板读写（参考 [phone.SystemActions] / reference clipboard 工具）。 */
    private fun executeClipboard(action: ParsedAgentAction, onLog: (String) -> Unit): Boolean {
        val setText = action.fields["set"]
        if (!setText.isNullOrBlank()) {
            clipboardManager.setPrimaryClip(android.content.ClipData.newPlainText("", setText))
            onLog("执行操作: 剪贴板写入(${setText.take(20)})")
            return true
        }
        val wantGet = action.fields["get"]?.trim()
        if (wantGet != null && wantGet.isNotBlank() && !action.fields.containsKey("set")) {
            val clip = clipboardManager.primaryClip
            val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0)?.text?.toString().orEmpty() else ""
            onLog("执行操作: 剪贴板读取（${text.take(20)}）")
            return true
        }
        return false
    }

    /** 发送手机通知（参考 reference [phone.SystemActions] notify 工具）。 */
    private fun executeNotify(action: ParsedAgentAction, onLog: (String) -> Unit): Boolean {
        val title = action.fields["title"]?.trim().orEmpty()
        val text = action.fields["text"]?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return false
        val manager = context.getSystemService(android.content.Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
        val channelId = "aries_agent"
        if (manager.getNotificationChannel(channelId) == null) {
            manager.createNotificationChannel(
                    android.app.NotificationChannel(
                            channelId, context.getString(R.string.automation_notify_channel),
                            android.app.NotificationManager.IMPORTANCE_DEFAULT
                    )
            )
        }
        val notification =
                android.app.Notification.Builder(context, channelId)
                        .setContentTitle(title.ifBlank { context.getString(R.string.automation_notify_title) })
                        .setContentText(text)
                        .setSmallIcon(R.drawable.ic_launcher_monochrome)
                        .setAutoCancel(true)
                        .build()
        manager.notify(System.currentTimeMillis().toInt(), notification)
        onLog("执行操作: 发送通知(${title.ifBlank { "—" }})")
        return true
    }

    /**
     * 按元素 ID 点击（参考 [a11y.MainScreenDriver.coordinateTarget] 的设计）。
     * 元素不存在/坐标缺失时返回 false，由上层触发动作修复。
     */
    private suspend fun executeTapById(
        id: Int,
        snapshot: ScreenSnapshot?,
        service: PhoneAgentAccessibilityService?,
        onLog: (String) -> Unit
    ): Boolean {
        val element = snapshot?.element(id) ?: return refuseSession()
        val bounds = element.bounds ?: return false
        val x = bounds.centerX().toFloat()
        val y = bounds.centerY().toFloat()
        onLog("[执行] 点击元素#$id（$x,$y）")
        return withAutomationOverlayHidden {
            // fingerprint 重校验：点击前再读一次，元素已变化则拒绝，由上层触发修复（非虚拟屏）。
            if (!isVirtualDisplayMode() && service != null) {
                val stillThere = service.getScreenSnapshot(
                        screenW = 0, screenH = 0, appLabel = null, previousKeys = null, background = false
                ).elements.count { it.fingerprint == element.fingerprint } == 1
                if (!stillThere) {
                    onLog("[执行] 元素#$id 已变化，fingerprint 重校验失败")
                    sessionRejection = DispatchResult.STALE
                    return@withAutomationOverlayHidden false
                }
            }
            if (!mayDispatch()) return@withAutomationOverlayHidden false
            when {
                isVirtualDisplayMode() -> {
                    ensureVdFocus()
                    val ok = VirtualDisplayController.injectTapBestEffort(getVirtualDisplayId(), x.toInt(), y.toInt())
                    if (ok) legacyDelay(config.tapAwaitWindowTimeoutMs)
                    ok
                }
                shouldUseShizukuInteraction() -> {
                    val ok = runShizukuTapCommand(x.toInt(), y.toInt(), onLog)
                    if (ok) legacyDelay(config.tapAwaitWindowTimeoutMs)
                    ok
                }
                service != null -> {
                    val ok = service.clickAwait(x, y)
                    legacyAwait(service, service.lastWindowEventTime(), config.tapAwaitWindowTimeoutMs
                    )
                    ok
                }
                else -> false
            }
        }
    }

    private suspend fun executeLaunch(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            onLog: (String) -> Unit
    ): Boolean {
        val rawTarget =
                action.fields["package"]
                        ?: action.fields["package_name"] ?: action.fields["pkg"]
                                ?: action.fields["app"] ?: action.fields["app_name"] ?: ""
        val t = rawTarget.trim().trim('"', '\'', ' ')
        if (t.isBlank()) return false

        val pm = service?.packageManager ?: context.packageManager
        val beforeTime = service?.lastWindowEventTime()

        fun isInstalled(pkgName: String): Boolean {
            return runCatching {
                        @Suppress("DEPRECATION") pm.getPackageInfo(pkgName, 0)
                        true
                    }
                    .getOrDefault(false)
        }

        fun buildLaunchIntent(pkgName: String): android.content.Intent? {
            val direct = pm.getLaunchIntentForPackage(pkgName)
            if (direct != null) return direct

            val query =
                    android.content.Intent(android.content.Intent.ACTION_MAIN)
                            .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            val ri =
                    runCatching { pm.queryIntentActivities(query, 0) }.getOrNull()?.firstOrNull {
                        it.activityInfo?.packageName == pkgName
                    }
                            ?: return null

            val ai = ri.activityInfo ?: return null
            return android.content.Intent(android.content.Intent.ACTION_MAIN)
                    .addCategory(android.content.Intent.CATEGORY_LAUNCHER)
                    .setClassName(ai.packageName, ai.name)
        }

        appPackageManager.initializeCache(context)
        val smartResolved = appPackageManager.resolvePackageName(t)

        val candidates =
                buildList {
                    if (smartResolved != null) {
                        add(smartResolved)
                    }
                    if (t.contains('.') && t.count { it == '.' } >= 1) {
                        add(t)
                    }
                    service?.let { appPackageManager.resolvePackageByLabel(it, t) }?.let { add(it) }
                }.distinct()

        val finalCandidates =
                if (candidates.isEmpty()) {
                    val allApps = appPackageManager.getAllInstalledApps()
                    allApps
                            .filter { (_, appName) ->
                                appName.contains(t, ignoreCase = true) ||
                                        t.contains(appName, ignoreCase = true) ||
                                        isWordBoundaryMatch(t, appName)
                            }
                            .map { it.first }
                            .take(3)
                } else {
                    candidates
                }

        var pkgName = finalCandidates.firstOrNull().orEmpty().ifBlank { t }
        var intent: android.content.Intent? = null

        for (candidate in finalCandidates) {
            if (candidate.contains('.') && !isInstalled(candidate)) continue
            val i = buildLaunchIntent(candidate)
            if (i != null) {
                pkgName = candidate
                intent = i
                break
            }
        }

        onLog("执行操作: launch($pkgName)")
        if (intent == null) {
            onLog("启动失败: 未找到可启动入口 $pkgName (候选: ${candidates.joinToString()})")
            return false
        }

        // 安全策略：启动的目标应用也需过 deny/confirm（不只是当前前台应用）。
        if (pkgName.isNotBlank()) {
            val policy = SafetyPolicyStore.current
            if (policy.isBlocked(pkgName)) {
                onLog("安全策略: 启动目标被策略限制（$pkgName）")
                return refuseSession()
            }
            if (policy.needsConfirm(pkgName) && !askConfirm("启动 $pkgName 需要确认，是否继续？")) {
                onLog("安全策略: 启动目标需要确认，未确认（$pkgName）")
                return refuseSession()
            }
        }

        if (!mayDispatch()) return false

        intent.addFlags(
                android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                        android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        )

        return try {
            if (isVirtualDisplayMode()) {
                val displayId = getVirtualDisplayId()
                onLog("在虚拟屏启动: displayId=$displayId")
                val launched = launchIntentOnVirtualDisplay(pkgName, intent, displayId, onLog)
                if (!launched) {
                    return false
                }
                legacyDelay(config.launchActionDelayMs)
            } else {
                LaunchProxyActivity.launch(context, intent)
            }

            beforeTime?.let { t ->
                service?.let { legacyAwait(it, t, config.appLaunchWaitTimeoutMs) }
            }
            true
        } catch (e: Exception) {
            onLog("启动异常: ${e.message.orEmpty()}")
            false
        }
    }

    private fun launchIntentOnVirtualDisplay(
            packageName: String,
            intent: Intent,
            displayId: Int,
            onLog: (String) -> Unit
    ): Boolean {
        if (displayId <= 0) {
            onLog("虚拟屏启动失败：displayId 无效")
            return false
        }
        if (!ShizukuBridge.isShizukuAvailable()) {
            onLog("虚拟屏启动失败：Shizuku 不可用")
            return false
        }

        val component = intent.component
        val activityArgs =
                mutableListOf(
                        "-a",
                        "android.intent.action.MAIN",
                        "-c",
                        "android.intent.category.LAUNCHER"
                )
        if (component != null) {
            activityArgs += listOf("-n", "${component.packageName}/${component.className}")
        } else {
            activityArgs += listOf("-p", packageName)
        }

        val candidates =
                listOf(
                        listOf(
                                "cmd",
                                "activity",
                                "start-activity",
                                "--user",
                                "0",
                                "--display",
                                displayId.toString(),
                                "--windowingMode",
                                "1"
                        ) + activityArgs,
                        listOf(
                                "cmd",
                                "activity",
                                "start-activity",
                                "--user",
                                "0",
                                "--display",
                                displayId.toString()
                        ) + activityArgs,
                        listOf(
                                "am",
                                "start",
                                "--user",
                                "0",
                                "--display",
                                displayId.toString()
                        ) + activityArgs,
                        listOf("am", "start", "--display", displayId.toString()) + activityArgs
                )

        for (args in if (sessionDisplay != null) candidates.take(1) else candidates) {
            if (!mayDispatch()) return false
            val result = ShizukuBridge.execResultArgs(args)
            if (result.exitCode == 0) return true
        }
        onLog("虚拟屏启动失败：Shizuku --display 启动未成功，已阻止主屏跳板兜底")
        return false
    }

    private fun isWordBoundaryMatch(query: String, text: String): Boolean {
        val queryWords = query.lowercase().split(Regex("[\\s_\\-]")).filter { it.length >= 2 }
        val textWords = text.lowercase().split(Regex("[\\s_\\-]"))

        return queryWords.all { word ->
            textWords.any { textWord -> textWord.contains(word) || word.contains(textWord) }
        } &&
                textWords.any { textWord ->
                    queryWords.any { word ->
                        textWord.startsWith(word) || word.startsWith(textWord)
                    }
                }
    }

    private suspend fun executeBack(
            service: PhoneAgentAccessibilityService?,
            onLog: (String) -> Unit
    ): Boolean {
        onLog("执行操作: 返回")
        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            if (!VirtualDisplayController.injectBackBestEffort(getVirtualDisplayId())) return false
            legacyDelay(config.backAwaitWindowTimeoutMs)
            return true
        }

        if (shouldUseShizukuInteraction()) {
            val ok = runShizukuKeyEventCommand("KEYCODE_BACK", onLog)
            if (ok) legacyDelay(config.backAwaitWindowTimeoutMs)
            return ok
        }

        if (service != null) {
            val beforeTime = service.lastWindowEventTime()
            val performed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            legacyAwait(service, beforeTime, config.backAwaitWindowTimeoutMs)
            return performed
        }

        onLog("无法执行返回：无可用执行通道")
        return false
    }

    private suspend fun executeHome(
            service: PhoneAgentAccessibilityService?,
            onLog: (String) -> Unit
    ): Boolean {
        onLog("执行操作: 回到主页")
        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            if (!VirtualDisplayController.injectHomeBestEffort(getVirtualDisplayId())) return false
            legacyDelay(config.homeAwaitWindowTimeoutMs)
            return true
        }

        if (shouldUseShizukuInteraction()) {
            val ok = runShizukuKeyEventCommand("KEYCODE_HOME", onLog)
            if (ok) legacyDelay(config.homeAwaitWindowTimeoutMs)
            return ok
        }

        if (service != null) {
            val beforeTime = service.lastWindowEventTime()
            val performed = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
            legacyAwait(service, beforeTime, config.homeAwaitWindowTimeoutMs)
            return performed
        }

        onLog("无法执行回到主页：无可用执行通道")
        return false
    }

    /** 处理 take_over：提示需要人工接管，当前返回 false 交给上层处理。 */
    private fun executeTakeOver(action: ParsedAgentAction, onLog: (String) -> Unit): Boolean {
        val message = action.fields["message"].orEmpty().ifBlank { "User assistance required" }
        onLog("需要接管: $message")
        return false
    }

    private suspend fun executeWait(action: ParsedAgentAction, onLog: (String) -> Unit): Boolean {
        val raw = action.fields["duration"].orEmpty().trim()
        val d =
                when {
                    raw.endsWith("ms", ignoreCase = true) -> raw.dropLast(2).trim().toLongOrNull()
                    raw.endsWith("s", ignoreCase = true) ->
                            raw.dropLast(1).trim().toLongOrNull()?.times(1000)
                    raw.contains("second", ignoreCase = true) ->
                            Regex("""(\d+)""")
                                    .find(raw)
                                    ?.groupValues
                                    ?.getOrNull(1)
                                    ?.toLongOrNull()
                                    ?.times(1000)
                    else -> {
                        val plain = raw.toLongOrNull()
                        when {
                            plain == null -> null
                            // 默认模型常输出 duration="3" 表示 3 秒；这里做秒级兜底。
                            plain in 1L..60L -> plain * 1000L
                            else -> plain
                        }
                    }
                }
                        ?: 600L

        onLog("执行操作: wait(${d}ms)")
        delay(d.coerceAtLeast(0L))
        return true
    }

        private suspend fun executeType(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            uiDump: String,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        if (ActionUtils.looksSensitive(uiDump, config.sensitiveKeywords)) {
            onLog("检测到敏感内容，已跳过输入操作")
            return false
        }

        val inputText = readField(action.fields, "text").orEmpty()
        if (sessionDisplay != null) {
            val display = sessionDisplay ?: return false
            if (service?.hasAutomationInputFocus(display) != true) return refuseSession()
            if (!mayDispatch()) return false
            return service.setAutomationFocusedText(display, inputText)
        }
        val isAsciiInput = isAsciiOnlyText(inputText)
        val resourceId = readField(action.fields, "resourceId", "resource_id", "resourceid")
        val contentDesc = readField(action.fields, "contentDesc", "content_desc", "contentdesc")
        val className = readField(action.fields, "className", "class_name", "classname")
        val elementText =
                readField(
                        action.fields,
                        "elementText",
                        "element_text",
                        "elementtext",
                        "targetText",
                        "target_text",
                        "targettext"
                )
        val index = action.fields["index"]?.trim()?.toIntOrNull() ?: 0

        val element =
                ActionUtils.parsePoint(action.fields["element"])
                        ?: ActionUtils.parsePoint(action.fields["point"])
        val hasExplicitTapTarget = element != null
        if (element != null) {
            val (x, y) = ActionUtils.parsePointToScreen(element, screenW, screenH)
            onLog("输入前点击坐标: (${element.first},${element.second})")
            if (isVirtualDisplayMode()) {
                ensureVdFocus()
                VirtualDisplayController.injectTapBestEffort(
                        getVirtualDisplayId(),
                        x.toInt(),
                        y.toInt()
                )
            } else if (service != null) {
                val clicked = service.clickAwait(x, y)
                if (!clicked) {
                    onLog("无障碍点击失败")
                    return false
                } else {
                    delay(300)
                }
            } else if (shouldUseShizukuInteraction()) {
                val clicked = runShizukuTapCommand(x.toInt(), y.toInt(), onLog)
                if (!clicked) {
                    onLog("Shizuku 点击失败")
                    return false
                }
            } else {
                onLog("输入前点击失败：无可用执行通道")
                return false
            }
            delay(300)
        }

        onLog("执行操作: 输入(${inputText.take(config.logInputTextTruncateLength)})")

        if (isVirtualDisplayMode()) {
            if (!hasExplicitTapTarget) {
                prepareVirtualDisplayInputFocusIfNeeded(uiDump, onLog)
            }
            ensureVdFocus()
            val displayId = getVirtualDisplayId()
            var ok = injectTextOnVirtualDisplay(displayId, inputText, onLog)
            if (!ok) {
                onLog("虚拟屏输入首轮失败，重试一次注入")
                delay(180)
                ok = injectTextOnVirtualDisplay(displayId, inputText, onLog)
            }
            if (!ok && service != null) {
                onLog("虚拟屏输入失败，尝试无障碍输入兜底")
                ok =
                        if (resourceId != null || contentDesc != null || className != null || elementText != null) {
                            service.setTextOnElement(
                                    text = inputText,
                                    resourceId = resourceId,
                                    elementText = elementText,
                                    contentDesc = contentDesc,
                                    className = className,
                                    index = index
                            )
                        } else {
                            service.setTextOnFocused(inputText)
                        }
                if (!ok) {
                    val inputClicked = service.clickFirstEditableElement()
                    if (inputClicked) {
                        delay(260)
                        ok = service.setTextOnFocused(inputText)
                    }
                }
                legacyAwait(service, service.lastWindowEventTime(), config.typeAwaitWindowTimeoutMs
                )
            }
            if (!ok && !isAsciiInput) {
                onLog("虚拟屏中文输入失败：下一步不要再输出Type，请改为Tap键盘逐字输入")
            }
            if (!ok) {
                onLog("虚拟屏输入失败")
            }
            legacyDelay(config.typeAwaitWindowTimeoutMs)
            return ok
        }

        if (service != null) {
            if (shouldUseShizukuInteraction()) {
                onLog("Shizuku 模式：输入动作改走无障碍服务直输")
            } else {
                onLog("无障碍模式：仅使用无障碍服务直输")
            }
            var ok =
                    if (resourceId != null || contentDesc != null || className != null || elementText != null) {
                        service.setTextOnElement(
                                text = inputText,
                                resourceId = resourceId,
                                elementText = elementText,
                                contentDesc = contentDesc,
                                className = className,
                                index = index
                        )
                    } else {
                        service.setTextOnFocused(inputText)
                    }

            if (!ok) {
                onLog("无障碍直输校验失败，尝试重新聚焦输入框")
                onLog("输入失败，尝试聚焦输入框后重试")
                val inputClicked = service.clickFirstEditableElement()
                if (inputClicked) {
                    delay(300)
                    ok = service.setTextOnFocused(inputText)
                }
            }

            legacyAwait(service, service.lastWindowEventTime(), config.typeAwaitWindowTimeoutMs
            )
            if (!ok && !isAsciiInput) {
                onLog("Type中文失败：下一步不要再输出Type，请直接Tap软键盘上的目标字键")
            }
            return ok
        }

        if (!shouldUseShizukuInteraction() && service == null) {
            onLog("无法执行输入：无可用执行通道")
            return false
        }

        val shizukuOnly = shouldUseShizukuInteraction() && service == null

        if (shouldUseShizukuInteraction() && !isVirtualDisplayMode() && !hasExplicitTapTarget) {
            prepareShizukuInputFocusIfNeeded(uiDump, onLog)
        }

        val ok = injectTextOnVirtualDisplay(-1, inputText, onLog)
        if (!ok) {
            onLog("Shizuku 输入失败")
            return false
        }
        if (!verifyShizukuTypeResult(service, inputText, onLog)) {
            val fixedByClipboard =
                    setClipboardAndPaste(-1, inputText, onLog) &&
                            verifyShizukuTypeResult(service, inputText, onLog)
            if (!fixedByClipboard) {
                if (!isAsciiInput && shizukuOnly) {
                    onLog("Shizuku-only 中文输入失败：请让模型改为 Tap 软键盘逐字输入")
                    return false
                }
                val retried = runDirectInputText(-1, inputText)
                if (!retried) {
                    onLog("Shizuku 直输兜底失败（校验不一致）")
                    return false
                }
                if (!verifyShizukuTypeResult(service, inputText, onLog)) {
                    onLog("Shizuku 输入重试后校验失败")
                    return false
                }
            }
        }
        legacyDelay(config.typeAwaitWindowTimeoutMs)
        return true
    }

        private suspend fun executeTap(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            uiDump: String,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        if (ActionUtils.looksSensitive(uiDump, config.sensitiveKeywords)) {
            onLog("检测到敏感内容，已跳过点击操作")
            return false
        }

        val resourceId = readField(action.fields, "resourceId", "resource_id", "resourceid")
        val contentDesc = readField(action.fields, "contentDesc", "content_desc", "contentdesc")
        val className = readField(action.fields, "className", "class_name", "classname")
        val elementText =
                readField(
                        action.fields,
                        "elementText",
                        "element_text",
                        "elementtext",
                        "label"
                )
        val index = action.fields["index"]?.trim()?.toIntOrNull() ?: 0

        val selectorOk =
                if (!isVirtualDisplayMode() &&
                                !shouldUseShizukuInteraction() &&
                                service != null &&
                                (resourceId != null ||
                                        contentDesc != null ||
                                        className != null ||
                                        elementText != null)
                ) {
                    onLog("执行操作: 点击(selector)")
                    withAutomationOverlayHidden {
                        service.clickElement(
                                resourceId = resourceId,
                                text = elementText,
                                contentDesc = contentDesc,
                                className = className,
                                index = index
                        )
                    }
                } else {
                    false
                }

        if (selectorOk) {
            if (service != null) {
                legacyAwait(service, service.lastWindowEventTime(), config.tapAwaitWindowTimeoutMs
                )
            }
            return true
        }

        val element =
                ActionUtils.parsePoint(action.fields["element"])
                        ?: ActionUtils.parsePoint(action.fields["point"])
                                ?: ActionUtils.parsePoint(action.fields["pos"])
        val xRel = ActionUtils.parseCoordinate(action.fields["x"]) ?: element?.first ?: return false
        val yRel = ActionUtils.parseCoordinate(action.fields["y"]) ?: element?.second ?: return false

        val (x, y) = ActionUtils.parsePointToScreen(xRel to yRel, screenW, screenH)
        onLog("执行操作: 点击($xRel,$yRel)")

        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            if (!mayDispatch()) return false
            val dispatched = VirtualDisplayController.injectTapBestEffort(getVirtualDisplayId(), x.toInt(), y.toInt())
            if (dispatched) legacyDelay(config.tapAwaitWindowTimeoutMs)
            return dispatched
        }

        return withAutomationOverlayHidden {
            if (!mayDispatch()) return@withAutomationOverlayHidden false
            if (shouldUseShizukuInteraction()) {
                val ok = runShizukuTapCommand(x.toInt(), y.toInt(), onLog)
                if (!ok) {
                    onLog("Shizuku 点击失败")
                    return@withAutomationOverlayHidden false
                }
                legacyDelay(config.tapAwaitWindowTimeoutMs)
                return@withAutomationOverlayHidden true
            }

            if (service != null) {
                val clicked = service.clickAwait(x, y)
                legacyAwait(service, service.lastWindowEventTime(), config.tapAwaitWindowTimeoutMs
                )
                return@withAutomationOverlayHidden clicked
            }

            onLog("无法执行点击：无可用执行通道")
            false
        }
    }

        private suspend fun executeLongPress(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        val element = ActionUtils.parsePoint(action.fields["element"]) ?: return false
        val (x, y) = ActionUtils.parsePointToScreen(element, screenW, screenH)

        onLog("执行操作: 长按(${element.first},${element.second})")

        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            val displayId = getVirtualDisplayId()
            val dispatched = VirtualDisplayController.injectLongPressBestEffort(
                    displayId,
                    x.toInt(),
                    y.toInt(),
                    config.longPressDurationMs
            )
            legacyDelay(config.tapAwaitWindowTimeoutMs)
            return dispatched
        }

        val useShizuku = shouldUseShizukuInteraction()
        val ok = withAutomationOverlayHidden {
            if (!mayDispatch()) return@withAutomationOverlayHidden false
            if (useShizuku) {
                val r = runShizukuLongPressCommand(x.toInt(), y.toInt(), config.longPressDurationMs, onLog)
                if (!r) onLog("Shizuku 长按失败")
                if (r) legacyDelay(config.tapAwaitWindowTimeoutMs)
                return@withAutomationOverlayHidden r
            }

            if (service != null) {
                return@withAutomationOverlayHidden service.clickAwait(x, y, durationMs = config.longPressDurationMs)
            }

            onLog("无法执行长按：无可用执行通道")
            false
        }
        if (ok && !useShizuku && service != null) {
            legacyAwait(service, service.lastWindowEventTime(), config.tapAwaitWindowTimeoutMs
            )
        }
        return ok
    }

        private suspend fun executeDoubleTap(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        val element = ActionUtils.parsePoint(action.fields["element"]) ?: return false
        val (x, y) = ActionUtils.parsePointToScreen(element, screenW, screenH)

        onLog("执行操作: 双击(${element.first},${element.second})")

        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            val displayId = getVirtualDisplayId()
            if (!VirtualDisplayController.injectTapBestEffort(displayId, x.toInt(), y.toInt())) return false
            delay(config.doubleTapIntervalMs)
            if (!mayDispatch()) {
                sessionRejection = DispatchResult.UNKNOWN
                return false
            }
            return VirtualDisplayController.injectTapBestEffort(displayId, x.toInt(), y.toInt())
        }

        val useShizuku = shouldUseShizukuInteraction()
        val ok = withAutomationOverlayHidden {
            if (!mayDispatch()) return@withAutomationOverlayHidden false
            if (useShizuku) {
                var ok1 = runShizukuTapCommand(x.toInt(), y.toInt(), onLog)
                if (ok1) {
                    delay(config.doubleTapIntervalMs)
                    if (!mayDispatch()) {
                        sessionRejection = DispatchResult.UNKNOWN
                        return@withAutomationOverlayHidden false
                    }
                    ok1 = runShizukuTapCommand(x.toInt(), y.toInt(), onLog)
                } else {
                    onLog("Shizuku 双击首击失败")
                }
                return@withAutomationOverlayHidden ok1
            }

            if (service == null) {
                onLog("无法执行双击：无可用执行通道")
                return@withAutomationOverlayHidden false
            }

            if (!service.clickAwait(x, y, durationMs = config.clickDurationMs)) return@withAutomationOverlayHidden false
            delay(config.doubleTapIntervalMs)
            if (!mayDispatch()) {
                sessionRejection = DispatchResult.UNKNOWN
                return@withAutomationOverlayHidden false
            }
            service.clickAwait(x, y, durationMs = config.clickDurationMs)
        }
        if (ok && !useShizuku && service != null) {
            legacyAwait(service, service.lastWindowEventTime(), config.tapAwaitWindowTimeoutMs
            )
        }
        return ok
    }

    private suspend fun executeSwipe(
            action: ParsedAgentAction,
            service: PhoneAgentAccessibilityService?,
            screenW: Int,
            screenH: Int,
            onLog: (String) -> Unit
    ): Boolean {
        val start = ActionUtils.parsePoint(action.fields["start"])
        val end = ActionUtils.parsePoint(action.fields["end"])

        val sxRel = ActionUtils.parseCoordinate(action.fields["start_x"]) ?: start?.first ?: return false
        val syRel = ActionUtils.parseCoordinate(action.fields["start_y"]) ?: start?.second ?: return false
        val exRel = ActionUtils.parseCoordinate(action.fields["end_x"]) ?: end?.first ?: return false
        val eyRel = ActionUtils.parseCoordinate(action.fields["end_y"]) ?: end?.second ?: return false

        val durRaw = action.fields["duration"].orEmpty().trim()
        val dur =
                when {
                    durRaw.endsWith("ms", ignoreCase = true) ->
                            durRaw.dropLast(2).trim().toLongOrNull()
                    durRaw.endsWith("s", ignoreCase = true) ->
                            durRaw.dropLast(1).trim().toLongOrNull()?.times(1000)
                    else -> durRaw.toLongOrNull()
                }
                        ?: config.scrollDurationMs

        val (sx, sy) = ActionUtils.parsePointToScreen(sxRel to syRel, screenW, screenH)
        val (ex, ey) = ActionUtils.parsePointToScreen(exRel to eyRel, screenW, screenH)

        onLog("执行操作: 滑动($sxRel,$syRel -> $exRel,$eyRel, ${dur}ms)")

        if (isVirtualDisplayMode()) {
            ensureVdFocus()
            val dispatched = VirtualDisplayController.injectSwipeBestEffort(
                    getVirtualDisplayId(),
                    sx.toInt(),
                    sy.toInt(),
                    ex.toInt(),
                    ey.toInt(),
                    dur
            )
            legacyDelay(config.swipeAwaitWindowTimeoutMs)
            return dispatched
        }

        val useShizuku = shouldUseShizukuInteraction()
        val ok = withAutomationOverlayHidden {
            if (!mayDispatch()) return@withAutomationOverlayHidden false
            if (useShizuku) {
                val r = runShizukuSwipeCommand(
                        sx.toInt(),
                        sy.toInt(),
                        ex.toInt(),
                        ey.toInt(),
                        dur,
                        onLog
                )
                if (!r) {
                    onLog("Shizuku 滑动失败")
                    return@withAutomationOverlayHidden false
                }
                legacyDelay(config.swipeAwaitWindowTimeoutMs)
                return@withAutomationOverlayHidden true
            }

            if (service != null) {
                return@withAutomationOverlayHidden service.swipeAwait(sx, sy, ex, ey, dur)
            }

            onLog("无法执行滑动：无可用执行通道")
            false
        }
        if (ok && !useShizuku && service != null) {
            legacyAwait(service, service.lastWindowEventTime(), config.swipeAwaitWindowTimeoutMs
            )
        } else if (ok) {
            legacyDelay(config.swipeAwaitWindowTimeoutMs)
        }
        return ok
    }

    // 虚拟屏文本注入策略说明见下方方法注释。

    /**
     * 在虚拟屏场景注入文本。
     *
     * 策略：
     * 1. 先尝试“剪贴板写入 + 粘贴”。
     * 2. 失败后回退到 `input text` 直接输入。
     * 3. 若指定 displayId 注入失败，再回退前台输入兜底。
     */
    internal fun injectTextOnVirtualDisplay(
            displayId: Int,
            text: String,
            onLog: (String) -> Unit
    ): Boolean {
        if (text.isEmpty()) return false

        val hasDisplayId = displayId > 0
        val isAsciiOnly = text.all { it.code in 0..127 }
        logShizukuTypeStage(onLog, "mode", "start", if (hasDisplayId) "display=$displayId" else "foreground")

        if (hasDisplayId && isAsciiOnly && runDirectInputText(displayId, text)) {
            logShizukuTypeStage(onLog, "final", "ok", "via=display_direct_input")
            return true
        }

        logShizukuTypeStage(onLog, "mode", "clipboard_first", "policy=always")

        if (setClipboardAndPaste(displayId, text, onLog)) {
            logShizukuTypeStage(onLog, "final", "ok", "via=clipboard_paste")
            return true
        }
        logShizukuTypeStage(onLog, "clipboard_paste", "fail", "fallback=direct_input")

        if (runDirectInputText(if (hasDisplayId) displayId else -1, text)) {
            val via = if (isAsciiOnly) "direct_input" else "direct_input_fallback"
            logShizukuTypeStage(onLog, "final", "ok", "via=$via")
            return true
        }

        logShizukuTypeStage(onLog, "final", "fail", if (isAsciiOnly) "ascii_all_failed" else "non_ascii_all_failed")
        return false
    }

    private fun runDirectInputText(displayId: Int, text: String): Boolean {
        val encoded = text.replace(" ", "%s")
        val args =
                mutableListOf<String>().apply {
                    add("input")
                    if (displayId > 0) {
                        add("-d")
                        add(displayId.toString())
                    }
                    add("text")
                    add(encoded)
                }
        return ShizukuBridge.execResultArgs(args).exitCode == 0
    }

    /** 通过剪贴板事务写入文本，并触发粘贴。 */
    private fun setClipboardAndPaste(
            displayId: Int,
            text: String,
            onLog: (String) -> Unit
    ): Boolean {
        val tx = AppClipboardTransaction(context, automationOverlay)
        val result =
                tx.run(temporaryText = text) { verifyState ->
                    logShizukuTypeStage(onLog, "clipboard_tx", "start", "module=AppClipboardTransaction")

                    // 严格闸门：剪贴板必须校验匹配后才允许粘贴。
                    if (verifyState != AppClipboardTransaction.VerifyState.MATCHED) {
                        logShizukuTypeStage(
                                onLog,
                                "clipboard_set",
                                "fail",
                                "verify=${verifyState.name.lowercase()} strict=required"
                        )
                        return@run false
                    }

                    // 粘贴按键前等待剪贴板同步生效。
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {}

                    if (!triggerPaste(displayId)) {
                        logShizukuTypeStage(onLog, "paste", "fail")
                        return@run false
                    }
                    logShizukuTypeStage(onLog, "paste", "ok")

                    // 恢复用户剪贴板快照前等待粘贴提交完成。
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {}
                    true
                }

        val shouldFallbackToShizuku =
                !result.staged ||
                        result.verifyState != AppClipboardTransaction.VerifyState.MATCHED ||
                        !result.actionSucceeded
        if (shouldFallbackToShizuku) {
            logShizukuTypeStage(
                    onLog,
                    "clipboard_set",
                    "fail",
                    "verify=${result.verifyState.name.lowercase()}"
            )
            if (!result.restored) {
                logShizukuTypeStage(onLog, "clipboard_restore", "fail")
            }

            logShizukuTypeStage(
                    onLog,
                    "clipboard_tx",
                    "fallback",
                    "via=shizuku reason=${result.verifyState.name.lowercase()}"
            )
            if (setClipboardAndPasteViaShizuku(displayId, text, onLog)) {
                return true
            }
            return false
        }

        logShizukuTypeStage(
                onLog,
                "clipboard_set",
                "ok",
                "verify=${result.verifyState.name.lowercase()}"
        )
        if (!result.restored) {
            logShizukuTypeStage(onLog, "clipboard_restore", "fail")
        } else {
            logShizukuTypeStage(onLog, "clipboard_restore", "ok")
        }
        return result.actionSucceeded
    }

    private fun setClipboardAndPasteViaShizuku(
            displayId: Int,
            text: String,
            onLog: (String) -> Unit
    ): Boolean {
        val snapshot = readClipboardTextViaShizuku()
        if (snapshot == null) {
            logShizukuTypeStage(onLog, "clipboard_snapshot", "fail", "via=shizuku unreadable")
            return false
        }
        logShizukuTypeStage(onLog, "clipboard_snapshot", "ok", "via=shizuku")

        var shouldRestoreVerifyHighlight = false
        try {
            if (!forceSyncClipboardViaShizuku(text)) {
                logShizukuTypeStage(onLog, "clipboard_set", "fail", "via=shizuku write_failed")
                return false
            }

            when (val readBack = readClipboardTextViaShizuku()) {
                text -> {
                    logShizukuTypeStage(onLog, "clipboard_set", "ok", "via=shizuku verify=matched")
                    automationOverlay.setInputVerifyHighlight(true)
                    shouldRestoreVerifyHighlight = true
                }
                null -> {
                    logShizukuTypeStage(
                            onLog,
                            "clipboard_set",
                            "fail",
                            "via=shizuku verify=unreadable"
                    )
                    return false
                }
                else -> {
                    logShizukuTypeStage(
                            onLog,
                            "clipboard_set",
                            "fail",
                            "via=shizuku verify=mismatch"
                    )
                    return false
                }
            }

            // 粘贴按键前等待剪贴板同步生效。
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {}

            if (!triggerPaste(displayId)) {
                logShizukuTypeStage(onLog, "paste", "fail", "via=shizuku")
                return false
            }
            logShizukuTypeStage(onLog, "paste", "ok", "via=shizuku")

            // 恢复用户剪贴板快照前等待粘贴提交完成。
            try {
                Thread.sleep(200)
            } catch (_: InterruptedException) {}
            return true
        } finally {
            val restored = forceSyncClipboardViaShizuku(snapshot)
            logShizukuTypeStage(
                    onLog,
                    "clipboard_restore",
                    if (restored) "ok" else "fail",
                    "via=shizuku"
            )
            if (shouldRestoreVerifyHighlight) {
                automationOverlay.setInputVerifyHighlight(false)
            }
        }
    }

    private fun forceSyncClipboardViaShizuku(text: String): Boolean {
        val candidates =
                listOf(
                        listOf("cmd", "clipboard", "set", "text", text),
                        listOf("cmd", "clipboard", "set-text", text),
                        listOf(
                                "service",
                                "call",
                                "clipboard",
                                "2",
                                "i32",
                                "1",
                                "i64",
                                "0",
                                "s16",
                                "com.android.shell",
                                "s16",
                                text,
                                "i32",
                                "0",
                                "i32",
                                "0",
                        ),
                )
        for (args in candidates) {
            val r = ShizukuBridge.execResultArgs(args)
            if (r.exitCode == 0 && !containsClipboardCommandFailure(r)) return true
        }
        return false
    }

    private fun readClipboardTextViaShizuku(): String? {
        val candidates =
                listOf(
                        listOf("cmd", "clipboard", "get", "text"),
                        listOf("cmd", "clipboard", "get-text")
                )
        for (args in candidates) {
            val r = ShizukuBridge.execResultArgs(args)
            if (r.exitCode != 0) continue
            if (containsClipboardCommandFailure(r)) continue
            val raw = r.stdoutText().replace("\u0000", "")
            return raw.trimEnd('\r', '\n')
        }
        return null
    }

    private fun containsClipboardCommandFailure(result: ShizukuBridge.ExecResult): Boolean {
        val merged = (result.stdoutText() + "\n" + result.stderrText()).lowercase()
        return merged.contains("no shell command implementation") ||
                merged.contains("unknown command") ||
                merged.contains("securityexception") ||
                merged.contains("permission denial") ||
                merged.contains("not found")
    }

    private fun triggerPaste(displayId: Int): Boolean {
        if (displayId > 0) {
            VirtualDisplayController.injectPasteBestEffort(displayId)
            return true
        }

        val pasteKeyEvent =
                ShizukuBridge.execResultArgs(listOf("input", "keyevent", "KEYCODE_PASTE"))
        if (pasteKeyEvent.exitCode == 0) return true

        val pasteKeyCode = ShizukuBridge.execResultArgs(listOf("input", "keyevent", "279"))
        return pasteKeyCode.exitCode == 0
    }

    private suspend fun prepareShizukuInputFocusIfNeeded(
            uiDump: String,
            onLog: (String) -> Unit
    ) {
        if (config.shizukuAutoFocusFirstTypeOnly && shizukuAutoFocusConsumed) {
            logShizukuTypeStage(onLog, "focus_prep", "skipped_once")
            return
        }
        if (config.shizukuAutoFocusFirstTypeOnly) {
            shizukuAutoFocusConsumed = true
        }

        if (editableFocusedNodeRegex.containsMatchIn(uiDump)) {
            logShizukuTypeStage(onLog, "focus_prep", "skipped_focused")
            return
        }

        val center = findFirstEditableCenter(uiDump)
        if (center == null) {
            logShizukuTypeStage(onLog, "focus_prep", "miss", "editable_not_found")
            return
        }

        val (x, y) = center
        val tapped = runShizukuTapCommand(x, y, onLog)
        if (tapped) {
            logShizukuTypeStage(onLog, "focus_prep", "hit", "tap=[$x,$y]")
            delay(220)
        } else {
            logShizukuTypeStage(onLog, "focus_prep", "fail", "tap=[$x,$y]")
        }
    }

    private suspend fun prepareVirtualDisplayInputFocusIfNeeded(
            uiDump: String,
            onLog: (String) -> Unit
    ) {
        if (editableFocusedNodeRegex.containsMatchIn(uiDump)) {
            logShizukuTypeStage(onLog, "vd_focus_prep", "skipped_focused")
            return
        }

        val center = findFirstEditableCenter(uiDump)
        if (center == null) {
            logShizukuTypeStage(onLog, "vd_focus_prep", "miss", "editable_not_found")
            return
        }

        val displayId = getVirtualDisplayId()
        if (displayId <= 0) {
            logShizukuTypeStage(onLog, "vd_focus_prep", "fail", "display_missing")
            return
        }

        val (x, y) = center
        VirtualDisplayController.injectTapBestEffort(displayId, x, y)
        logShizukuTypeStage(onLog, "vd_focus_prep", "hit", "tap=[$x,$y]")
        delay(220)
    }

    private fun findFirstEditableCenter(uiDump: String): Pair<Int, Int>? {
        for (match in nodeTagRegex.findAll(uiDump)) {
            val nodeTag = match.value
            val className =
                    classAttrRegex.find(nodeTag)?.groupValues?.getOrNull(1).orEmpty()
            val editable =
                    editableAttrRegex.containsMatchIn(nodeTag) ||
                            className.contains("EditText", ignoreCase = true) ||
                            className.contains("AutoCompleteTextView", ignoreCase = true)
            if (!editable) continue

            val centerAttr = centerAttrRegex.find(nodeTag)?.groupValues?.getOrNull(1).orEmpty()
            parseCenterPoint(centerAttr)?.let { return it }

            val bounds = boundsAttrRegex.find(nodeTag)?.groupValues?.getOrNull(1).orEmpty()
            parseCenterFromBounds(bounds)?.let { return it }
        }
        return null
    }

    private fun parseCenterPoint(raw: String): Pair<Int, Int>? {
        val match = Regex("""\[(\d+),(\d+)]""").find(raw) ?: return null
        val x = match.groupValues[1].toIntOrNull() ?: return null
        val y = match.groupValues[2].toIntOrNull() ?: return null
        return x to y
    }

    private fun parseCenterFromBounds(bounds: String): Pair<Int, Int>? {
        val match = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""").find(bounds) ?: return null
        val l = match.groupValues[1].toIntOrNull() ?: return null
        val t = match.groupValues[2].toIntOrNull() ?: return null
        val r = match.groupValues[3].toIntOrNull() ?: return null
        val b = match.groupValues[4].toIntOrNull() ?: return null
        return ((l + r) / 2) to ((t + b) / 2)
    }

    private suspend fun verifyShizukuTypeResult(
            service: PhoneAgentAccessibilityService?,
            expected: String,
            onLog: (String) -> Unit,
            retries: Int = 6,
            intervalMs: Long = 90L
    ): Boolean {
        if (expected.isBlank()) return true
        val verifyResult = verifyFocusedInputText(service, expected, retries, intervalMs)
        return when (verifyResult) {
            true -> {
                logShizukuTypeStage(onLog, "verify", "ok")
                true
            }
            false -> {
                logShizukuTypeStage(onLog, "verify", "fail", "focused_text_mismatch")
                false
            }
            null -> {
                if (service == null) {
                    logShizukuTypeStage(onLog, "verify", "skip", "no_accessibility_service")
                    true
                } else {
                    // 服务存在但焦点文本不可读；按失败处理以触发回退路径。
                    logShizukuTypeStage(onLog, "verify", "fail", "focused_text_unreadable")
                    false
                }
            }
        }
    }

    private suspend fun verifyFocusedInputText(
            service: PhoneAgentAccessibilityService?,
            expected: String,
            retries: Int,
            intervalMs: Long
    ): Boolean? {
        val svc = service ?: return null
        val expectedNorm = normalizeTypeVerifyText(expected)
        if (expectedNorm.isEmpty()) return true

        var sawReadable = false
        repeat(retries) {
            val actual = svc.getFocusedInputText()
            if (actual != null) {
                sawReadable = true
                if (isTypeVerifyMatched(actual, expectedNorm)) return true
            }
            delay(intervalMs)
        }
        return if (sawReadable) false else null
    }

    private fun isTypeVerifyMatched(actualRaw: String, expectedNorm: String): Boolean {
        val actualNorm = normalizeTypeVerifyText(actualRaw)
        if (actualNorm == expectedNorm) return true
        if (actualNorm.contains(expectedNorm)) return true

        val actualNoWs = actualNorm.replace(Regex("""\s+"""), "")
        val expectedNoWs = expectedNorm.replace(Regex("""\s+"""), "")
        return expectedNoWs.isNotEmpty() && actualNoWs.contains(expectedNoWs)
    }

    private fun normalizeTypeVerifyText(value: String): String {
        return value.replace("\r\n", "\n").trim()
    }

    private fun logShizukuTypeStage(
            onLog: (String) -> Unit,
            stage: String,
            status: String,
            detail: String = ""
    ) {
        val suffix = if (detail.isBlank()) "" else " $detail"
        onLog("[Type][Shizuku] $stage=$status$suffix")
    }
}
