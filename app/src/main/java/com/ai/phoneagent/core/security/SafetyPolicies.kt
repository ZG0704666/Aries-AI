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

/**
 * 自动化安全策略 — 借鉴参考项目 [phone.SafetyGate] + [phone.SafetyRules]。
 *
 * 每个包名有三档：deny（屏蔽）、confirm（请求用户确认，除非 autoApprove）、none（允许）。
 */
data class SafetyPolicies(
    val denyPackages: Set<String> = DEFAULT_DENY,
    val confirmWritePackages: Set<String> = DEFAULT_CONFIRM_WRITES,
    val autoApprove: Boolean = false,
) {
    companion object {
        /** 默认拒绝的应用：系统核心（授权、安全中心、快捷指令）与设置页。 */
        val DEFAULT_DENY = setOf(
            "com.android.settings",
            "com.android.systemui",
            "com.android.phone",
            "com.android.contacts",
            "com.android.dialer",
            "com.android.providers.telephony",
            "com.miui.securitycenter",
            "com.netease.mail.security",
        )

        /** 默认写入需要确认的应用：短信、聊天工具。 */
        val DEFAULT_CONFIRM_WRITES = setOf(
            "com.tencent.mm",
            "com.tencent.mobileqq",
        )
    }

    /** deny 档：直接阻断。 */
    fun isBlocked(targetPackage: String?): Boolean =
            targetPackage != null && targetPackage in denyPackages

    fun needsConfirm(targetPackage: String?): Boolean =
            targetPackage != null && !autoApprove && targetPackage in confirmWritePackages
}

/** 策略全局可变入口（AutomationViewModel 配置，ActionExecutor 消费）。 */
object SafetyPolicyStore {
    @Volatile var current: SafetyPolicies = SafetyPolicies()
        set
}
