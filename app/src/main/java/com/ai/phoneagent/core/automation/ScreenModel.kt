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
package com.ai.phoneagent.core.automation

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 结构化屏幕模型 — 模型可对元素进行 ID 寻址，而不是依赖原始无障碍树。
 *
 * 设计参考参考实现 [a11y.ScreenFormat]：稳定 ID、fingerprint 防对错靶、
 * 预算截断、`+` 标记新元素。
 */

/** 模型读到的一个元素：[id] 即操作入口，[fingerprint] 操作前再次校验。 */
data class ScreenElement(
    val id: Int,
    val label: String,
    val role: String,
    val fullText: String,
    val fingerprint: String,
    val bounds: Rect?,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val checkable: Boolean,
    val scrollable: Boolean,
    val viewId: String?,
    val sensitiveWord: String?,
)

/** 一次结构化屏幕读取：紧凑文本（直接给模型）+ 可操作的元素列表。 */
data class ScreenSnapshot(
    val screenId: String,
    val appLabel: String?,
    val text: String,
    val elements: List<ScreenElement>,
    /** 本快照全部观察键，交给下一轮用于 `+` 标记。 */
    val keys: Set<String>,
    val poorTree: Boolean,
    val hidden: Int,
) {
    fun element(id: Int): ScreenElement? =
            elements.getOrNull(id - 1)?.takeIf { it.id == id } ?: elements.firstOrNull { it.id == id }
}

/** 屏幕文本截断配置。 */
object ScreenTextCaps {
    const val LABEL_CAP = 60
    const val FULL_CAP = 300
    const val CHAR_BUDGET = 3000
}

/** 屏幕号：主屏 sN，后台虚拟屏 bN。 */
fun screenId(background: Boolean, index: Int): String = if (background) "b$index" else "s$index"

/** 将无障碍树折叠为结构化屏幕快照（参考 [ScreenFormat.format] 的设计）。 */
fun buildScreenSnapshot(
    root: AccessibilityNodeInfo?,
    screenId: String,
    appLabel: String?,
    packageName: String?,
    screenWidth: Int,
    screenHeight: Int,
    keyboardShown: Boolean?,
    previousKeys: Set<String>?,
    sensitiveWords: List<String>,
    charBudget: Int = ScreenTextCaps.CHAR_BUDGET,
): ScreenSnapshot {
    val walker = TreeWalker()
    walker.collect(root)
    val items = walker.items.sortedWith(compareBy({ it.bounds?.top ?: 0 }, { it.bounds?.left ?: 0 }, { -(it.bounds?.height() ?: 0) }))
    if (items.isEmpty()) {
        return ScreenSnapshot(screenId, appLabel, "(没有可读的元素)", emptyList(), emptySet(), poorTree = true, hidden = 0)
    }
    val keys = items.mapTo(mutableSetOf()) { it.observationKey() }
    val all = items.mapIndexed { i, item -> item.toElement(i + 1, previousKeys) }
    val (text, hidden, visible) = render(all, appLabel, packageName ?: "", screenWidth, screenHeight, keyboardShown, charBudget)
    val poorTree = items.size <= 4 || items.any { it.password }
    return ScreenSnapshot(screenId, appLabel, text, visible, keys, poorTree, hidden)
}

/** 走一遍无障碍树，折叠布局节点，保留文本/交互节点。 */
private class TreeWalker {
    val items = mutableListOf<Item>()

    fun collect(root: AccessibilityNodeInfo?) {
        if (root == null) return
        walk(root, depth = 0)
    }

