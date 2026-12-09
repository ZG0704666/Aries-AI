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
package com.ai.phoneagent.core.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [SafetyPolicies] 回归测试：deny / confirm / autoApprove 三档语义。 */
class SafetyPoliciesTest {

    @Test
    fun `默认黑名单内的应用_被阻断`() {
        val policies = SafetyPolicies()
        SafetyPolicyStore.current = policies
        assertTrue(SafetyPolicyStore.current.isBlocked("com.android.settings"))
        assertFalse(SafetyPolicyStore.current.isBlocked("com.example.app"))
    }

    @Test
    fun `自定义 deny 列表生效`() {
        val policies = SafetyPolicies(denyPackages = setOf("com.example.bad"), confirmWritePackages = emptySet())
        SafetyPolicyStore.current = policies
        assertTrue(SafetyPolicyStore.current.isBlocked("com.example.bad"))
        assertFalse(SafetyPolicyStore.current.isBlocked("com.example.good"))
    }

    @Test
    fun `confirm 包默认被拦截_autoApprove 打开后放行`() {
        val confirm = SafetyPolicies(denyPackages = emptySet(), confirmWritePackages = setOf("com.tencent.mm"), autoApprove = false)
        val auto = SafetyPolicies(denyPackages = emptySet(), confirmWritePackages = setOf("com.tencent.mm"), autoApprove = true)
        SafetyPolicyStore.current = confirm
        assertFalse(SafetyPolicyStore.current.isBlocked("com.tencent.mm"))
        assertTrue(SafetyPolicyStore.current.needsConfirm("com.tencent.mm"))
        SafetyPolicyStore.current = auto
        assertFalse(SafetyPolicyStore.current.needsConfirm("com.tencent.mm"))
    }

    @Test
    fun `null 目标包_从不拦截`() {
        val policies = SafetyPolicies()
        SafetyPolicyStore.current = policies
        assertFalse(SafetyPolicyStore.current.isBlocked(null))
        assertFalse(SafetyPolicyStore.current.needsConfirm(null))
    }
}
