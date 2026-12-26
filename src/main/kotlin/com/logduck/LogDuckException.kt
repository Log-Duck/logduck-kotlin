package com.logduck

import java.time.Duration

/**
 * Thrown when a request fails and the client's `throwOnError` is on.
 *
 * When it is not (the default), the same object is passed to the configured
 * logger so the detail is still available.
 */
public class LogDuckException @JvmOverloads constructor(
    message: String,
    /** HTTP status, or `null` when the request never got a response. */
    public val status: Int? = null,
    /** Raw response body, when there was one. */
    public val body: String? = null,
    /**
     * Set on a 429: how long the server asked us to wait.
     *
     * Present so the application can queue the event and send it later rather
     * than drop it — the client itself refuses to block for a full rate-limit
     * window. On [EVENT_CAP_EXCEEDED] it is the time until the billing cycle
     * resets, and `null` when the server did not say.
     */
    public val retryAfter: Duration? = null,
    /**
     * The server's error code from the response body, e.g. `VALIDATION_ERROR`
     * or [EVENT_CAP_EXCEEDED]. `null` when no response arrived or the body
     * carried none.
     */
    public val code: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause) {

    public companion object {
        /**
         * The project has used its monthly event allowance. Nothing is accepted
         * until the billing cycle resets, so the client never retries it.
         */
        public const val EVENT_CAP_EXCEEDED: String = "EVENT_CAP_EXCEEDED"

        /**
         * The request body is over the server's 64 KiB. Raised locally, before
         * anything is sent, with a [status] of 413.
         */
        public const val PAYLOAD_TOO_LARGE: String = "PAYLOAD_TOO_LARGE"
    }
}
