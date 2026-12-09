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
package com.ai.phoneagent

import android.content.Context
import com.ai.phoneagent.core.agent.ParsedAgentAction
import com.ai.phoneagent.core.automation.AutomationDecision
import com.ai.phoneagent.core.automation.AutomationModel
import com.ai.phoneagent.core.automation.AndroidScreenDriver
import com.ai.phoneagent.core.automation.DispatchResult
import com.ai.phoneagent.core.automation.ScreenDriver
import com.ai.phoneagent.core.automation.ScreenMode
import com.ai.phoneagent.core.cache.ScreenshotManager
import com.ai.phoneagent.core.cache.ScreenshotOverlayGuard
import com.ai.phoneagent.core.config.AgentConfiguration
import com.ai.phoneagent.core.executor.ActionExecutor
import com.ai.phoneagent.core.parser.ActionParser
import com.ai.phoneagent.core.templates.PromptTemplates
import com.ai.phoneagent.core.tools.AppPackageManager
import com.ai.phoneagent.core.utils.ActionUtils
import com.ai.phoneagent.data.model.ChatContent
import com.ai.phoneagent.data.model.ContentPart
import com.ai.phoneagent.data.model.ImageUrl
import com.ai.phoneagent.net.AutoGlmClient
import com.ai.phoneagent.net.ChatRequestMessage
import com.ai.phoneagent.net.LocalMnnInferenceEngine
import com.ai.phoneagent.net.ModelScopeModelDownloader
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

private const val ENABLE_SHIZUKU_UI_TREE = false

/**
 * UiAutomationAgent - 重构后的主Agent
 *
 * 使用清晰的分层架构：
 * - 配置层：AgentConfiguration
 * - 解析层：ActionParser
 * - 执行层：ActionExecutor
 * - 缓存层：ScreenshotManager
 * - 模板层：PromptTemplates
 *
 * 职责：
 * 1. 协调各组件完成Agent流程
 * 2. 管理对话历史和上下文
 * 3. 处理模型调用和重试
 * 4. 管理任务状态和进度
 */
