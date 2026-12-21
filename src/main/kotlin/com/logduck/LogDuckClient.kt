package com.logduck

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.SocketTimeoutException
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Sends events to LogDuck.
 *
 * ```kotlin
 * val logduck = LogDuckClient(LogDuckOptions(apiKey = "ld_...", source = "checkout-api"))
 * logduck.send(LogDuckEvent(type = "order.placed", subject = "order_9127"))
 * ```
 *
 * One instance is enough for a process — it holds no per-request state and is
 * safe to share between threads.
 *
 * Runs on Java 11+ and on Android with minSdk 26: the public API uses
 * `java.time`.
 */
public class LogDuckClient @JvmOverloads constructor(
    private val options: LogDuckOptions,
    private val transport: LogDuckTransport = HttpUrlConnectionTransport(options.timeout),
    private val logger: LogDuckLogger = StderrLogger,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val userAgent = "LogDuck-Kotlin/$SDK_VERSION"

    // Not tied to any caller: attempts run here so a caller can stop waiting
    // for one (timeout, cancellation) without being held by a blocking socket,
    // and sendAsync's futures live here. A SupervisorJob, so one failure does
    // not cancel the rest.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val json = Json {
        // A field the server adds later must not break an older client.
        ignoreUnknownKeys = true
    }

    init {
        if (options.apiKey.isEmpty()) {
            logger.warn("API key is not configured - all requests will fail", null)
        }
        if (options.source.isEmpty()) {
            logger.warn("source is not configured - all requests will fail", null)
        }
    }

    /**
     * Checks the configuration without sending anything.
     *
     * Returns `false` and logs a warning for each problem, which makes it
     * useful as a startup assertion.
     */
    public fun validateConfiguration(): Boolean {
        var valid = true

        if (options.apiKey.isEmpty()) {
            logger.warn("validation failed: API key is not configured", null)
            valid = false
        } else if (!options.apiKey.startsWith("ld_")) {
            logger.warn("validation failed: API key must start with 'ld_'", null)
            valid = false
        }

        if (options.source.isEmpty()) {
            logger.warn("validation failed: source is not configured", null)
            valid = false
        } else if (options.source.length > SOURCE_LIMIT) {
            logger.warn("validation failed: source exceeds $SOURCE_LIMIT characters", null)
            valid = false
        }

        return valid
    }

    /**
     * Sends one event.
     *
     * Returns the created event, or `null` when the send failed and
     * [LogDuckOptions.throwOnError] is off (the default) — in that mode
     * nothing about the event or the network makes it throw. Cancelling the
     * calling coroutine cancels the send and propagates as cancellation.
     */
    public suspend fun send(event: LogDuckEvent): LogDuckResponse? {
        validate(event)?.let { problem ->
            return fail(LogDuckException(problem, status = 400), "validation failed: $problem")
        }

        // Building the body runs caller-supplied data through the encoder, so
        // whatever it throws belongs on the failure path, not in the caller.
        val body = try {
            encode(event)
        } catch (error: Exception) {
            return fail(
                LogDuckException("Could not encode the event: ${error.message}", status = 400, cause = error),
                "validation failed: could not encode the event: ${error.message}",
            )
        } ?: return fail(
            LogDuckException("data exceeds $DATA_BYTES_LIMIT bytes as JSON", status = 400),
            "validation failed: data exceeds $DATA_BYTES_LIMIT bytes as JSON",
        )

        // One key for the whole call, reused across retries: that is what makes
        // a retry safe, since the server deduplicates on it.
        val request = TransportRequest(
            url = "${options.baseUrl.trimEnd('/')}/v1/events",
            headers = mapOf(
                "Content-Type" to "application/json",
                "X-API-Key" to options.apiKey,
                // The server requires 16-36 characters of [A-Za-z0-9_-]. A UUID
                // is 36 with hyphens, so it fits exactly.
                "Idempotency-Key" to UUID.randomUUID().toString(),
                "User-Agent" to userAgent,
            ),
            body = body,
        )

        val maxAttempts = if (options.retryEnabled) 2 else 1

        for (attempt in 1..maxAttempts) {
            val response = try {
                perform(request)
            } catch (error: Exception) {
                // A cancelled caller surfaces here as a CancellationException;
                // that is not a network failure and must not be reported as one.
                currentCoroutineContext().ensureActive()
                when (
                    val decision =
                        RetryPolicy.decideTransportFailure(error, attempt, maxAttempts)
                ) {
                    is RetryDecision.Retry -> {
                        logger.warn(decision.reason, null)
                        delay(decision.delay.toMillis())
                        continue
                    }
                    is RetryDecision.Fail -> return fail(decision.error, decision.warning)
                    RetryDecision.Succeed -> error("a transport failure cannot succeed")
                }
            }

            val decision = RetryPolicy.decide(
                status = response.status,
                retryAfterHeader = response.header("Retry-After"),
                body = response.body,
                attempt = attempt,
                maxAttempts = maxAttempts,
                maxRetryDelay = options.maxRetryDelay,
            )

            when (decision) {
                RetryDecision.Succeed -> return parse(response.body, response.status)
                is RetryDecision.Retry -> {
                    logger.warn(decision.reason, null)
                    delay(decision.delay.toMillis())
                }
                is RetryDecision.Fail -> return fail(decision.error, decision.warning)
            }
        }

        return null
    }

    /**
     * Blocking [send], for Java callers and anywhere without a coroutine scope.
     *
     * Blocks the calling thread for up to about twice [LogDuckOptions.timeout]
     * plus a second when the first attempt fails, so keep it off a UI thread;
     * [sendAsync] does not block.
     */
    public fun sendBlocking(event: LogDuckEvent): LogDuckResponse? = runBlocking { send(event) }

    /**
     * [send] for Java callers who must not block: the future completes with
     * the result (`null` on failure, as [send]), or exceptionally with a
     * [LogDuckException] when [LogDuckOptions.throwOnError] is on. Cancelling
     * the future cancels the send.
     */
    public fun sendAsync(event: LogDuckEvent): CompletableFuture<LogDuckResponse?> =
        scope.future { send(event) }

    /**
     * One attempt, bounded by [LogDuckOptions.timeout] in total.
     *
     * The transport is blocking and cannot be interrupted, so it runs on
     * [dispatcher] outside the caller's job, and the caller waits on it only
     * as long as the timeout — or until it is cancelled. An attempt left
     * behind finishes on its own, bounded by the transport's own timeouts.
     *
     * The timeout is measured on [dispatcher], so it is wall-clock time even
     * when the caller runs under a virtual-time test scheduler.
     */
    private suspend fun perform(request: TransportRequest): TransportResponse =
        withContext(dispatcher) {
            val attempt = scope.async { transport.perform(request) }
            withTimeoutOrNull(options.timeout.toMillis()) { attempt.await() }
                ?: run {
                    attempt.cancel()
                    throw SocketTimeoutException("request timed out after ${options.timeout.toMillis()} ms")
                }
        }

    // -- request construction ------------------------------------------------

    private fun validate(event: LogDuckEvent): String? = when {
        event.type.isBlank() -> "type is required"
        event.type.length > TYPE_LIMIT -> "type exceeds $TYPE_LIMIT characters"
        options.source.isEmpty() -> "source is not configured"
        options.source.length > SOURCE_LIMIT -> "source exceeds $SOURCE_LIMIT characters"
        (event.subject?.length ?: 0) > SUBJECT_LIMIT ->
            "subject exceeds $SUBJECT_LIMIT characters"
        (event.sessionId?.length ?: 0) > SESSION_ID_LIMIT ->
            "sessionId exceeds $SESSION_ID_LIMIT characters"
        (event.message?.length ?: 0) > MESSAGE_LIMIT ->
            "message exceeds $MESSAGE_LIMIT characters"
        (event.emoji?.length ?: 0) > EMOJI_LIMIT -> "emoji exceeds $EMOJI_LIMIT characters"
        else -> null
    }

    /**
     * Absent fields are omitted rather than sent as null, so the payload stays
     * honest about what the caller actually set.
     */
    /** The request body, or `null` when [LogDuckEvent.data] is over the server's limit. */
    private fun encode(event: LogDuckEvent): String? {
        val data = event.data?.toJsonElement()
        if (data != null) {
            // The server measures compact JSON in UTF-8, which is what this is.
            val bytes = json.encodeToString(JsonElement.serializer(), data).toByteArray(Charsets.UTF_8).size
            if (bytes > DATA_BYTES_LIMIT) return null
        }
        return json.encodeToString(JsonObject.serializer(), payload(event, data))
    }

    private fun payload(event: LogDuckEvent, data: JsonElement?): JsonObject = buildMap {
        put("type", JsonPrimitive(event.type))
        put("source", JsonPrimitive(options.source))
        event.subject?.let { put("subject", JsonPrimitive(it)) }
        // Lowercase on the wire: a CloudEvents extension attribute name must be
        // lowercase alphanumeric, and the server discards what it does not
        // recognise rather than erroring.
        event.sessionId?.let { put("sessionid", JsonPrimitive(it)) }
        event.message?.let { put("message", JsonPrimitive(it)) }
        event.time?.let { put("time", JsonPrimitive(ISO_INSTANT.format(it))) }
        data?.let { put("data", it) }
        event.emoji?.let { put("emoji", JsonPrimitive(it)) }
    }.let(::JsonObject)

    // -- outcomes ------------------------------------------------------------

    private fun parse(body: String, status: Int): LogDuckResponse? = try {
        json.decodeFromString(LogDuckResponse.serializer(), body)
    } catch (error: Exception) {
        fail(
            LogDuckException("Failed to parse response", status = status, body = body, cause = error),
            "event failed: could not parse response",
        )
    }

    /** Throw or warn-and-return-null, depending on [LogDuckOptions.throwOnError]. */
    private fun fail(error: LogDuckException, warning: String): LogDuckResponse? {
        if (options.throwOnError) throw error
        logger.warn(warning, error)
        return null
    }

    internal companion object {
        /**
         * Goes out in the User-Agent of every request. The release workflow
         * checks the git tag against it and refuses to publish on a mismatch,
         * so the traffic cannot lie about which build sent it.
         */
        const val SDK_VERSION: String = "1.2.0"

        const val TYPE_LIMIT = 100
        const val SOURCE_LIMIT = 200
        const val SUBJECT_LIMIT = 500
        const val SESSION_ID_LIMIT = 256
        const val MESSAGE_LIMIT = 500
        const val EMOJI_LIMIT = 10

        /** The server's cap on `data`, as compact UTF-8 JSON (56 KiB). */
        const val DATA_BYTES_LIMIT = 57_344

        private val ISO_INSTANT: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT
    }
}
