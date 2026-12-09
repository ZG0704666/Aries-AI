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

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * [buildScreenSnapshot] 回归测试：元素 ID 稳定、fingerprint 抗对错靶、`+` 标记新元素。
 *
 * 注意：真实 [AccessibilityNodeInfo.addChild] 只接受 View；Robolectric 的 shadow
 * 提供 `addChild(AccessibilityNodeInfo)`，这里用它构造测试树。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ScreenModelBuilderTest {

    private fun node(
        text: String? = null,
        bounds: Rect?,
        clickable: Boolean = false,
        password: Boolean = false,
        editable: Boolean = false,
    ): AccessibilityNodeInfo =
        AccessibilityNodeInfo().apply {
            this.text = text
            if (bounds != null) setBoundsInScreen(bounds)
            this.isClickable = clickable
            this.isPassword = password
            this.isEditable = editable
            className = "android.widget.TextView"
        }

    /** 把 [children] 逐个挂到 [root] 上（通过 shadow，真实 API 只接受 View）。 */
    private fun tree(root: AccessibilityNodeInfo, children: List<AccessibilityNodeInfo>): AccessibilityNodeInfo {
        children.forEach { shadowOf(root).addChild(it) }
        return root
    }

    @Test
    fun `折叠布局节点保留交互与文本节点并编号`() {
        val root = tree(
            node(bounds = Rect(0, 0, 1080, 1920)),
            listOf(
                node(bounds = Rect(0, 200, 1080, 300), clickable = true),
                node(bounds = Rect(0, 400, 1080, 500), text = "你好世界"),
            ),
        )
        val snap = buildScreenSnapshot(root, "s1", null, null, 1080, 1920, null, null, emptyList())
        assertEquals(2, snap.elements.size)
        assertEquals("按钮", snap.elements[0].role)
        assertEquals("你好世界", snap.elements[1].label.take(4))
        assertTrue(snap.text.contains("[1]"))
        assertTrue(snap.text.contains("[2]"))
        assertEquals(2, snap.keys.size)
    }

    @Test
    fun `相同坐标的元素fingerprint一致第二轮无加号标记`() {
        fun makeRoot(label: String): AccessibilityNodeInfo = tree(
            node(bounds = Rect(0, 0, 1080, 1920)),
            listOf(node(bounds = Rect(0, 100, 800, 140), clickable = true, text = label)),
        )
        val first = buildScreenSnapshot(makeRoot("开始"), "s1", null, null, 1080, 1920, null, null, emptyList())
        assertEquals(1, first.elements.size)
        assertTrue(!first.text.contains("+"))
        val second = buildScreenSnapshot(makeRoot("开始"), "s1", null, null, 1080, 1920, null, first.keys, emptyList())
        assertEquals(first.elements.single().fingerprint, second.elements.single().fingerprint)
        assertTrue(!second.text.contains("+"))
    }

    @Test
    fun `元素新增第二轮标记加号`() {
        val rootA = tree(node(bounds = Rect(0, 0, 1080, 1920)), emptyList())
        val snapA = buildScreenSnapshot(rootA, "s1", null, null, 1080, 1920, null, null, emptyList())
        val rootB = tree(
            node(bounds = Rect(0, 0, 1080, 1920)),
            listOf(node(bounds = Rect(0, 100, 500, 140), clickable = true, text = "新元素")),
        )
        val snapB = buildScreenSnapshot(rootB, "s1", null, null, 1080, 1920, null, snapA.keys, emptyList())
        assertTrue(snapB.text.contains("+"))
    }

    @Test
    fun `坐标变化fingerprint不同`() {
        fun root(top: Int): AccessibilityNodeInfo = tree(
            node(bounds = Rect(0, 0, 1080, 1920)),
            listOf(node(bounds = Rect(10, top, 200, top + 40), clickable = true, text = "开始")),
        )
        val snapA = buildScreenSnapshot(root(100), "s1", null, null, 1080, 1920, null, null, emptyList())
        val snapB = buildScreenSnapshot(root(101), "s1", null, null, 1080, 1920, null, snapA.keys, emptyList())
        assertNotEquals(snapA.elements.single().fingerprint, snapB.elements.single().fingerprint)
    }

    @Test
    fun `无应用名时回退未知应用`() {
        val root = tree(node(bounds = Rect(0, 0, 1080, 1920)), listOf(node(bounds = Rect(0, 100, 800, 140), clickable = true, text = "x")))
        val snap = buildScreenSnapshot(root, "s1", appLabel = null, packageName = "", screenWidth = 1080, screenHeight = 1920, keyboardShown = null, previousKeys = null, sensitiveWords = emptyList())
        assertTrue(snap.text.contains("未知应用"))
    }

    @Test
    fun `空树返回没有可读元素`() {
        val snap = buildScreenSnapshot(null, "s1", null, null, 1080, 1920, null, null, emptyList())
        assertTrue(snap.elements.isEmpty())
        assertEquals("s1", snap.screenId)
        assertNotNull(snap.text)
    }

    @Test
    fun `预算截断不超出字符预算`() {
        var root = node(bounds = Rect(0, 0, 1080, 1920))
        for (i in 0 until 400) {
            shadowOf(root).addChild(node(bounds = Rect(0, i * 5, 1080, i * 5 + 4), clickable = true, text = "元素编号#$i 内容填充"))
        }
        val snap = buildScreenSnapshot(root, "s1", null, null, 1080, 1920, null, null, emptyList())
        assertTrue(snap.text.length <= ScreenTextCaps.CHAR_BUDGET + 200)
        assertTrue(snap.hidden > 0)
    }
}