internal class UiAutomationAgent(
        private val appContext: Context,
        private val config: AgentConfiguration = AgentConfiguration.DEFAULT,
        private val automationOverlay: AutomationOverlay,
        private val appPackageManager: AppPackageManager,
        private val screenshotOverlayGuard: ScreenshotOverlayGuard,
        private val promptTemplates: PromptTemplates,
        private val localMnnInferenceEngine: LocalMnnInferenceEngine,
        private val modelScopeModelDownloader: ModelScopeModelDownloader,
        private val virtualScreenPreviewOverlay: VirtualScreenPreviewOverlay,
        private val modelOverride: AutomationModel? = null,
) {
    // 组件实例化
    private val actionParser = ActionParser()
    private val actionExecutor =
            ActionExecutor(appContext, config, automationOverlay, appPackageManager)

    private fun hasNonEmptyDesc(action: ParsedAgentAction): Boolean {
        val desc = action.fields["desc"] ?: action.fields["description"]
        return desc?.trim()?.isNotBlank() == true
    }

    private fun isValidDoAction(action: ParsedAgentAction, enforceDesc: Boolean): Boolean {
        return action.metadata == "do" && (!enforceDesc || hasNonEmptyDesc(action))
    }

    private fun resolveActionSubtitle(action: ParsedAgentAction): String {
        val actionName = action.actionName.orEmpty()
        val displayActionName = ActionUtils.getDisplayActionName(actionName, action.fields)
        val rawDesc = action.fields["desc"] ?: action.fields["description"] ?: action.fields["comment"]
        return (rawDesc?.trim().orEmpty().ifBlank { displayActionName }).take(config.subtitleMaxLength)
    }

    interface Control {
        fun onPauseAcknowledged(paused: Boolean) {}
        fun onStepStarted(step: Int) {}
        fun isPaused(): Boolean
        suspend fun confirm(message: String): Boolean
    }

    private object NoopControl : Control {
        override fun isPaused(): Boolean = false
        override suspend fun confirm(message: String): Boolean = false
    }


    data class AgentResult(
            val success: Boolean,
            val message: String,
            val steps: Int,
            /** 任务被自动终止（idle 超时等，参考 [phone.PhoneTasks]），AutomationViewModel 据此标为 TaskStatus.STOP。 */
            val stopped: Boolean = false,
            val modelReportedCompletion: Boolean = false,
    )

    /** 运行Agent执行任务 */
    suspend fun run(
            apiKey: String,
            baseUrl: String,
            model: String,
            useThirdPartyApi: Boolean = false,
            task: String,
            runId: String,
            startedAt: Long,
            useLocalModel: Boolean,
            service: PhoneAgentAccessibilityService?,
            control: Control = NoopControl,
            onLog: (String) -> Unit,
    ): AgentResult {
        val metrics = appContext.resources.displayMetrics
        val mode = when {
            config.useBackgroundVirtualDisplay -> ScreenMode.VIRTUAL
            config.useShizukuInteraction -> ScreenMode.SHIZUKU
            else -> ScreenMode.ACCESSIBILITY
        }
        if (mode != ScreenMode.ACCESSIBILITY && !ShizukuBridge.isShizukuAvailable()) {
            return AgentResult(false, "Shizuku 模式未授权，请先授权后重试", 0)
        }
        val driver = AndroidScreenDriver(
            appContext, service, mode, config, ScreenshotManager(config, screenshotOverlayGuard),
            actionExecutor, runId, startedAt, onLog,
        )
        try {
            if (!driver.prepare()) return AgentResult(false, "屏幕操作通道未就绪", 0)
            if (mode == ScreenMode.VIRTUAL) virtualScreenPreviewOverlay.show(service ?: appContext)
            return runAgentLoop(apiKey, baseUrl, model, useThirdPartyApi, task, driver, control, onLog,
                metrics.widthPixels, metrics.heightPixels, startedAt, useLocalModel)
        } finally {
            if (mode == ScreenMode.VIRTUAL) virtualScreenPreviewOverlay.hide()
            driver.close()
            onLog("[耗时] 任务 $runId 结束，累计 ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
        }
    }

    /** Agent 主循环（从 run 抽出以支持 try-finally 清理） */
    private suspend fun runAgentLoop(
            apiKey: String,
            baseUrl: String,
            model: String,
            useThirdPartyApi: Boolean,
            task: String,
            driver: ScreenDriver,
            control: Control,
            onLog: (String) -> Unit,
            screenW: Int,
            screenH: Int,
            startedAt: Long,
            useLocalModel: Boolean,
    ): AgentResult {
        if (useLocalModel && !modelScopeModelDownloader.isQwen35ModelReady(appContext)) {
            return AgentResult(false, "本地模型未就绪，请先在主界面下载模型", 0)
        }
        val modelRequests = java.util.concurrent.atomic.AtomicInteger()
        val uploadBytes = java.util.concurrent.atomic.AtomicLong()
        val requestAction = AutomationModel { messages ->
            val requestNumber = modelRequests.incrementAndGet()
            if (modelOverride != null) {
                modelOverride.request(messages)
            } else if (useLocalModel) {
                localMnnInferenceEngine.sendChatResult(appContext, messages).getOrThrow()
            } else {
                AutoGlmClient.requestAutomationAction(apiKey, baseUrl, model, messages, config) { reused, bytes ->
                    val total = uploadBytes.addAndGet(bytes)
                    onLog("[请求] 第 ${requestNumber} 次模型调用，复用连接=$reused，上传 ${bytes} 字节，累计 ${total} 字节")
                }
            }
        }
        // 构建初始消息
        val history = mutableListOf<ChatRequestMessage>()
        history +=
                ChatRequestMessage(
                        role = "system",
                        content =
                                promptTemplates.buildSystemPrompt(
                                        screenW = screenW,
                                        screenH = screenH,
                                        config = null,
                                        enforceDesc = useThirdPartyApi
                                ) + "\n若文字界面不足以定位目标，可以先返回 do(action=\"observe_image\", desc=\"读取当前屏幕截图\")。"
                )

        actionExecutor.confirmHandler = { msg -> control.confirm(msg) }
        var step = 0
        var previousResult = "尚未执行动作"
        var forceImage = false
        var staleAttempts = 0
        var firstExecutable = true
        val launchPackage = resolveExplicitLaunch(task)
        if (launchPackage != null) {
            val launch = ParsedAgentAction("do", "launch", mapOf("package" to launchPackage))
            val result = driver.execute(launch, null) { !control.isPaused() }
            previousResult = "快捷启动：${result.name}"
        }

        var lastActivityMs = android.os.SystemClock.elapsedRealtime()
        while (step < config.maxSteps) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // 从暂停恢复时不把暂停时长计入空闲。
            if (awaitIfPaused(control)) lastActivityMs = android.os.SystemClock.elapsedRealtime()
            // 任务空闲超时（参考 [phone.PhoneTasks] idle）
            if (config.idleTimeoutMs > 0 &&
                    android.os.SystemClock.elapsedRealtime() - lastActivityMs > config.idleTimeoutMs
            ) {
                onLog("任务自动终止：连续无操作超过${config.idleTimeoutMs / 1000}秒")
                automationOverlay.complete("任务已自动终止：连续无操作超过${config.idleTimeoutMs / 1000}秒", false)
                return AgentResult(false, "任务已自动终止：连续无操作超过${config.idleTimeoutMs / 1000}秒", step, stopped = true)
            }
            step++
            val decision = AutomationDecision(!useLocalModel, android.os.SystemClock::elapsedRealtime)
            control.onStepStarted(step)

            val observation = driver.observe(forceImage)
            forceImage = false
            val screenshot = observation.image
            val screenText = observation.snapshot?.text?.takeIf(String::isNotBlank) ?: "当前没有可读的界面树"
            val noReadableTarget = observation.target == null && screenshot == null && observation.snapshot == null
            if (noReadableTarget && !config.useBackgroundVirtualDisplay) {
                return AgentResult(false, "无法读取目标屏幕，请重新连接后重试", step)
            }
            val displayHint = if (noReadableTarget) "\n虚拟屏没有可验证的前台应用，请先启动任务所需应用。" else ""
            val userMsg = "任务：$task\n最近动作：$previousResult\n\n$screenText$displayHint"

            // 构建消息内容
            val userContent: ChatContent =
                    if (screenshot != null) {
                        ChatContent.Multimodal(
                                listOf(
                                        ContentPart.ImageUrlPart(
                                                ImageUrl(
                                                        "data:${screenshot.mimeType};base64,${screenshot.base64Png}"
                                                )
                                        ),
                                        ContentPart.TextPart(userMsg)
                                )
                        )
                    } else {
                        ChatContent.Text(userMsg)
                    }

            // 修剪历史
            trimHistory(history)

            // 添加用户消息
            history += ChatRequestMessage(role = "user", content = userContent)
            val observationUserIndex = history.lastIndex

            // 更新进度
            onLog("[Step $step] 请求模型…")
            automationOverlay.updateProgress(
                    step = step,
                    phaseInStep = 0.25f,
                    maxSteps = config.maxSteps,
                    subtitle = "请求模型"
            )

            automationOverlay.startThinking()

            // 调用模型
            val modelStartedAt = android.os.SystemClock.elapsedRealtime()
            val replyResult = try {
                decision.request { requestAction.request(history) }
            } finally {
                automationOverlay.stopThinking()
            }
            onLog("[耗时] 第 $step 轮模型请求 ${android.os.SystemClock.elapsedRealtime() - modelStartedAt}ms")

            val finalReply = replyResult.getOrNull()?.trim().orEmpty()

            // 模型调用失败
            if (finalReply.isBlank()) {
                val err = replyResult.exceptionOrNull()
                val msg = err?.message?.trim().orEmpty().ifBlank { "模型无回复或请求失败" }
                return AgentResult(false, "模型请求失败：${msg.take(320)}", step)
            }

            // 更新进度
            automationOverlay.updateProgress(
                    step = step,
                    phaseInStep = 0.55f,
                    maxSteps = config.maxSteps,
                    subtitle = "解析模型输出"
            )

            // 解析思考和回答
            val (thinking, answer) = actionParser.parseWithThinking(finalReply)
            if (!thinking.isNullOrBlank()) {
                onLog("[Step $step] 思考：$thinking")
                if (step == 1) {
                    val estimatedSteps = actionParser.parseEstimatedSteps(thinking)
                    if (estimatedSteps > 0) {
                        automationOverlay.updateEstimatedSteps(estimatedSteps)
                        onLog("[Step $step] 预估总步骤数：$estimatedSteps")
                    }
                }
            }
            onLog("[Step $step] 输出：${answer.take(config.logAnswerTruncateLength)}")

            // 添加助手消息到历史
            history += ChatRequestMessage(role = "assistant", content = finalReply)

            // 解析动作
            val action =
                    parseActionWithRepair(
                            decision = decision,
                            requestAction = requestAction,
                            enforceDesc = useThirdPartyApi,
                            history = history,
                            step = step,
                            answerText = answer,
                            onLog = onLog,
                    )

            // 检查是否完成
            if (action.metadata == "finish") {
                val msg = action.fields["message"].orEmpty().ifBlank { "已完成" }
                onLog("[执行] 模型报告完成，任务结果待独立核验，模型调用 ${modelRequests.get()} 次")
                return AgentResult(true, msg, step, modelReportedCompletion = true)
            }

            if (action.metadata != "do") {
                return AgentResult(
                        false,
                        "无法解析动作：${action.raw.take(config.logStepTruncateLength)}",
                        step
                )
            }

            if (firstExecutable) {
                firstExecutable = false
                onLog("[耗时] 首个可执行回复 ${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
            }

            // 更新进度
            automationOverlay.updateProgress(
                    step = step,
                    phaseInStep = 0.68f,
                    maxSteps = config.maxSteps,
                    subtitle = "准备执行"
            )

            val actionName = action.actionName.orEmpty().trim().lowercase()
            if (actionName in setOf("take_over", "takeover", "note", "call_api", "interact")) {
                return AgentResult(false, action.fields["message"].orEmpty().ifBlank { "需要用户接管" }, step)
            }
            if (actionName in setOf("observe_image", "screenshot")) {
                if (screenshot != null) return AgentResult(false, "已提供截图，请手动检查目标界面", step)
                forceImage = true
                previousResult = "模型请求读取截图"
                continue
            }
            val overlayActionText = resolveActionSubtitle(action)
            automationOverlay.updateProgress(step, 0.78f, config.maxSteps, overlayActionText)
            if (awaitIfPaused(control)) {
                previousResult = "暂停后已丢弃旧观察，请按新界面重新决策"
                continue
            }
            val result = driver.execute(action, observation) { !control.isPaused() }
            previousResult = "$overlayActionText ${result.name}"
            history[observationUserIndex] = ChatRequestMessage(role = "user", content = userMsg)
            when (result) {
                DispatchResult.DISPATCHED -> {
                    staleAttempts = 0
                    lastActivityMs = android.os.SystemClock.elapsedRealtime()
                }
                DispatchResult.STALE -> {
                    staleAttempts++
                    if (staleAttempts > 2) return AgentResult(false, "界面连续变化，需要用户接管", step)
                }
                DispatchResult.UNKNOWN -> {
                    val latest = driver.observe()
                    onLog("[执行] ${latest.snapshot?.screenId.orEmpty()} 已重新观察，操作是否完成仍未确认")
                    return AgentResult(false, "无法确认动作是否完成，请检查当前界面", step)
                }
                DispatchResult.REFUSED -> return AgentResult(false, "动作未获许可或目标不可用，请检查当前界面", step)
            }
        }

        return AgentResult(false, "达到最大步数限制（${config.maxSteps}）", config.maxSteps)
    } // end of run()

    private fun resolveExplicitLaunch(task: String): String? {
        val name = Regex("^(?:请)?(?:帮我)?(?:打开|启动|进入)\\s*([^\\s，。；,;]+)")
            .find(task.trim())?.groupValues?.get(1)
            ?: Regex("^(?:open|launch|start)\\s+([^\\s,;]+)", RegexOption.IGNORE_CASE)
                .find(task.trim())?.groupValues?.get(1)
            ?: return null
        appPackageManager.initializeCache(appContext)
        return appPackageManager.resolvePackageName(name)
    }

    private suspend fun parseActionWithRepair(
            decision: AutomationDecision,
            requestAction: AutomationModel,
            enforceDesc: Boolean,
            history: MutableList<ChatRequestMessage>,
            step: Int,
            answerText: String,
            onLog: (String) -> Unit,
    ): ParsedAgentAction {
        var action =
                actionParser.parse(ActionUtils.extractFirstActionSnippet(answerText) ?: answerText)

        if (action.metadata == "finish") {
            return action
        }
        if (isValidDoAction(action, enforceDesc)) {
            return action
        }
        if (enforceDesc && action.metadata == "do" && !hasNonEmptyDesc(action)) {
            onLog("[Step $step] 动作缺少 desc，尝试让模型补齐说明")
        }

        var attempt = 0
        while (attempt < config.maxParseRepairs &&
                !(action.metadata == "finish" || isValidDoAction(action, enforceDesc)) && decision.claimRepair()) {
            attempt++
            onLog("[Step $step] 输出无法解析为动作，尝试修正（$attempt/${config.maxParseRepairs}）…")

            // 构建修复消息
            val repairHistory = mutableListOf<ChatRequestMessage>()
            history.firstOrNull { it.role == "system" }?.let { repairHistory.add(it) }
            history.lastOrNull { it.role == "user" }?.let { repairHistory.add(it) }
            repairHistory.add(
                    ChatRequestMessage(
                            role = "user",
                            content = promptTemplates.buildRepairPrompt(enforceDesc = enforceDesc)
                    )
            )

            val repairResult =
                    decision.request { requestAction.request(repairHistory) }

            val repairFinal = repairResult.getOrNull()?.trim().orEmpty()
            if (repairFinal.isBlank()) {
                val err = repairResult.exceptionOrNull()
                onLog("[Step $step] 修正输出失败：${err?.message.orEmpty().take(240)}")
                continue
            }

            val (_, repairAnswer) = actionParser.parseWithThinking(repairFinal)
            onLog("[Step $step] 修正输出：${repairAnswer.take(220)}")

            action =
                    actionParser.parse(
                            ActionUtils.extractFirstActionSnippet(repairAnswer) ?: repairAnswer
                    )
        }

        return action
    }

    /** 带重试的模型请求 */
    /** 等待暂停状态恢复 */
    /** @return true 表示之前处于暂停并已恢复。 */
    private suspend fun awaitIfPaused(control: Control): Boolean {
        if (!control.isPaused()) return false
        control.onPauseAcknowledged(true)
        while (control.isPaused()) {
            delay(config.pauseCheckIntervalMs)
        }
        control.onPauseAcknowledged(false)
        return true
    }

    /** 修剪历史消息，保持上下文在限制内 */
    private fun trimHistory(history: MutableList<ChatRequestMessage>) {
        // 移除图片只保留文本
        for (i in history.indices) {
            val msg = history[i]
            val content = msg.content
            if (content is ChatContent.Multimodal) {
                val textParts = content.parts.filterIsInstance<ContentPart.TextPart>()
                if (textParts.isNotEmpty()) {
                    val combinedText = textParts.joinToString("\n") { it.text }
                    history[i] =
                            ChatRequestMessage(
                                    role = msg.role,
                                    content = ChatContent.Text(combinedText)
                            )
                }
            }
        }

        // 按token数量修剪
        while (history.size > 2 &&
                ActionUtils.estimateHistoryTokens(history) > config.maxContextTokens) {
            val removeIndex = history.indexOfFirst { it.role != "system" }
            if (removeIndex >= 0) {
                history.removeAt(removeIndex)
                if (removeIndex < history.size && history[removeIndex].role == "assistant") {
                    history.removeAt(removeIndex)
                }
            } else {
                break
            }
        }

        // 按对话轮数修剪
        var turns = 0
        var i = history.size - 1
        while (i >= 0 && turns < config.maxHistoryTurns * 2) {
            if (history[i].role != "system") turns++
            i--
        }
        val keepFrom = (i + 1).coerceAtLeast(if (history.any { it.role == "system" }) 1 else 0)
        while (history.size > keepFrom + turns) {
            val idx = history.indexOfFirst { it.role != "system" }
            if (idx < 0 || idx >= history.size - turns) break
            history.removeAt(idx)
        }
    }
}
