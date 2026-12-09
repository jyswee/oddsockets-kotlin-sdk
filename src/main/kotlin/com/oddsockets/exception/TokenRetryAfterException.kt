package com.oddsockets.exception

/**
 * Thrown (or set as a cause) by a token provider to signal how long the SDK
 * should wait before retrying a failed mint, mirroring an HTTP 429
 * Retry-After header. The SDK honors it when re-arming the token refresh
 * loop; without it, retries fall back to a 30s delay. (FEAT-2026-1004-0110)
 *
 * @property retryAfterSeconds the requested retry delay in seconds
 */
class TokenRetryAfterException(
    message: String,
    val retryAfterSeconds: Int,
    cause: Throwable? = null
) : Exception(message, cause)
