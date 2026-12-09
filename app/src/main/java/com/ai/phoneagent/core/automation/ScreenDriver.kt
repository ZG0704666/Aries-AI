package com.ai.phoneagent.core.automation

import android.content.Context
import android.os.SystemClock
import com.ai.phoneagent.PhoneAgentAccessibilityService
import com.ai.phoneagent.VirtualDisplayController
import com.ai.phoneagent.core.agent.ParsedAgentAction
import com.ai.phoneagent.core.cache.ScreenshotManager
import com.ai.phoneagent.core.config.AgentConfiguration
import com.ai.phoneagent.core.executor.ActionExecutor
import com.ai.phoneagent.vdiso.ShizukuServiceHub
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class ScreenMode { ACCESSIBILITY, SHIZUKU, VIRTUAL }
internal enum class DispatchResult { DISPATCHED, STALE, UNKNOWN, REFUSED }

internal data class ScreenObservation(
    val revision: Long,
    val snapshot: ScreenSnapshot?,
    val image: PhoneAgentAccessibilityService.ScreenshotData?,
    val width: Int,
    val height: Int,
    val target: ScreenTarget?,
)

internal data class ScreenTarget(val window: Int, val packageName: String, val inputFocused: Boolean, val taskId: Int? = null)

internal interface ScreenDriver {
    fun prepare(): Boolean
    suspend fun observe(forceImage: Boolean = false): ScreenObservation
    suspend fun execute(action: ParsedAgentAction, observation: ScreenObservation?, allowed: () -> Boolean): DispatchResult
    fun close()
}

// One instance belongs to one agent run. A virtual display is never replaced by the main screen.
internal class AndroidScreenDriver(
    private val context: Context,
    private val service: PhoneAgentAccessibilityService?,
    private val mode: ScreenMode,
    private val config: AgentConfiguration,
    private val screenshots: ScreenshotManager,
    private val executor: ActionExecutor,
    private val runId: String,
    private val startedAt: Long,
    private val log: (String) -> Unit,
) : ScreenDriver {
    private var displayId = 0
    private var generation = 0L
    private var sequence = 0
    private var cached: ScreenObservation? = null
    private var firstDispatch = true

    private fun size(): Pair<Int, Int> = if (mode == ScreenMode.VIRTUAL) {
        VirtualDisplayController.getContentSizeBestEffort(context)
    } else context.resources.displayMetrics.let { it.widthPixels to it.heightPixels }

    override fun prepare(): Boolean {
        if (mode != ScreenMode.VIRTUAL) return service != null
        displayId = VirtualDisplayController.prepareForTask(context, "") ?: return false
        generation = VirtualDisplayController.generation()
        return displayId > 0
    }

    private fun current(): Boolean = if (mode == ScreenMode.VIRTUAL) {
        VirtualDisplayController.getDisplayId() == displayId && VirtualDisplayController.generation() == generation
    } else PhoneAgentAccessibilityService.instance === service && service != null

    private fun revision(): Long = if (mode == ScreenMode.VIRTUAL) {
        VirtualDisplayController.latestFrameTime()
    } else service?.lastWindowEventTime() ?: 0L

    private fun target(): ScreenTarget? {
        val root = service?.targetRoot(displayId)
        val rootPackage = root?.packageName?.toString()?.takeIf(String::isNotBlank)
        if (mode == ScreenMode.VIRTUAL) {
            val task = ShizukuServiceHub.foregroundTaskOnDisplay(displayId) ?: return null
            if (rootPackage != null && rootPackage != task.packageName) return null
            return ScreenTarget(root?.windowId ?: -1, task.packageName,
                service?.hasAutomationInputFocus(displayId) == true, task.taskId)
        }
        return ScreenTarget(root?.windowId ?: return null, rootPackage ?: return null,
            service.hasAutomationInputFocus(displayId))
    }

    override suspend fun observe(forceImage: Boolean): ScreenObservation {
        val startedAt = SystemClock.elapsedRealtime()
        val (width, height) = size()
        val revision = revision()
        if (!current()) return ScreenObservation(revision, null, null, width, height, null)
        val target = target()
        cached?.let {
            if (!forceImage && it.revision == revision && it.target == target && it.width == width &&
                    it.height == height && it.snapshot != null) return it
        }
        val keys = cached?.snapshot?.keys
        val snapshot = if (mode == ScreenMode.VIRTUAL) null else service?.getScreenSnapshot(
            width, height, null, keys, index = ++sequence,
        )
        val screenshot = if (target != null && (forceImage || mode == ScreenMode.VIRTUAL || snapshot?.poorTree != false)) {
            screenshots.getOptimizedScreenshot(service)
        } else null
        val consistent = current() && target == target() && (mode == ScreenMode.VIRTUAL || revision == revision())
        return ScreenObservation(
            if (mode == ScreenMode.VIRTUAL) revision() else revision,
            snapshot.takeIf { consistent }, screenshot.takeIf { consistent }, width, height, target.takeIf { consistent },
        ).also {
            cached = it
            log("[耗时] 屏幕采集 ${SystemClock.elapsedRealtime() - startedAt}ms，图片编码 ${it.image?.base64Png?.length ?: 0} 字符")
        }
    }

    override suspend fun execute(
        action: ParsedAgentAction,
        observation: ScreenObservation?,
        allowed: () -> Boolean,
    ): DispatchResult {
        val coroutine = currentCoroutineContext()
        val name = action.actionName.orEmpty().trim().lowercase()
        val launch = name in setOf("launch", "open_app", "start_app")
        val wait = name in setOf("wait", "sleep")
        val requiresTarget = !launch && !wait
        val expected = observation?.target
        var baseline = revision()
        fun canDispatch(): Boolean {
            coroutine.ensureActive()
            if (!allowed() || !current()) return false
            if (requiresTarget) {
                if (observation == null || cached !== observation || expected == null || target() != expected) return false
                if (mode != ScreenMode.VIRTUAL && observation.revision != revision()) return false
                val (width, height) = size()
                if (observation.width != width || observation.height != height) return false
            }
            baseline = revision()
            return true
        }
        if (!current() || !allowed()) return DispatchResult.REFUSED
        if (requiresTarget && expected == null) return DispatchResult.REFUSED
        if (!canDispatch()) return DispatchResult.STALE
        val startedAt = SystemClock.elapsedRealtime()
        val result = executor.executeSession(
            action, service, observation?.snapshot, observation?.width ?: 0, observation?.height ?: 0,
            displayId, expected?.packageName, ::canDispatch, log,
        )
        if (result != DispatchResult.DISPATCHED) return result
        if (name !in setOf("wait", "sleep", "clipboard", "notify")) {
            if (firstDispatch) {
                firstDispatch = false
                log("[耗时] 任务 $runId 首次输入派发 ${SystemClock.elapsedRealtime() - startedAt}ms")
            }
            val settled = awaitScreenChange(baseline, config.getAwaitWindowTimeoutMs(name),
                if (mode == ScreenMode.VIRTUAL) 0 else 90, ::revision, { current() && allowed() })
            log("[耗时] 动作与稳定等待 ${SystemClock.elapsedRealtime() - startedAt}ms，界面变化=$settled")
            // Prime the next decision after the driver has settled. Only reuse an observation while its revision is current.
            observe()
        }
        return result
    }

    override fun close() {
        if (mode == ScreenMode.VIRTUAL && displayId > 0) {
            VirtualDisplayController.cleanupSession(context, displayId, generation)
        }
    }
}
