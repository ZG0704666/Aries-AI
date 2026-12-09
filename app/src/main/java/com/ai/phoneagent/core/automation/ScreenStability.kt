package com.ai.phoneagent.core.automation

import android.os.SystemClock
import kotlinx.coroutines.delay

internal suspend fun awaitScreenChange(
    baseline: Long,
    timeoutMs: Long,
    quietMs: Long,
    current: () -> Long,
    active: () -> Boolean,
    now: () -> Long = SystemClock::uptimeMillis,
): Boolean {
    val deadline = now() + timeoutMs
    var latest = baseline
    var changedAt = now()
    while (active()) {
        val value = current()
        val time = now()
        if (value > latest) {
            latest = value
            changedAt = time
        }
        if (latest > baseline && time - changedAt >= quietMs) return true
        if (time >= deadline) return false
        delay(minOf(25, deadline - time))
    }
    return false
}