    private fun walk(node: AccessibilityNodeInfo, depth: Int) {
        if (depth > 24) return
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val bounds = Rect()
            child.getBoundsInScreen(bounds)
            val text = nodeText(child)
            if (child.isClickable || child.isFocusable || child.isEditable || child.isLongClickable || text.isNotBlank()) {
                items += Item(
                    bounds = bounds,
                    role = roleOf(child),
                    label = clip(labelText(child), ScreenTextCaps.FULL_CAP),
                    fullText = clip(text, ScreenTextCaps.FULL_CAP),
                    clickable = child.isClickable,
                    longClickable = child.isLongClickable,
                    editable = child.isEditable,
                    password = child.isPassword,
                    checkable = child.isCheckable,
                    scrollable = child.isScrollable,
                    viewId = child.viewIdResourceName,
                )
            }
            walk(child, depth + 1)
        }
    }

    private fun nodeText(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text, node.contentDescription).joinToString(" ")

    private fun labelText(node: AccessibilityNodeInfo): String =
        listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).firstOrNull { it.isNotBlank() } ?: ""

    private fun roleOf(node: AccessibilityNodeInfo): String = when {
        node.isPassword || node.isEditable -> "输入框"
        node.isCheckable || node.isSelected -> "标签"
        node.isScrollable -> "列表"
        node.isClickable -> "按钮"
        node.text != null || node.contentDescription != null -> "文本"
        else -> ""
    }

    private fun clip(text: String, cap: Int): String = text.take(cap)
}

/** 模型看到的一条元素（含脱敏）。 */
private class Item(
    val bounds: Rect?,
    val role: String,
    val label: String,
    val fullText: String,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val password: Boolean,
    val checkable: Boolean,
    val scrollable: Boolean,
    val viewId: String?,
) {
    fun observationKey(): String = buildString {
        append("w|")
        append(bounds?.let { "l=${it.left},t=${it.top},r=${it.right},b=${it.bottom}" } ?: "")
        append("|").append(role)
        append("|").append(label)
        viewId?.let { append("|").append(it.take(40)) }
    }

    fun toElement(id: Int, previousKeys: Set<String>?): ScreenElement {
        val shown = if (password) "****" else label
        // `+` 标记“本轮新增”的元素：有上一轮参照、且该元素不在上一轮观察键里。
        val mark = if (previousKeys != null && !previousKeys.contains(observationKey())) "+ " else ""
        return ScreenElement(
            id = id,
            label = buildString {
                append(mark)
                append(shown.take(40))
            }.trim(),
            role = role,
            fullText = fullText,
            fingerprint = observationKey(),
            bounds = bounds,
            clickable = clickable,
            longClickable = longClickable,
            editable = editable,
            password = password,
            checkable = checkable,
            scrollable = scrollable,
            viewId = viewId,
            sensitiveWord = null,
        )
    }
}

/** 紧凑渲染：带预算的文本输出 + 未显示数量。 */
private fun render(
    elements: List<ScreenElement>,
    appLabel: String?,
    packageName: String,
    screenWidth: Int,
    screenHeight: Int,
    keyboardShown: Boolean?,
    charBudget: Int,
): Triple<String, Int, List<ScreenElement>> {
    val orientation = if (screenWidth > screenHeight) "横屏" else "竖屏"
    val kb = when (keyboardShown) {
        true -> "键盘弹出"
        false -> "键盘收起"
        else -> "键盘状态未知"
    }
    // 预算起算：头部计入预算（参考 ScreenFormat 的 charBudget 用法）。
    val appName = appLabel?.takeIf { it.isNotBlank() } ?: packageName.ifBlank { null } ?: "未知应用"
    val header = "屏幕 · $appName · $orientation · $kb · 共"
    val available = charBudget - header.length - 4
    val sb = StringBuilder()
    val visible = mutableListOf<ScreenElement>()
    for (e in elements) {
        val line = "  [${e.id}] ${e.label}\n"
        if (sb.length + line.length > available) break
        visible += e
        sb.append(line)
    }
    val hidden = elements.size - visible.size
    if (hidden > 0) sb.append("更多(隐去").append(hidden).append("项)\n")
    val text = (header + "${visible.size}项\n").trimEnd() + "\n" + sb.toString().trimEnd()
    return Triple(text, hidden, visible)
}
