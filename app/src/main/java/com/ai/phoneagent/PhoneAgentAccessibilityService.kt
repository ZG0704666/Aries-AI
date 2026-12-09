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

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import com.ai.phoneagent.BuildConfig
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.ai.phoneagent.core.automation.ScreenSnapshot
import com.ai.phoneagent.core.automation.buildScreenSnapshot
import com.ai.phoneagent.core.automation.screenId
import com.ai.phoneagent.core.cache.ScreenshotOverlayGuard
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.koin.android.ext.android.inject

class PhoneAgentAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG_KEYEVENT = "VdKeyEventFilter"

        @Volatile var instance: PhoneAgentAccessibilityService? = null

        // 截图压缩配置
        private const val SCREENSHOT_QUALITY = 85 // JPEG质量 (0-100)
        private const val SCREENSHOT_SCALE_PERCENT = 75 // 缩放百分比 (50-100)
        private const val USE_JPEG_COMPRESSION = true // 是否使用JPEG压缩

        /** 文本规范化：去除空白、繁简转换 */
        private fun normalizeText(text: String): String {
            return text.trim()
                    .replace(Regex("\\s+"), "") // 移除所有空白字符
                    .toSimplifiedChinese() // 繁体转简体
                    .lowercase() // 转小写
        }

        /** 繁体中文转简体：仅保留确认正确的常见字符映射（原表含错误映射会破坏文本匹配，R3-A1 修复）。 */
        private fun String.toSimplifiedChinese(): String {
            val traditionalToSimplified =
                    mapOf(
                            '錄' to '录',
                            '應' to '应',
                            '開' to '开',
                            '關' to '关',
                            '設' to '设',
                            '節' to '节',
                            '點' to '点',
                            '選' to '选',
                            '頁' to '页',
                            '臺' to '台',
                            '灣' to '湾',
                            '國' to '国',
                            '獨' to '独',
                            '學' to '学',
                            '會' to '会',
                            '還' to '还',
                            '當' to '当',
                            '線' to '线',
                            '購' to '购',
                            '請' to '请',
                            '讓' to '让',
                            '說' to '说',
                            '閱' to '阅',
                            '資' to '资',
                            '訊' to '讯'
                    )
            var result = this
            traditionalToSimplified.forEach { (trad, simp) -> result = result.replace(trad, simp) }
            return result
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotOverlayGuard by inject<ScreenshotOverlayGuard>()

    @Volatile private var lastEventTimeMs: Long = 0L
    @Volatile private var lastWindowEventTimeMs: Long = 0L

    private enum class UiDetailLevel {
        MINIMAL,
        SUMMARY,
        FULL
    }

    private data class UiNodeSnapshot(
            val nodeId: String,
            val className: String,
            val packageName: String,
            val text: String?,
            val contentDesc: String?,
            val resourceId: String?,
            val bounds: String,
            val boundsNorm: String,
            val centerNorm: String,
            val clickable: Boolean,
            val enabled: Boolean,
            val focused: Boolean,
            val checkable: Boolean,
            val checked: Boolean,
            val selected: Boolean,
            val scrollable: Boolean,
            val longClickable: Boolean,
            val editable: Boolean,
            val children: List<UiNodeSnapshot>,
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        lastEventTimeMs = event.eventTime
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                lastWindowEventTimeMs = event.eventTime
            }
        }
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /**
     * 系统按键事件处理（完全隔离模式）。
     *
     * 焦点隔离策略下，焦点始终保持在主屏（display 0）：
     * - 用户的物理按键/手势自然只作用于主屏
     * - 虚拟屏的返回/Home 由程序通过 displayId 定向注入
     *
     * 此处仅作为最后防线：如果系统因某种原因将焦点切到了虚拟屏， 拦截返回键并立即恢复焦点到主屏，防止意外操作虚拟屏。
     */
    override fun onKeyEvent(event: android.view.KeyEvent?): Boolean {
        if (event == null) return false
        if (!VirtualDisplayController.isVirtualDisplayStarted()) return false

        val keyCode = event.keyCode
        if (keyCode != android.view.KeyEvent.KEYCODE_BACK &&
                        keyCode != android.view.KeyEvent.KEYCODE_HOME &&
                        keyCode != 187
        ) {
            return false
        }

        // 检测到焦点可能在虚拟屏上（因为我们收到了应该只在主屏处理的按键）
        // 立即恢复焦点到主屏
        if (event.action == android.view.KeyEvent.ACTION_DOWN) {
            runCatching { VirtualDisplayController.restoreFocusToDefaultDisplayNow() }
        }

        // 放行按键，让主屏正常处理（焦点已恢复到主屏）
        return false
    }

    data class ScreenshotData(
            val width: Int,
            val height: Int,
            val base64Png: String,
            val mimeType: String = "image/jpeg",
    )

    fun currentAppPackage(): String {
        return rootInActiveWindow?.packageName?.toString().orEmpty()
    }

    fun performGlobalBack(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    fun performGlobalHome(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_HOME)
    }

    suspend fun performTap(x: Float, y: Float): Boolean {
        return clickAwait(x, y)
    }

    suspend fun performSwipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long = 300L,
    ): Boolean {
        return swipeAwait(startX, startY, endX, endY, durationMs)
    }

    fun performTextInput(text: String): Boolean {
        return setTextOnFocused(text)
    }

    suspend fun tryCaptureScreenshotBase64(): ScreenshotData? {
        if (Build.VERSION.SDK_INT < 30) return null

        return screenshotOverlayGuard.withOverlaysHidden(hideDelayMs = 80L) {
            suspendCancellableCoroutine { cont ->
                val executor = Executors.newSingleThreadExecutor()
                try {
                    takeScreenshot(
                            0,
                            executor,
                            object : AccessibilityService.TakeScreenshotCallback {
                                override fun onSuccess(
                                        screenshot: AccessibilityService.ScreenshotResult
                                ) {
                                    try {
                                        val hw =
                                                Bitmap.wrapHardwareBuffer(
                                                        screenshot.hardwareBuffer,
                                                        screenshot.colorSpace
                                                )
                                        if (hw == null) {
                                            if (cont.isActive) cont.resume(null)
                                            return
                                        }

                                        val originalBmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                                        hw.recycle()

                                        val originalWidth = originalBmp.width
                                        val originalHeight = originalBmp.height

                                        // 按比例缩放截图以减少大小
                                        val scaleFactor = SCREENSHOT_SCALE_PERCENT / 100.0
                                        val bmpForCompress =
                                                if (scaleFactor < 1.0) {
                                                    val newWidth =
                                                            (originalWidth * scaleFactor)
                                                                    .toInt()
                                                                    .coerceAtLeast(1)
                                                    val newHeight =
                                                            (originalHeight * scaleFactor)
                                                                    .toInt()
                                                                    .coerceAtLeast(1)
                                                    val scaled =
                                                            Bitmap.createScaledBitmap(
                                                                    originalBmp,
                                                                    newWidth,
                                                                    newHeight,
                                                                    true
                                                            )
                                                    originalBmp.recycle()
                                                    scaled
                                                } else {
                                                    originalBmp
                                                }

                                        val out = ByteArrayOutputStream()
                                        // 使用JPEG压缩以大幅减少文件大小
                                        if (USE_JPEG_COMPRESSION) {
                                            bmpForCompress.compress(
                                                    Bitmap.CompressFormat.JPEG,
                                                    SCREENSHOT_QUALITY,
                                                    out
                                            )
                                        } else {
                                            bmpForCompress.compress(
                                                    Bitmap.CompressFormat.PNG,
                                                    100,
                                                    out
                                            )
                                        }
                                        val bytes = out.toByteArray()
                                        val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                                        // 返回原始尺寸供坐标计算使用
                                        val result =
                                                ScreenshotData(
                                                        width = originalWidth,
                                                        height = originalHeight,
                                                        base64Png = base64,
                                                        mimeType =
                                                                if (USE_JPEG_COMPRESSION) {
                                                                    "image/jpeg"
                                                                } else {
                                                                    "image/png"
                                                                },
                                                )
                                        bmpForCompress.recycle()
                                        if (cont.isActive) cont.resume(result)
                                    } catch (_: Exception) {
                                        if (cont.isActive) cont.resume(null)
                                    } finally {
                                        runCatching { screenshot.hardwareBuffer.close() }
                                        runCatching { executor.shutdown() }
                                    }
                                }

                                override fun onFailure(errorCode: Int) {
                                    runCatching { executor.shutdown() }
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                    )
                } catch (_: Exception) {
                    runCatching { executor.shutdown() }
                    if (cont.isActive) cont.resume(null)
                } finally {
                    cont.invokeOnCancellation { runCatching { executor.shutdownNow() } }
                }
            }
        }
    }

    private fun normalizeDetailLevel(detail: String?): UiDetailLevel {
        return when (detail?.lowercase()) {
            "minimal" -> UiDetailLevel.MINIMAL
            "full" -> UiDetailLevel.FULL
            else -> UiDetailLevel.SUMMARY
        }
    }

    private fun sanitizeAttr(value: CharSequence?, maxLength: Int): String? {
        if (value.isNullOrBlank()) return null
        val cleaned = value.toString().replace("\n", " ").replace("\r", " ").trim()
        if (cleaned.isBlank()) return null
        return if (cleaned.length > maxLength) cleaned.take(maxLength) else cleaned
    }

    private fun Rect.toBoundsString(): String = toShortString()

    private fun Rect.toNormalizedBoundsString(screenWidth: Int, screenHeight: Int): String {
        val safeWidth = screenWidth.coerceAtLeast(1)
        val safeHeight = screenHeight.coerceAtLeast(1)
        val leftNorm = ((left.coerceIn(0, safeWidth) * 1000f) / safeWidth).toInt().coerceIn(0, 1000)
        val topNorm = ((top.coerceIn(0, safeHeight) * 1000f) / safeHeight).toInt().coerceIn(0, 1000)
        val rightNorm = ((right.coerceIn(0, safeWidth) * 1000f) / safeWidth).toInt().coerceIn(0, 1000)
        val bottomNorm = ((bottom.coerceIn(0, safeHeight) * 1000f) / safeHeight).toInt().coerceIn(0, 1000)
        return "[$leftNorm,$topNorm][$rightNorm,$bottomNorm]"
    }

    private fun Rect.toNormalizedCenterString(screenWidth: Int, screenHeight: Int): String {
        val safeWidth = screenWidth.coerceAtLeast(1)
        val safeHeight = screenHeight.coerceAtLeast(1)
        val cxNorm =
                ((centerX().coerceIn(0, safeWidth) * 1000f) / safeWidth)
                        .toInt()
                        .coerceIn(0, 1000)
        val cyNorm =
                ((centerY().coerceIn(0, safeHeight) * 1000f) / safeHeight)
                        .toInt()
                        .coerceIn(0, 1000)
        return "[$cxNorm,$cyNorm]"
    }

    private fun buildNodeSnapshot(
            node: AccessibilityNodeInfo,
            detailLevel: UiDetailLevel,
            maxNodes: Int,
            counter: IntArray,
            screenWidth: Int,
            screenHeight: Int,
    ): UiNodeSnapshot? {
        if (counter[0] >= maxNodes) return null
        counter[0]++

        val bounds = Rect().also { node.getBoundsInScreen(it) }
        val maxAttrLen =
                when (detailLevel) {
                    UiDetailLevel.MINIMAL -> 40
                    UiDetailLevel.SUMMARY -> 80
                    UiDetailLevel.FULL -> 140
                }

        val className = sanitizeAttr(node.className, maxAttrLen) ?: ""
        val packageName = sanitizeAttr(node.packageName, maxAttrLen) ?: ""
        val text = sanitizeAttr(node.text, maxAttrLen)
        val contentDesc = sanitizeAttr(node.contentDescription, maxAttrLen)
        val resourceId = sanitizeAttr(node.viewIdResourceName, maxAttrLen)
        val editable = node.isEditable || className.contains("edittext", ignoreCase = true)

        val children = mutableListOf<UiNodeSnapshot>()
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (counter[0] >= maxNodes) break
            node.getChild(i)?.let { child ->
                buildNodeSnapshot(
                                child,
                                detailLevel,
                                maxNodes,
                                counter,
                                screenWidth,
                                screenHeight,
                        )
                        ?.let { children.add(it) }
            }
        }

        return UiNodeSnapshot(
                nodeId = bounds.toBoundsString(),
                className = className,
                packageName = packageName,
                text = text,
                contentDesc = contentDesc,
                resourceId = resourceId,
                bounds = bounds.toBoundsString(),
                boundsNorm = bounds.toNormalizedBoundsString(screenWidth, screenHeight),
                centerNorm = bounds.toNormalizedCenterString(screenWidth, screenHeight),
                clickable = node.isClickable,
                enabled = node.isEnabled,
                focused = node.isFocused,
                checkable = node.isCheckable,
                checked = node.isChecked,
                selected = node.isSelected,
                scrollable = node.isScrollable,
                longClickable = node.isLongClickable,
                editable = editable,
                children = children,
        )
    }

    private fun escapeXml(value: String): String {
        return buildString(value.length) {
            value.forEach { c ->
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    else -> append(c)
                }
            }
        }
    }

    private fun appendNodeXml(
            sb: StringBuilder,
            node: UiNodeSnapshot,
            detailLevel: UiDetailLevel,
            depth: Int,
    ) {
        val compact = detailLevel == UiDetailLevel.MINIMAL
        val indent = if (!compact && detailLevel == UiDetailLevel.FULL) "  ".repeat(depth) else ""
        if (!compact) {
            sb.append("\n").append(indent)
        }
        sb.append("<node")

        val minimalAllowed = setOf("class", "text", "resource-id", "bounds", "clickable")
        fun appendAttr(key: String, value: String?) {
            if (value.isNullOrEmpty()) return
            if (compact && key !in minimalAllowed) return
            sb.append(' ').append(key).append("=\"").append(escapeXml(value)).append('"')
        }

        if (!compact) appendAttr("node_id", node.nodeId)
        appendAttr("class", node.className)
        if (!compact) appendAttr("package", node.packageName)
        appendAttr("text", node.text)
        appendAttr("content-desc", node.contentDesc)
        appendAttr("resource-id", node.resourceId)
        appendAttr("bounds", node.bounds)
        appendAttr("bounds-norm", node.boundsNorm)
        appendAttr("center", node.centerNorm)

        // summary/full 详情级别开关
        if (detailLevel != UiDetailLevel.MINIMAL) {
            appendAttr("clickable", node.clickable.toString())
            appendAttr("focused", node.focused.toString())
            if (detailLevel == UiDetailLevel.FULL) {
                appendAttr("enabled", node.enabled.toString())
                appendAttr("checkable", node.checkable.toString())
                appendAttr("checked", node.checked.toString())
                appendAttr("selected", node.selected.toString())
                appendAttr("scrollable", node.scrollable.toString())
                appendAttr("long-clickable", node.longClickable.toString())
                appendAttr("editable", node.editable.toString())
            }
        } else {
            // 在minimal模式下仍保留clickable信息以保障自动化准确度
            appendAttr("clickable", node.clickable.toString())
        }

        if (node.children.isEmpty()) {
            sb.append("/>")
            return
        }

        sb.append(">")
        node.children.forEach { child -> appendNodeXml(sb, child, detailLevel, depth + 1) }
        if (!compact) {
            sb.append("\n").append(indent)
        }
        sb.append("</node>")
    }

    private fun nodeToJson(node: UiNodeSnapshot, detailLevel: UiDetailLevel): JsonObject {
        return buildJsonObject {
            put("node_id", node.nodeId)
            put("class", node.className)
            put("package", node.packageName)
            if (!node.text.isNullOrEmpty()) put("text", node.text)
            if (!node.contentDesc.isNullOrEmpty()) put("content_desc", node.contentDesc)
            if (!node.resourceId.isNullOrEmpty()) put("resource_id", node.resourceId)
            put("bounds", node.bounds)
            put("bounds_norm", node.boundsNorm)
            put("center", node.centerNorm)
            if (detailLevel != UiDetailLevel.MINIMAL) {
                put("clickable", node.clickable)
                put("focused", node.focused)
                if (detailLevel == UiDetailLevel.FULL) {
                    put("enabled", node.enabled)
                    put("checkable", node.checkable)
                    put("checked", node.checked)
                    put("selected", node.selected)
                    put("scrollable", node.scrollable)
                    put("long_clickable", node.longClickable)
                    put("editable", node.editable)
                }
            }

            put("children", buildJsonArray {
                node.children.forEach { child -> add(nodeToJson(child, detailLevel)) }
            })
        }
    }

    fun dumpUiTreeXml(maxNodes: Int = 30, detail: String = "minimal"): String {
        val root = rootInActiveWindow ?: return "(no active window)"
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val detailLevel = normalizeDetailLevel(detail)
        val counter = intArrayOf(0)
        val snapshot =
                buildNodeSnapshot(root, detailLevel, maxNodes, counter, screenWidth, screenHeight)
                        ?: return "(no active window)"

        val pkg = sanitizeAttr(root.packageName, 120).orEmpty()
        val activity = sanitizeAttr(root.className, 120)

        val sb = StringBuilder()
        sb.append("<ui_hierarchy")
        sb.append(" screen-width=\"").append(screenWidth).append('"')
        sb.append(" screen-height=\"").append(screenHeight).append('"')
        if (pkg.isNotBlank()) sb.append(" package=\"").append(escapeXml(pkg)).append('\"')
        if (!activity.isNullOrBlank())
                sb.append(" activity=\"").append(escapeXml(activity)).append('\"')
        sb.append(">")
        appendNodeXml(sb, snapshot, detailLevel, 0)
        sb.append("\n</ui_hierarchy>")
        if (counter[0] >= maxNodes) {
            sb.append("<!-- truncated, maxNodes=").append(maxNodes).append(" -->")
        }

        val result = sb.toString()
        if (BuildConfig.DEBUG) Log.d(
                "UI_TREE",
                "XML格式已生成: 根元素=<ui_hierarchy>, package=$pkg, activity=$activity, 节点数=${counter[0]}, 长度=${result.length}"
        )
        return result
    }

    fun dumpUiTreeJson(maxNodes: Int = 30, detail: String = "minimal"): String {
        val root = rootInActiveWindow ?: return "{}"
        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels.coerceAtLeast(1)
        val screenHeight = metrics.heightPixels.coerceAtLeast(1)
        val detailLevel = normalizeDetailLevel(detail)
        val counter = intArrayOf(0)
        val snapshot =
                buildNodeSnapshot(root, detailLevel, maxNodes, counter, screenWidth, screenHeight)
                        ?: return "{}"

        return buildJsonObject {
            sanitizeAttr(root.packageName, 120)?.let { put("package", it) }
            sanitizeAttr(root.className, 120)?.let { put("activity", it) }
            put("screen_width", screenWidth)
            put("screen_height", screenHeight)
            put("tree", nodeToJson(snapshot, detailLevel))
            if (counter[0] >= maxNodes) {
                put("truncated", true)
                put("max_nodes", maxNodes)
            }
        }.toString()
    }

    fun getUiHierarchy(
            format: String = "xml",
            detail: String = "minimal",
            maxNodes: Int = 30
    ): String {
        val result =
                when (format.lowercase()) {
                    "json" -> dumpUiTreeJson(maxNodes, detail)
                    else -> dumpUiTreeXml(maxNodes, detail)
                }
        if (BuildConfig.DEBUG) Log.d("UI_TREE", "格式=$format, 详情=$detail, 节点≤$maxNodes, 长度=${result.length}")
        return result
    }

    /** 带重试机制的 UI 树获取 getUIHierarchyWithRetry 策略 */
    suspend fun dumpUiTreeWithRetry(
            maxNodes: Int = 30,
            maxRetries: Int = 3,
            retryDelayMs: Long = 300
    ): String {
        repeat(maxRetries) { attempt ->
            val result = dumpUiTree(maxNodes)
            if (result != "(no active window)" && result.isNotBlank()) {
                return result
            }
            if (attempt < maxRetries - 1) {
                delay(retryDelayMs)
            }
        }
        return dumpUiTree(maxNodes) // 最后一次尝试
    }

    fun dumpUiTree(maxNodes: Int = 30): String {
        return dumpUiTreeXml(maxNodes = maxNodes, detail = "summary")
    }

    /**
     * 结构化屏幕快照 — 模型对元素的寻址输入（元素 ID + fingerprint）。
     *
     * 虚拟屏模式：虚拟屏树不可用时返回退化快照（screenId 为虚拟屏，正文为空），
     * 模型以虚拟屏兜底的可视方式继续（由 [UiAutomationAgent] 决定）。
     */
    fun getScreenSnapshot(
        screenW: Int,
        screenH: Int,
        appLabel: String?,
        previousKeys: Set<String>?,
        background: Boolean = false,
        index: Int = 0,
    ): ScreenSnapshot {
        if (background) return emptySnapshot(appLabel, true, index)
        val root = targetRoot(0) ?: return emptySnapshot(appLabel, false, index)
        val pkg = root.packageName?.toString()?.takeIf(String::isNotBlank)
        val resolvedLabel = appLabel?.takeIf(String::isNotBlank) ?: pkg?.let(::resolveAppLabel)
        val sid = screenId(false, if (index == 0) 1 else index)
        val snapshot = buildScreenSnapshot(
            root = root,
            screenId = sid,
            appLabel = resolvedLabel,
            packageName = pkg ?: "",
            screenWidth = screenW,
            screenHeight = screenH,
            keyboardShown = null,
            previousKeys = previousKeys,
            sensitiveWords = emptyList(),
        )
        if (snapshot.text.isBlank() || snapshot.elements.isEmpty()) return emptySnapshot(resolvedLabel, false, index)
        return snapshot
    }

    /** 解析应用显示名；失败返回 null。 */
    private fun resolveAppLabel(packageName: String): String? = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()

    private fun emptySnapshot(appLabel: String?, background: Boolean, index: Int): ScreenSnapshot {
        val sid = screenId(background, if (index == 0) 1 else index)
        return ScreenSnapshot(
            screenId = sid,
            appLabel = appLabel,
            text = "",
            elements = emptyList(),
            keys = emptySet(),
            poorTree = true,
            hidden = 0,
        )
    }

    internal fun targetRoot(displayId: Int): AccessibilityNodeInfo? {
        val windows = getWindowsOnAllDisplays()[displayId].orEmpty()
        if (windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM && it.isFocused }) {
            return null
        }
        val applicationWindows = windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        val window = applicationWindows.firstOrNull { it.isActive || it.isFocused }
                ?: applicationWindows.firstOrNull()
        return window?.root
    }

    internal fun hasAutomationInputFocus(displayId: Int): Boolean {
        val root = targetRoot(displayId) ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return !focused.isPassword && isTextInputCapable(focused) && belongsToRootPackage(focused, root)
    }

    internal fun setAutomationFocusedText(displayId: Int, text: String): Boolean {
        val root = targetRoot(displayId) ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        return !focused.isPassword && isTextInputCapable(focused) && belongsToRootPackage(focused, root) &&
                trySetTextOnNode(focused, text)
    }

    fun setTextOnFocused(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null &&
                        isTextInputCapable(focused) &&
                        belongsToRootPackage(focused, root)
        ) {
            if (trySetTextOnNode(focused, text)) {
                return true
            }
        }

        val candidates =
                collectTextInputCandidates(root).sortedByDescending { node ->
                    var score = 0
                    if (node.isFocused) score += 8
                    if (node.isFocusable) score += 4
                    if (node.isEditable) score += 2
                    if (node.className?.toString()?.contains("EditText", ignoreCase = true) == true) {
                        score += 1
                    }
                    score
                }
        for (candidate in candidates) {
            if (focused != null && candidate === focused) continue
            if (trySetTextOnNode(candidate, text)) {
                return true
            }
        }
        return false
    }

    fun getFocusedInputText(): String? {
        val root = rootInActiveWindow ?: return null
        val focused =
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                        ?: findFirstEditableFocused(root) ?: return null
        return focused.text?.toString()
                ?.takeIf { it.isNotBlank() }
                ?: focused.contentDescription?.toString()?.takeIf { it.isNotBlank() }
    }

    private fun findFirstEditableFocused(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var firstTextCapable: AccessibilityNodeInfo? = null
        for (n in collectTextInputCandidates(root)) {
            if (firstTextCapable == null) {
                firstTextCapable = n
            }
            if (n.isFocused || n.isFocusable) {
                return n
            }
        }
        return firstTextCapable
    }

    private fun collectTextInputCandidates(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val q = ArrayDeque<AccessibilityNodeInfo>()
        val out = ArrayList<AccessibilityNodeInfo>()
        q.add(root)
        var guard = 0
        while (q.isNotEmpty() && guard < 800) {
            guard++
            val n = q.removeFirst()
            if (isTextInputCapable(n) &&
                            belongsToRootPackage(n, root) &&
                            isNodeVisible(n)
            ) {
                out.add(n)
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return out
    }

    private fun belongsToRootPackage(node: AccessibilityNodeInfo, root: AccessibilityNodeInfo): Boolean {
        val rootPkg = root.packageName?.toString().orEmpty()
        if (rootPkg.isBlank()) return true
        val nodePkg = node.packageName?.toString().orEmpty()
        return nodePkg.isBlank() || nodePkg == rootPkg
    }

    private fun isNodeVisible(node: AccessibilityNodeInfo): Boolean {
        val visible = runCatching { node.isVisibleToUser }.getOrDefault(true)
        if (!visible) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        return bounds.width() > 0 && bounds.height() > 0
    }

    private fun isTextInputCapable(node: AccessibilityNodeInfo): Boolean {
        val className = node.className?.toString().orEmpty()
        return node.isEditable ||
                className.contains("EditText", ignoreCase = true) ||
                supportsTextInputActions(node)
    }

    private enum class TextApplyVerifyResult {
        MATCHED,
        MISMATCH,
        UNREADABLE
    }

    private fun verifyTextApplied(
            target: AccessibilityNodeInfo,
            expectedText: String,
            retries: Int = 4,
            intervalMs: Long = 70L
    ): TextApplyVerifyResult {
        val normalizedExpected = normalizeText(expectedText)
        if (normalizedExpected.isBlank()) return TextApplyVerifyResult.MATCHED

        var hasReadableValue = false
        repeat(retries.coerceAtLeast(1)) { attempt ->
            val root = rootInActiveWindow
            val focusedNode =
                    root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                            ?.takeIf { focused ->
                                isTextInputCapable(focused) &&
                                        root?.let { belongsToRootPackage(focused, it) } == true
                            }
            val focusedText =
                    focusedNode?.text?.toString()?.takeIf { it.isNotBlank() }
                            ?: focusedNode?.contentDescription?.toString()?.takeIf { it.isNotBlank() }
            if (!focusedText.isNullOrBlank()) {
                hasReadableValue = true
                val normalizedCandidate = normalizeText(focusedText)
                val matched =
                        normalizedCandidate == normalizedExpected ||
                                normalizedCandidate.contains(normalizedExpected)
                if (matched) {
                    return TextApplyVerifyResult.MATCHED
                }
            }

            if (attempt < retries - 1) {
                runCatching { Thread.sleep(intervalMs.coerceAtLeast(0L)) }
            }
        }
        return if (hasReadableValue) {
            TextApplyVerifyResult.MISMATCH
        } else {
            TextApplyVerifyResult.UNREADABLE
        }
    }

    private fun resolveTextToApplyForSetAction(
            target: AccessibilityNodeInfo,
            requestedText: String
    ): String {
        if (requestedText.length != 1) return requestedText
        val existing =
                target.text?.toString()?.takeIf { it.isNotBlank() }
                        ?: rootInActiveWindow
                                ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                                ?.text
                                ?.toString()
                                ?.takeIf { it.isNotBlank() }
                        ?: return requestedText
        if (existing.length >= 4096) return requestedText
        return existing + requestedText
    }

    private fun trySetTextOnNode(target: AccessibilityNodeInfo, text: String): Boolean {
        if (!target.isFocused) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val firstAttemptText = resolveTextToApplyForSetAction(target, text)
        val args = Bundle()
        args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                firstAttemptText
        )
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            if (verifyTextApplied(target, firstAttemptText) == TextApplyVerifyResult.MATCHED) {
                return true
            }
        }

        runCatching { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        runCatching { findClickableAncestor(target)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        runCatching { Thread.sleep(80L) }
        if (!target.isFocused) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val secondAttemptText = resolveTextToApplyForSetAction(target, text)
        val retryArgs = Bundle()
        retryArgs.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                secondAttemptText
        )
        if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, retryArgs)) {
            if (verifyTextApplied(target, secondAttemptText) == TextApplyVerifyResult.MATCHED) {
                return true
            }
        }

        return false
    }

    /** 查找并点击第一个可编辑的输入框元素 */
    suspend fun clickFirstEditableElement(): Boolean {
        val root = rootInActiveWindow ?: return false
        val editable = findFirstEditableElement(root) ?: return false
        val bounds = android.graphics.Rect()
        editable.getBoundsInScreen(bounds)
        if (bounds.width() <= 0 || bounds.height() <= 0) return false
        return clickAwait(bounds.centerX().toFloat(), bounds.centerY().toFloat())
    }

    private fun findFirstEditableElement(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return collectTextInputCandidates(root).firstOrNull()
    }

    fun click(x: Float, y: Float, durationMs: Long = 60L) {
        val p =
                Path().apply {
                    moveTo(x, y)
                    lineTo(x, y)
                }
        val stroke = GestureDescription.StrokeDescription(p, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    suspend fun clickAwait(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val p =
                Path().apply {
                    moveTo(x, y)
                    lineTo(x, y)
                }
        val stroke = GestureDescription.StrokeDescription(p, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    fun swipe(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long = 300L,
    ) {
        val p =
                Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
        val stroke = GestureDescription.StrokeDescription(p, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    suspend fun swipeAwait(
            startX: Float,
            startY: Float,
            endX: Float,
            endY: Float,
            durationMs: Long = 300L,
    ): Boolean {
        val p =
                Path().apply {
                    moveTo(startX, startY)
                    lineTo(endX, endY)
                }
        val stroke = GestureDescription.StrokeDescription(p, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureAwait(gesture)
    }

    fun lastWindowEventTime(): Long = lastWindowEventTimeMs

    suspend fun awaitWindowEvent(afterTimeMs: Long, timeoutMs: Long = 1500L): Boolean {
        val start = android.os.SystemClock.uptimeMillis()
        while (android.os.SystemClock.uptimeMillis() - start < timeoutMs) {
            if (lastWindowEventTimeMs > afterTimeMs) return true
            delay(60L)
        }
        return false
    }

    // ============================================================================
    // Operit 同款工具接口 - TODO-007 wait_for_element
    // ============================================================================

    /**
     * 等待元素出现（轮询机制）
     * @param resourceId 资源ID（如 "com.example:id/button"）
     * @param text 文本内容（模糊匹配）
     * @param contentDesc 内容描述（模糊匹配）
     * @param className 类名（如 "Button" 或完整类名）
     * @param timeoutMs 超时时间（默认5000ms）
     * @param pollIntervalMs 轮询间隔（默认200ms）
     * @return 是否找到元素
     */
    suspend fun waitForElement(
            resourceId: String? = null,
            text: String? = null,
            contentDesc: String? = null,
            className: String? = null,
            timeoutMs: Long = 5000L,
            pollIntervalMs: Long = 200L,
    ): Boolean {
        if (resourceId.isNullOrBlank() &&
                        text.isNullOrBlank() &&
                        contentDesc.isNullOrBlank() &&
                        className.isNullOrBlank()
        ) {
            return false // 至少需要一个选择器
        }

        val startTime = android.os.SystemClock.uptimeMillis()
        while (android.os.SystemClock.uptimeMillis() - startTime < timeoutMs) {
            val root = rootInActiveWindow
            if (root != null) {
                val found = findNode(root, resourceId, text, contentDesc, className, 0)
                if (found != null) {
                    if (BuildConfig.DEBUG) Log.d(
                            "WAIT_ELEMENT",
                            "元素已找到: resourceId=$resourceId, text=$text, 耗时=${android.os.SystemClock.uptimeMillis() - startTime}ms"
                    )
                    return true
                }
            }
            delay(pollIntervalMs)
        }
        if (BuildConfig.DEBUG) Log.d("WAIT_ELEMENT", "等待超时: resourceId=$resourceId, text=$text, timeout=${timeoutMs}ms")
        return false
    }

    // ============================================================================
    // Operit 同款工具接口 - TODO-012 find_elements
    // ============================================================================

    /**
     * 查找所有匹配的元素
     * @return 匹配元素的信息列表 (JSON格式)
     */
    fun findElements(
            resourceId: String? = null,
            text: String? = null,
            contentDesc: String? = null,
            className: String? = null,
            maxResults: Int = 10,
    ): String {
        val root = rootInActiveWindow ?: return "[]"
        val results = mutableListOf<JsonObject>()

        findAllMatchingNodes(root, resourceId, text, contentDesc, className, maxResults, results)

        val jsonArray = buildJsonArray {
            results.forEach { add(it) }
        }

        if (BuildConfig.DEBUG) Log.d("FIND_ELEMENTS", "找到 ${results.size} 个匹配元素: resourceId=$resourceId, text=$text")
        return jsonArray.toString()
    }

    private fun findAllMatchingNodes(
            root: AccessibilityNodeInfo,
            resourceId: String?,
            text: String?,
            contentDesc: String?,
            className: String?,
            maxResults: Int,
            results: MutableList<JsonObject>,
    ) {
        fun matches(node: AccessibilityNodeInfo): Boolean {
            val id = node.viewIdResourceName?.trim().orEmpty()
            val clsFull = node.className?.toString()?.trim().orEmpty()
            val clsShort = clsFull.substringAfterLast('.')
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()

            if (!resourceId.isNullOrBlank()) {
                if (id.isBlank()) return false
                if (!id.endsWith(resourceId) && !id.contains(resourceId)) return false
            }
            if (!className.isNullOrBlank()) {
                if (clsFull != className &&
                                clsShort != className &&
                                !clsFull.contains(className, ignoreCase = true)
                )
                        return false
            }
            if (!text.isNullOrBlank()) {
                if (t.isBlank()) return false
                if (!t.contains(text, ignoreCase = true)) return false
            }
            if (!contentDesc.isNullOrBlank()) {
                if (d.isBlank()) return false
                if (!d.contains(contentDesc, ignoreCase = true)) return false
            }
            return true
        }

        fun nodeToJson(node: AccessibilityNodeInfo, index: Int): JsonObject {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            return buildJsonObject {
                put("index", index)
                put("resource_id", node.viewIdResourceName ?: "")
                put("class", node.className?.toString() ?: "")
                put("text", node.text?.toString() ?: "")
                put("content_desc", node.contentDescription?.toString() ?: "")
                put("bounds", bounds.toShortString())
                put("clickable", node.isClickable)
                put("enabled", node.isEnabled)
                put("editable", node.isEditable)
            }
        }

        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        var matchIndex = 0
        while (q.isNotEmpty() && seen < 2000 && results.size < maxResults) {
            seen++
            val n = q.removeFirst()
            if (matches(n)) {
                results.add(nodeToJson(n, matchIndex))
                matchIndex++
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
    }

    private fun parseBoundsCenter(boundsStr: String): Pair<Float, Float>? {
        // 格式: [left,top][right,bottom]
        return try {
            val regex = "\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]".toRegex()
            val match = regex.find(boundsStr)
            if (match != null && match.groupValues.size == 5) {
                val l = match.groupValues[1].toFloat()
                val t = match.groupValues[2].toFloat()
                val r = match.groupValues[3].toFloat()
                val b = match.groupValues[4].toFloat()
                Pair((l + r) / 2f, (t + b) / 2f)
            } else null
        } catch (_: Exception) {
            null
        }
    }

    // ============================================================================
    // Operit 同款工具接口 - TODO-009 press_key
    // ============================================================================

    /**
     * 统一的按键接口
     * @param keyCode 按键码: HOME, BACK, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, POWER_DIALOG,
     * LOCK_SCREEN
     * @return 是否成功
     */
    fun pressKey(keyCode: String): Boolean {
        val action =
                when (keyCode.uppercase().trim()) {
                    "HOME" -> GLOBAL_ACTION_HOME
                    "BACK" -> GLOBAL_ACTION_BACK
                    "RECENTS" -> GLOBAL_ACTION_RECENTS
                    "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
                    "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
                    "POWER_DIALOG" -> GLOBAL_ACTION_POWER_DIALOG
                    "LOCK_SCREEN" ->
                            if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN
                            else return false
                    else -> {
                        Log.w("PRESS_KEY", "未知按键码: $keyCode")
                        return false
                    }
                }
        val result = performGlobalAction(action)
        if (BuildConfig.DEBUG) Log.d("PRESS_KEY", "按键 $keyCode -> action=$action, result=$result")
        return result
    }

    // ============================================================================
    // Operit 同款工具接口 - TODO-010 get_current_app
    // ============================================================================

    /**
     * 获取当前应用详细信息
     * @return JSON格式的应用信息
     */
    // ============================================================================
    // Operit 同款工具接口 - scroll_to_element (优化新增)
    // ============================================================================

    /**
     * 滚动到目标元素，直到元素可见或达到最大滚动次数
     * @param resourceId 资源ID（如 "com.example:id/button"）
     * @param text 文本内容（模糊匹配）
     * @param contentDesc 内容描述（模糊匹配）
     * @param className 类名（如 "Button" 或完整类名）
     * @param direction 滚动方向: "up", "down", "left", "right"
     * @param maxScrolls 最大滚动次数（默认10次）
     * @param scrollDelayMs 每次滚动后的等待时间（默认500ms）
     * @return 是否成功找到元素
     */
    suspend fun scrollToElement(
            resourceId: String? = null,
            text: String? = null,
            contentDesc: String? = null,
            className: String? = null,
            direction: String = "down",
            maxScrolls: Int = 10,
            scrollDelayMs: Long = 500L,
    ): Boolean {
        if (resourceId.isNullOrBlank() &&
                        text.isNullOrBlank() &&
                        contentDesc.isNullOrBlank() &&
                        className.isNullOrBlank()
        ) {
            Log.w("SCROLL_TO_ELEMENT", "至少需要一个选择器参数")
            return false
        }

        if (BuildConfig.DEBUG) Log.d(
                "SCROLL_TO_ELEMENT",
                "开始滚动查找: resourceId=$resourceId, text=$text, direction=$direction"
        )

        // 首先检查元素是否已经可见
        val root = rootInActiveWindow
        if (root != null) {
            val found = findNode(root, resourceId, text, contentDesc, className, 0)
            if (found != null && isElementVisible(found)) {
                if (BuildConfig.DEBUG) Log.d("SCROLL_TO_ELEMENT", "元素已可见，无需滚动")
                return true
            }
        }

        // 执行滚动查找
        repeat(maxScrolls) { scrollCount ->
            if (BuildConfig.DEBUG) Log.d("SCROLL_TO_ELEMENT", "滚动第 ${scrollCount + 1}/$maxScrolls 次")

            // 执行滚动
            performScroll(direction)

            // 等待界面稳定
            delay(scrollDelayMs)

            // 检查元素是否已出现
            val currentRoot = rootInActiveWindow
            if (currentRoot != null) {
                val target = findNode(currentRoot, resourceId, text, contentDesc, className, 0)
                if (target != null && isElementVisible(target)) {
                    if (BuildConfig.DEBUG) Log.d("SCROLL_TO_ELEMENT", "滚动成功找到元素，滚动次数: ${scrollCount + 1}")
                    return true
                }
            }
        }

        Log.w("SCROLL_TO_ELEMENT", "达到最大滚动次数 $maxScrolls，未找到目标元素")
        return false
    }

    /** 检查元素是否在屏幕可见区域内 */
    private fun isElementVisible(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)

        // 获取屏幕尺寸
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels
        val screenHeight = dm.heightPixels

        // 检查元素是否在屏幕范围内
        return bounds.left >= 0 &&
                bounds.top >= 0 &&
                bounds.right <= screenWidth &&
                bounds.bottom <= screenHeight &&
                bounds.width() > 0 &&
                bounds.height() > 0
    }

    /** 执行滚动操作 */
    private suspend fun performScroll(direction: String) {
        val dm = resources.displayMetrics
        val screenWidth = dm.widthPixels
        val screenHeight = dm.heightPixels

        // 滚动区域设置为屏幕中央80%区域，避免触碰边缘控件
        val centerX = screenWidth * 0.5f
        val centerY = screenHeight * 0.5f
        val scrollDistance = minOf(screenWidth, screenHeight) * 0.3f // 滚动距离为屏幕30%

        val (startX, startY, endX, endY) =
                when (direction.lowercase().trim()) {
                    "up" -> {
                        val startY = centerY + scrollDistance
                        val endY = centerY - scrollDistance
                        arrayOf(centerX, startY, centerX, endY)
                    }
                    "down" -> {
                        val startY = centerY - scrollDistance
                        val endY = centerY + scrollDistance
                        arrayOf(centerX, startY, centerX, endY)
                    }
                    "left" -> {
                        val startX = centerX + scrollDistance
                        val endX = centerX - scrollDistance
                        arrayOf(startX, centerY, endX, centerY)
                    }
                    "right" -> {
                        val startX = centerX - scrollDistance
                        val endX = centerX + scrollDistance
                        arrayOf(startX, centerY, endX, centerY)
                    }
                    else -> {
                        Log.w("SCROLL_TO_ELEMENT", "未知滚动方向: $direction，使用默认向下滚动")
                        val startY = centerY - scrollDistance
                        val endY = centerY + scrollDistance
                        arrayOf(centerX, startY, centerX, endY)
                    }
                }

        // 执行滑动手势
        swipe(startX, startY, endX, endY, 400L)
    }

    fun getCurrentAppInfo(): String {
        val root = rootInActiveWindow
        val packageName = root?.packageName?.toString() ?: "unknown"
        val activityClass = root?.className?.toString() ?: "unknown"

        return buildJsonObject {
            put("package_name", packageName)
            put("activity_class", activityClass)
            put("timestamp", System.currentTimeMillis())
        }.toString()
    }

    suspend fun clickElement(
            resourceId: String? = null,
            text: String? = null,
            contentDesc: String? = null,
            className: String? = null,
            index: Int = 0,
            bounds: String? = null,
            x: Float? = null,
            y: Float? = null,
    ): Boolean {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findNode(root, resourceId, text, contentDesc, className, index)
            if (target != null) {
                val clickable = findClickableAncestor(target) ?: target
                if (clickable.isClickable &&
                                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    if (BuildConfig.DEBUG) Log.d(
                            "CLICK_ELEMENT",
                            "selector点击成功: res=$resourceId text=$text class=$className idx=$index"
                    )
                    return true
                }
                val r = Rect()
                clickable.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    val ok = clickAwait(r.centerX().toFloat(), r.centerY().toFloat())
                    if (BuildConfig.DEBUG) Log.d("CLICK_ELEMENT", "selector坐标兜底: bounds=${r.toShortString()} ok=$ok")
                    return ok
                }
            }
        }

        if (!bounds.isNullOrBlank()) {
            parseBoundsCenter(bounds)?.let { (cx, cy) ->
                val ok = clickAwait(cx, cy)
                if (BuildConfig.DEBUG) Log.d("CLICK_ELEMENT", "bounds兜底: $bounds -> ($cx,$cy) ok=$ok")
                return ok
            }
        }

        if (x != null && y != null) {
            val ok = clickAwait(x, y)
            if (BuildConfig.DEBUG) Log.d("CLICK_ELEMENT", "坐标兜底: ($x,$y) ok=$ok")
            return ok
        }

        Log.w(
                "CLICK_ELEMENT",
                "未找到元素且无兜底坐标: res=$resourceId text=$text class=$className idx=$index"
        )
        return false
    }

    suspend fun setTextOnElement(
            text: String,
            resourceId: String? = null,
            elementText: String? = null,
            contentDesc: String? = null,
            className: String? = null,
            index: Int = 0,
    ): Boolean {
        val root = rootInActiveWindow ?: return false
        val rawTarget =
                findNode(root, resourceId, elementText, contentDesc, className, index)
                        ?: return false
        val target =
                if (isTextInputCapable(rawTarget)) {
                    rawTarget
                } else {
                    findFirstEditableFocused(root) ?: rawTarget
                }

        if (trySetTextOnNode(target, text)) {
            return true
        }

        for (candidate in collectTextInputCandidates(root)) {
            if (candidate === target) continue
            if (trySetTextOnNode(candidate, text)) {
                return true
            }
        }
        return false
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var guard = 0
        while (cur != null && guard < 10) {
            guard++
            if (cur.isClickable) return cur
            cur = cur.parent
        }
        return null
    }

    private fun supportsTextInputActions(node: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val actionList = runCatching { node.actionList }.getOrNull()
            if (actionList != null &&
                            actionList.any {
                                it.id == AccessibilityNodeInfo.ACTION_SET_TEXT ||
                                        it.id == AccessibilityNodeInfo.ACTION_PASTE
                            }
            ) {
                return true
            }
        }
        val legacy = node.actions
        return (legacy and AccessibilityNodeInfo.ACTION_SET_TEXT) != 0 ||
                (legacy and AccessibilityNodeInfo.ACTION_PASTE) != 0
    }

    private fun findNode(
            root: AccessibilityNodeInfo,
            resourceId: String?,
            text: String?,
            contentDesc: String?,
            className: String?,
            index: Int,
    ): AccessibilityNodeInfo? {
        fun matches(node: AccessibilityNodeInfo): Boolean {
            val id = node.viewIdResourceName?.trim().orEmpty()
            val clsFull = node.className?.toString()?.trim().orEmpty()
            val clsShort = clsFull.substringAfterLast('.')
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()

            if (!resourceId.isNullOrBlank()) {
                if (id.isBlank()) return false
                if (!id.endsWith(resourceId)) return false
            }
            if (!className.isNullOrBlank()) {
                if (clsFull != className && clsShort != className) return false
            }
            if (!text.isNullOrBlank()) {
                if (t.isBlank()) return false
                // 增强匹配：原始 + 规范化
                val normalizedNodeText = normalizeText(t)
                val normalizedSearchText = normalizeText(text)
                if (!t.contains(text, ignoreCase = true) &&
                                !normalizedNodeText.contains(normalizedSearchText)
                ) {
                    return false
                }
            }
            if (!contentDesc.isNullOrBlank()) {
                if (d.isBlank()) return false
                // 增强匹配：原始 + 规范化
                val normalizedNodeDesc = normalizeText(d)
                val normalizedSearchDesc = normalizeText(contentDesc)
                if (!d.contains(contentDesc, ignoreCase = true) &&
                                !normalizedNodeDesc.contains(normalizedSearchDesc)
                ) {
                    return false
                }
            }
            return true
        }

        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var seen = 0
        var matched = 0
        while (q.isNotEmpty() && seen < 2000) {
            seen++
            val n = q.removeFirst()
            if (matches(n)) {
                if (matched == index.coerceAtLeast(0)) return n
                matched++
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { q.add(it) }
            }
        }
        return null
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        return suspendCancellableCoroutine { cont ->
            val accepted =
                    dispatchGesture(
                            gesture,
                            object : GestureResultCallback() {
                                override fun onCompleted(gestureDescription: GestureDescription?) {
                                    if (cont.isActive) cont.resume(true)
                                }

                                override fun onCancelled(gestureDescription: GestureDescription?) {
                                    if (cont.isActive) cont.resume(false)
                                }
                            },
                            null
                    )
            if (!accepted) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }
}
