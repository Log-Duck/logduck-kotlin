package com.logduck

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * What to do about a response.
 *
 * Kept apart from the client so the rules — what counts as retryable, how long
 * to wait, which error to surface — can be tested without any networking.
 */
internal sealed interface RetryDecision {
    /** The response is a 2xx; the caller parses the body. */
    data object Succeed : RetryDecision

    /** Wait, then send the same request again. */
    data class Retry(val delay: Duration, val reason: String) : RetryDecision

    /** Give up. */
    data class Fail(val error: LogDuckException, val warning: String) : RetryDecision
}

internal object RetryPolicy {
    /** Delay before retrying a 5xx or a network failure. */
    val TRANSIENT_RETRY_DELAY: Duration = Duration.ofSeconds(1)

    /**
     * The server rate-limits in fixed one-minute windows, so a missing or
     * unparseable `Retry-After` cannot mean less than a full window. Assume the
     * maximum rather than retrying immediately and adding load to a server that
     * just asked us to back off.
     */
    val RETRY_AFTER_FALLBACK: Duration = Duration.ofSeconds(60)

    fun decide(
        status: Int,
        retryAfterHeader: String?,
        body: String,
        attempt: Int,
        maxAttempts: Int,
        maxRetryDelay: Duration,
    ): RetryDecision {
        if (status in 200..299) return RetryDecision.Succeed

        val error = ServerError.parse(body)

        // The monthly event cap is a 429 too, but nothing clears it before the
        // billing cycle resets: retrying, or waiting a minute and retrying, only
        // adds load. Its Retry-After is the time to that reset, when known.
        if (status == 429 && error.code == LogDuckException.EVENT_CAP_EXCEEDED) {
            val resetsAt = error.resetsAt
            val message = if (resetsAt != null) {
                "Monthly event cap reached for this project; resets at $resetsAt."
            } else {
                "Monthly event cap reached for this project; it resets with the billing cycle."
            }
            return RetryDecision.Fail(
                LogDuckException(
                    message,
                    status,
                    body,
                    parseRetryAfterOrNull(retryAfterHeader),
                    null,
                    error.code,
                ),
                "event dropped: ${message.replaceFirstChar { it.lowercase() }}",
            )
        }

        // 429 is the one 4xx worth retrying: the server tells us when its
        // window resets, and the unchanged Idempotency-Key makes it safe.
        if (status == 429) {
            val retryAfter = parseRetryAfter(retryAfterHeader)
            val seconds = retryAfter.seconds

            if (attempt < maxAttempts && retryAfter <= maxRetryDelay) {
                return RetryDecision.Retry(retryAfter, "rate limited, retrying in ${seconds}s")
            }

            // Out of attempts, or the wait is longer than a caller should be
            // blocked for. Surface retryAfter so the event can be queued.
            return RetryDecision.Fail(
                LogDuckException(
                    "Rate limit exceeded. Retry after ${seconds}s.",
                    status,
                    body,
                    retryAfter,
                    null,
                    error.code,
                ),
                "event dropped: rate limit exceeded, retry after ${seconds}s",
            )
        }

        // Any other 4xx is our fault and will fail identically next time. A
        // 1xx or 3xx is not something a retry changes either.
        if (status < 500) {
            val message = error.message ?: clientErrorMessage(status)
            return RetryDecision.Fail(
                LogDuckException(message, status, body, null, null, error.code),
                "event failed: $message",
            )
        }

        if (attempt < maxAttempts) {
            return RetryDecision.Retry(
                TRANSIENT_RETRY_DELAY,
                "request failed with status $status, retrying",
            )
        }

        val failure = "Request failed with status $status after ${attempts(maxAttempts)}"
        return RetryDecision.Fail(
            LogDuckException(
                error.message?.let { "$it ($failure)" } ?: failure,
                status,
                body,
                null,
                null,
                error.code,
            ),
            "event failed after ${attempts(maxAttempts)}",
        )
    }

    /** Classifies a network failure — no response ever arrived. */
    fun decideTransportFailure(
        error: Throwable,
        attempt: Int,
        maxAttempts: Int,
    ): RetryDecision {
        if (attempt < maxAttempts) {
            return RetryDecision.Retry(
                TRANSIENT_RETRY_DELAY,
                "request failed (${error.message}), retrying",
            )
        }

        return RetryDecision.Fail(
            LogDuckException(
                "${error.message} (after ${attempts(maxAttempts)})",
                cause = error,
            ),
            "event failed after ${attempts(maxAttempts)}: ${error.message}",
        )
    }

    /**
     * How long to wait, from either form the spec allows.
     *
     * `Retry-After` may be delta-seconds or an HTTP-date. Treating the date
     * form as unparseable would fall back to a full minute and delay events
     * that were only seconds from being sendable.
     */
    fun parseRetryAfter(header: String?, now: Instant = Instant.now()): Duration =
        parseRetryAfterOrNull(header, now) ?: RETRY_AFTER_FALLBACK

    /** As [parseRetryAfter], but `null` when the header is missing or unreadable. */
    fun parseRetryAfterOrNull(header: String?, now: Instant = Instant.now()): Duration? {
        val value = header?.trim()
        if (value.isNullOrEmpty()) return null

        value.toLongOrNull()?.let { seconds ->
            return if (seconds > 0) Duration.ofSeconds(seconds) else Duration.ZERO
        }

        return try {
            val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
            val wait = Duration.between(now, date.toInstant())
            if (wait.isNegative) Duration.ZERO else wait
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun attempts(count: Int): String = if (count == 1) "1 attempt" else "$count attempts"

    /** Used only when the response body carries no message of its own. */
    private fun clientErrorMessage(status: Int): String = when (status) {
        400 -> "Validation error"
        401 -> "API key missing, invalid, expired or revoked"
        403 -> "Refused: the project or environment is archived, or this key does not allow this origin"
        413 -> "Payload too large"
        else -> "Request failed with status $status"
    }
}

/**
 * The `error` object of a LogDuck error body:
 * `{"error":{"code":"…","message":"…","details":{…}}}`. Every field is
 * optional, and a body that is not JSON at all (a proxy's HTML page) reads as
 * empty rather than failing.
 */
internal data class ServerError(
    val code: String?,
    val message: String?,
    val resetsAt: String?,
) {
    companion object {
        private val EMPTY = ServerError(null, null, null)

        fun parse(body: String): ServerError {
            if (body.isBlank()) return EMPTY
            val error = try {
                Json.parseToJsonElement(body).jsonObject["error"] as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return EMPTY
            val details = error["details"] as? JsonObject
            return ServerError(
                code = error.text("code"),
                message = error.text("message"),
                resetsAt = details?.text("resetsAt"),
            )
        }

        private fun JsonObject.text(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifBlank { null }
    }
}
