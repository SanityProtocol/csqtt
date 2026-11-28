package com.csqtt.client

import kotlinx.coroutines.delay

internal class VkRequestPacer(
    private val intervalMs: Long,
    private val nowMs: () -> Long,
    private val sleepMs: suspend (Long) -> Unit,
) {
    private var nextRequestAtMs = 0L

    suspend fun awaitRequestSlot() {
        val waitMs = nextRequestAtMs - nowMs()
        if (waitMs > 0) sleepMs(waitMs)
        nextRequestAtMs = nowMs() + intervalMs
    }
}

/**
 * One call asked of VK, again while that can help: not once VK has said the account cannot be used ([VkRefusal]) — a
 * dead token, an account to confirm or a blocked page answers the same the next time.
 */
internal suspend fun <T> runVkCallAttempts(
    request: suspend () -> VkApiResult<T>,
): VkApiResult<T> {
    var result: VkApiResult<T> = VkApiResult.Failed("not attempted")
    var attempts = 0
    while (attempts < CsqttConstants.VkAutoHash.AUTO_CALL_MAX_ATTEMPTS) {
        attempts++
        result = request()
        if (result is VkApiResult.Ok<*>) break
        if (result is VkApiResult.ApiError) {
            if (VkRefusal.of(result.code) != null) break
            if (result.code == 6) {
                delay(1000L)
            }
        }
    }
    return result
}
