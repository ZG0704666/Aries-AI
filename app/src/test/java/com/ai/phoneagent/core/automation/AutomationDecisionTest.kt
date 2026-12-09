package com.ai.phoneagent.core.automation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutomationDecisionTest {
    @Test fun `retry allowance is shared by initial request and repair`() = runTest {
        val decision = AutomationDecision(cloud = true, nowMs = { testScheduler.currentTime })
        var calls = 0
        val error = AutomationRequestFailure(retryable = true, retryAfterMs = 10, message = "retry")
        assertEquals("ok", decision.request { if (calls++ == 0) throw error else "ok" }.getOrThrow())
        assertTrue(decision.request { calls++; throw error }.isFailure)
        assertEquals(3, calls)
    }

    @Test fun `a retry beyond the shared deadline is skipped`() = runTest {
        val decision = AutomationDecision(cloud = true, nowMs = { testScheduler.currentTime })
        var calls = 0
        val result = decision.request {
            calls++
            throw AutomationRequestFailure(retryable = true, retryAfterMs = 46_000, message = "busy")
        }
        assertTrue(result.isFailure)
        assertEquals(1, calls)
    }
    @Test fun `a repair gets only the time left over from the first request`() = runTest {
        val decision = AutomationDecision(cloud = true, nowMs = { testScheduler.currentTime })
        assertEquals("initial", decision.request { delay(40_000); "initial" }.getOrThrow())
        assertTrue(decision.claimRepair())
        assertTrue(decision.request { awaitCancellation() }.isFailure)
        assertEquals(45_000L, testScheduler.currentTime)
        assertTrue(!decision.claimRepair())
    }
}
