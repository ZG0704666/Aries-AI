package com.ai.phoneagent.core.automation

import com.ai.phoneagent.net.ChatRequestMessage
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface AutomationModel {
    suspend fun request(messages: List<ChatRequestMessage>): String
}

internal class AutomationRequestFailure(
    val retryable: Boolean,
    val retryAfterMs: Long? = null,
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

internal class AutomationDecision(
    private val cloud: Boolean,
    private val nowMs: () -> Long,
) {
    private val deadline = nowMs() + 45_000L
    private var retryAvailable = true
    private var repairAvailable = true

    fun claimRepair(): Boolean = repairAvailable.also { repairAvailable = false }

    suspend fun request(send: suspend () -> String): Result<String> {
        if (!cloud) return attempt(send)
        val remaining = deadline - nowMs()
        if (remaining <= 0) return timedOut()
        return withTimeoutOrNull(remaining) {
            val result = attempt(send)
            val error = result.exceptionOrNull() as? AutomationRequestFailure
            val retryDelay = error?.retryAfterMs ?: 700L
            if (error?.retryable == true && retryAvailable && retryDelay < deadline - nowMs()) {
                retryAvailable = false
                delay(retryDelay)
                attempt(send)
            } else result
        } ?: timedOut()
    }

    private suspend fun attempt(send: suspend () -> String): Result<String> = try {
        Result.success(send())
    } catch (error: CancellationException) {
        throw error
    } catch (error: IOException) {
        Result.failure(error)
    }

    private fun timedOut(): Result<String> = Result.failure(IOException("模型决策超过 45 秒"))
}
