package com.ai.phoneagent.core.automation

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenStabilityTest {
    @Test fun `captures an event emitted before the wait and exits after quiet time`() = runTest {
        val settled = awaitScreenChange(10, 1_400, 90, { 11 }, { true }, { testScheduler.currentTime })
        assertTrue(settled)
        assertEquals(100L, testScheduler.currentTime)
    }

    @Test fun `does not accept an old frame after display ownership is lost`() = runTest {
        val settled = awaitScreenChange(10, 1_400, 0, { 10 }, { testScheduler.currentTime < 50 }, { testScheduler.currentTime })
        assertFalse(settled)
        assertEquals(50L, testScheduler.currentTime)
    }

    @Test fun `stopping cancels stabilization before any further observation`() = runTest {
        var reads = 0
        val job = launch {
            awaitScreenChange(10, 1_400, 90, { reads++; 10 }, { true }, { testScheduler.currentTime })
        }
        delay(10)
        job.cancelAndJoin()
        assertEquals(1, reads)
    }
}
