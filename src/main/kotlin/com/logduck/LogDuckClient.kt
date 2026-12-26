package com.logduck

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import java.net.URI
import java.net.URISyntaxException
import java.time.Duration
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Sends events to LogDuck.
 *
 * ```kotlin
 * val logduck = LogDuckClient(apiKey = "ld_...", source = "checkout-api")
 * logduck.send(LogDuckEvent(type = "order.placed", subject = "order_9127"))
 * ```
 *
 * One instance is enough for a process — it holds no per-request state and is
 * safe to share between threads.
 *
 * Runs on Java 11+ and on Android with minSdk 26: the public API uses
 * `java.time`.
 *
 * @param apiKey Your LogDuck API key; it starts with `ld_`. Surrounding
 *   whitespace is trimmed. A key that is missing, empty or holds anything but
 *   printable ASCII makes every send fail without a request.
 * @param source The app or service sending events (max 200), attached to every
 *   event.
 * @param userId The user id for events that set none of their own (max 128),
 *   for an app with one signed-in user. Change it with [LogDuckClient.userId].
 *   Leave it unset on a server that handles several users, and set
 *   [LogDuckEvent.userId] on each event instead.
 * @param throwOnError When false, errors are logged and [send] returns `null`;
 *   when true they are thrown as [LogDuckException]. Off by default because a
 *   logging SDK that throws can take down the code it was only meant to observe.
 * @param retryEnabled Retry once on a 5xx, a network error or a rate limit.
 * @param maxRetryDelay The longest to wait before retrying a rate-limited (429)
 *   request. The server may ask for up to 60 seconds; past this cap the client
 *   gives up at once, and the failure carries [LogDuckException.retryAfter] so
 *   the event can be queued.
 * @param timeout The most one attempt may take in total. A send, retry and
 *   waits included, never blocks longer than this plus [maxRetryDelay]. Zero or
 *   negative means no limit. The default transport blocks a thread and cannot
 *   be interrupted: when an attempt times out the caller moves on, but that
 *   thread stays busy until the connection's own timeouts, each set to this
 *   value, end it.
 * @param baseUrl Override only for a self-hosted deployment or in tests. An
 *   absolute https URL; plain http only for localhost, 127.0.0.1 and ::1.
 *   Anything else makes every send fail without a request.
 * @param transport Swap the HTTP layer, mainly for tests.
 * @param logger Where warnings go.
 */
public class LogDuckClient @JvmOverloads constructor(
    apiKey: String?,
    source: String?,
    userId: String? = null,
    private val throwOnError: Boolean = false,
    private val retryEnabled: Boolean = true,
    private val maxRetryDelay: Duration = Duration.ofSeconds(10),
    timeout: Duration = Duration.ofSeconds(30),
    baseUrl: String = "https://api.logduck.com",
    private val transport: LogDuckTransport = HttpUrlConnectionTransport(timeout),
    private val logger: LogDuckLogger = StderrLogger,
) {
    /**
     * The user id for later events that set none of their own: set it at
     * sign-in, and to `null` at sign-out. Not for a server that handles several
     * users, where it would put one person's id on another's events.
     */
    @Volatile
    public var userId: String? = userId

    private val userAgent = "LogDuck-Kotlin/$SDK_VERSION"

    // Not tied to any caller: attempts run here so a caller can stop waiting
    // for one (timeout, cancellation) without being held by a blocking socket,
    // and sendAsync's futures live here. A SupervisorJob, so one failure does
    // not cancel the rest.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Threads of the client's own for the blocking requests: a LogDuck that
    // hangs must not use up the Dispatchers.IO the app shares.
    private val requests = Dispatchers.IO.limitedParallelism(MAX_REQUESTS)

    private val json = Json {
        // A field the server adds later must not break an older client.
        ignoreUnknownKeys = true
    }

    // Trimmed once: a key pasted with a trailing newline would otherwise be
    // refused by the server on every send, or rejected by the HTTP layer as a
    // header injection.
    private val apiKey = apiKey.orEmpty().trim()
    private val source = source.orEmpty()

    /** Why the key cannot be used, or `null`. Never contains the key itself. */
    private val apiKeyProblem: String? = when {
        this.apiKey.isEmpty() -> "API key is not configured"
        this.apiKey.any { it !in ' '..'~' } -> "API key is invalid"
        else -> null
    }

    /** `null` when `baseUrl` is unusable. */
    private val eventsUrl: String? = endpoint(baseUrl, "/v1/events")

    /** Per attempt, in milliseconds; `null` for no limit. */
    private val attemptTimeout: Long? = asLimit(timeout)

    /**
     * The most a whole send may take, retry and waits included: [attemptTimeout]
     * plus [maxRetryDelay]. `null` when attempts are unbounded.
     */
    private val budget: Long? = attemptTimeout?.let { it + millisOf(maxRetryDelay) }

    init {
        apiKeyProblem?.let { logger.warn("$it - all requests will fail", null) }
        if (this.source.isEmpty()) {
            logger.warn("source is not configured - all requests will fail", null)
        }
        if (eventsUrl == null) {
            logger.warn("baseUrl is not an absolute https URL (http only for localhost) - all requests will fail", null)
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

        if (apiKeyProblem != null) {
            logger.warn("validation failed: $apiKeyProblem", null)
            valid = false
        } else if (!apiKey.startsWith("ld_")) {
            logger.warn("validation failed: API key must start with 'ld_'", null)
            valid = false
        }

        if (this.source.isEmpty()) {
            logger.warn("validation failed: source is not configured", null)
            valid = false
        } else if (source.length > SOURCE_LIMIT) {
            logger.warn("validation failed: source exceeds $SOURCE_LIMIT characters", null)
            valid = false
        }

        if ((userId?.length ?: 0) > USER_ID_LIMIT) {
            logger.warn("validation failed: default userId exceeds $USER_ID_LIMIT characters", null)
            valid = false
        }

        if (eventsUrl == null) {
            logger.warn(
                "validation failed: baseUrl is not an absolute https URL (http only for localhost)",
                null,
            )
            valid = false
        }

        return valid
    }

    /**
     * Sends one event.
     *
     * Returns the created event, or `null` when the send failed and
     * `throwOnError` is off (the default) — in that mode
     * nothing about the event or the network makes it throw. Cancelling the
     * calling coroutine cancels the send and propagates as cancellation.
     */
    public suspend fun send(event: LogDuckEvent): LogDuckResponse? {
        // Read once: another thread may change the default during the send.
        val defaultUserId = userId
        validate(event, defaultUserId)?.let { problem ->
            return fail(LogDuckException(problem, status = 400), "validation failed: $problem")
        }

        // Building the body runs caller-supplied data through the encoder, so
        // whatever it throws belongs on the failure path, not in the caller.
        val body = try {
            encode(event, defaultUserId)
        } catch (error: Exception) {
            return fail(
                LogDuckException("Could not encode the event: ${error.message}", status = 400, cause = error),
                "validation failed: could not encode the event: ${error.message}",
            )
        } ?: return fail(
            LogDuckException("data exceeds $DATA_BYTES_LIMIT bytes as JSON", status = 400),
            "validation failed: data exceeds $DATA_BYTES_LIMIT bytes as JSON",
        )

        // The server refuses a body over 64 KiB. Escaping can take one past
        // that even when every field is within its own limit.
        if (body.toByteArray(Charsets.UTF_8).size > BODY_BYTES_LIMIT) {
            return fail(
                LogDuckException(
                    "request body exceeds $BODY_BYTES_LIMIT bytes",
                    status = 413,
                    code = LogDuckException.PAYLOAD_TOO_LARGE,
                ),
                "validation failed: request body exceeds $BODY_BYTES_LIMIT bytes",
            )
        }

        // One key for the whole call, reused across retries: that is what makes
        // a retry safe, since the server deduplicates on it.
        val request = TransportRequest(
            url = eventsUrl!!,
            headers = mapOf(
                "Content-Type" to "application/json",
                "X-API-Key" to apiKey,
                // The server requires 16-36 characters of [A-Za-z0-9_-]. A UUID
                // is 36 with hyphens, so it fits exactly.
                "Idempotency-Key" to UUID.randomUUID().toString(),
                "User-Agent" to userAgent,
            ),
            body = body,
        )

        val maxAttempts = if (retryEnabled) 2 else 1
        val started = System.nanoTime()
        fun elapsed(): Long = (System.nanoTime() - started) / 1_000_000

        // A wait fits when it ends before the budget does, leaving the next
        // attempt some time: that is what keeps a send inside the budget.
        fun fits(wait: Duration): Boolean = budget == null || elapsed() + wait.toMillis() < budget

        for (attempt in 1..maxAttempts) {
            val limit = attemptTimeout?.let { minOf(it, budget!! - elapsed()) }
            val response = try {
                perform(request, limit)
            } catch (error: Exception) {
                // A cancelled caller surfaces here as a CancellationException;
                // that is not a network failure and must not be reported as one.
                currentCoroutineContext().ensureActive()
                var decision = RetryPolicy.decideTransportFailure(error, attempt, maxAttempts)
                if (decision is RetryDecision.Retry && !fits(decision.delay)) {
                    decision = RetryPolicy.decideTransportFailure(error, attempt, attempt)
                }
                when (decision) {
                    is RetryDecision.Retry -> {
                        logger.warn(decision.reason, null)
                        delay(decision.delay.toMillis())
                        continue
                    }
                    is RetryDecision.Fail -> return fail(decision.error, decision.warning)
                    RetryDecision.Succeed -> error("a transport failure cannot succeed")
                }
            }

            fun decide(lastAttempt: Int) = RetryPolicy.decide(
                status = response.status,
                retryAfterHeader = response.header("Retry-After"),
                body = response.body,
                attempt = attempt,
                maxAttempts = lastAttempt,
                maxRetryDelay = maxRetryDelay,
            )

            var decision = decide(maxAttempts)
            // A retry whose wait would outlast the budget is not attempted.
            if (decision is RetryDecision.Retry && !fits(decision.delay)) decision = decide(attempt)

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
     * Blocks the calling thread for at most `timeout` plus `maxRetryDelay`
     * (40 s by default), so keep it off a UI thread; [sendAsync] does not block.
     */
    public fun sendBlocking(event: LogDuckEvent): LogDuckResponse? = runBlocking { send(event) }

    /**
     * [send] for Java callers who must not block: the future completes with
     * the result (`null` on failure, as [send]), or exceptionally with a
     * [LogDuckException] when `throwOnError` is on. Cancelling
     * the future cancels the send. The event and the default user id are read
     * before this returns, so changing either afterwards does not affect it.
     */
    public fun sendAsync(event: LogDuckEvent): CompletableFuture<LogDuckResponse?> =
        scope.future(start = CoroutineStart.UNDISPATCHED) { send(event) }

    /**
     * One attempt, bounded by [limit] milliseconds in total (`null`: no limit).
     *
     * The transport is blocking and cannot be interrupted, so it runs on
     * [requests] outside the caller's job, and the caller waits on it only
     * as long as the timeout — or until it is cancelled. An attempt left
     * behind finishes on its own, bounded by the transport's own timeouts.
     *
     * The timeout is measured on [Dispatchers.Default], which no request
     * blocks. That also makes it wall-clock time when the caller runs under a
     * virtual-time test scheduler.
     */
    private suspend fun perform(request: TransportRequest, limit: Long?): TransportResponse =
        withContext(Dispatchers.Default) {
            val attempt = scope.async(requests) { transport.perform(request) }
            if (limit == null) return@withContext attempt.await()
            // A non-positive limit means the budget is spent: report it as the
            // timeout it is rather than making a request that cannot finish.
            withTimeoutOrNull(maxOf(limit, 1)) { attempt.await() }
                ?: run {
                    attempt.cancel()
                    throw SocketTimeoutException("request timed out after ${maxOf(limit, 1)} ms")
                }
        }

    // -- request construction ------------------------------------------------

    private fun validate(event: LogDuckEvent, defaultUserId: String?): String? = when {
        apiKeyProblem != null -> apiKeyProblem
        eventsUrl == null -> "baseUrl is not an absolute https URL (http only for localhost)"
        event.type.isBlank() -> "type is required"
        event.type.length > TYPE_LIMIT -> "type exceeds $TYPE_LIMIT characters"
        !TYPE_PATTERN.matches(event.type) ->
            "type may contain only letters, digits, underscores and dots, and must start with a letter"
        source.isEmpty() -> "source is not configured"
        source.length > SOURCE_LIMIT -> "source exceeds $SOURCE_LIMIT characters"
        (event.subject?.length ?: 0) > SUBJECT_LIMIT ->
            "subject exceeds $SUBJECT_LIMIT characters"
        (event.sessionId?.length ?: 0) > SESSION_ID_LIMIT ->
            "sessionId exceeds $SESSION_ID_LIMIT characters"
        (event.message?.length ?: 0) > MESSAGE_LIMIT ->
            "message exceeds $MESSAGE_LIMIT characters"
        (event.emoji?.length ?: 0) > EMOJI_LIMIT -> "emoji exceeds $EMOJI_LIMIT characters"
        (event.userId?.length ?: 0) > USER_ID_LIMIT ->
            "userId exceeds $USER_ID_LIMIT characters"
        event.userId == null && (defaultUserId?.length ?: 0) > USER_ID_LIMIT ->
            "default userId exceeds $USER_ID_LIMIT characters"
        else -> locationProblem(event)
    }

    /** What is wrong with where the event says its user is, or `null`. The server's rules. */
    private fun locationProblem(event: LogDuckEvent): String? = when {
        // The format is left to the server: the JDK's parser also resolves host names.
        event.userIp != null && event.userIp.isBlank() -> "userIp must not be blank; leave it out instead"
        event.userCountry != null && !COUNTRY_PATTERN.matches(event.userCountry) ->
            "userCountry must be a two-letter ISO 3166-1 code, e.g. \"NO\""
        else -> placeProblem("userRegion", event.userRegion, event.userCountry)
            ?: placeProblem("userCity", event.userCity, event.userCountry)
            ?: when {
                (event.userLatitude == null) != (event.userLongitude == null) ->
                    "userLatitude and userLongitude must be set together"
                !isWithin(event.userLatitude, 90.0) -> "userLatitude must be between -90 and 90"
                !isWithin(event.userLongitude, 180.0) -> "userLongitude must be between -180 and 180"
                else -> null
            }
    }

    private fun placeProblem(field: String, name: String?, country: String?): String? = when {
        name == null -> null
        name.all { it.isWhitespace() || it in ZERO_WIDTH } -> "$field must not be blank; leave it out instead"
        name.trim().length > PLACE_NAME_LIMIT -> "$field exceeds $PLACE_NAME_LIMIT characters"
        country == null -> "userCountry is required with $field"
        else -> null
    }

    /** False for NaN too. */
    private fun isWithin(degrees: Double?, limit: Double): Boolean =
        degrees == null || (degrees >= -limit && degrees <= limit)

    /** The request body, or `null` when [LogDuckEvent.data] is over the server's limit. */
    private fun encode(event: LogDuckEvent, defaultUserId: String?): String? {
        val data = event.data?.toJsonElement()
        if (data != null) {
            // The server measures compact JSON in UTF-8, which is what this is.
            val bytes = json.encodeToString(JsonElement.serializer(), data).toByteArray(Charsets.UTF_8).size
            if (bytes > DATA_BYTES_LIMIT) return null
        }
        return json.encodeToString(JsonObject.serializer(), payload(event, defaultUserId, data))
    }

    /**
     * Absent fields are omitted rather than sent as null, so the payload stays
     * honest about what the caller actually set.
     */
    private fun payload(event: LogDuckEvent, defaultUserId: String?, data: JsonElement?): JsonObject = buildMap {
        put("type", JsonPrimitive(event.type))
        put("source", JsonPrimitive(source))
        event.subject?.let { put("subject", JsonPrimitive(it)) }
        // Lowercase on the wire: a CloudEvents extension attribute name must be
        // lowercase alphanumeric, and the server discards what it does not
        // recognise rather than erroring.
        event.sessionId?.let { put("sessionid", JsonPrimitive(it)) }
        event.message?.let { put("message", JsonPrimitive(it)) }
        event.time?.let { put("time", JsonPrimitive(ISO_INSTANT.format(it))) }
        data?.let { put("data", it) }
        event.emoji?.let { put("emoji", JsonPrimitive(it)) }
        // Null falls back to the default; empty is how an event says it has no user.
        (event.userId ?: defaultUserId)?.takeIf { it.isNotEmpty() }?.let { put("userid", JsonPrimitive(it)) }
        event.userIp?.let { put("userip", JsonPrimitive(it)) }
        event.userCountry?.let { put("usercountry", JsonPrimitive(it)) }
        event.userRegion?.let { put("userregion", JsonPrimitive(it)) }
        event.userCity?.let { put("usercity", JsonPrimitive(it)) }
        event.userLatitude?.let { put("userlat", JsonPrimitive(coordinate(it))) }
        event.userLongitude?.let { put("userlon", JsonPrimitive(coordinate(it))) }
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

    /** Throw or warn-and-return-null, depending on [throwOnError]. */
    private fun fail(error: LogDuckException, warning: String): LogDuckResponse? {
        if (throwOnError) throw error
        logger.warn(warning, error)
        return null
    }

    internal companion object {
        /**
         * Goes out in the User-Agent of every request. The release workflow
         * checks the git tag against it and refuses to publish on a mismatch,
         * so the traffic cannot lie about which build sent it.
         */
        const val SDK_VERSION: String = "1.2.0-beta.1"

        const val TYPE_LIMIT = 100
        const val SOURCE_LIMIT = 200
        const val SUBJECT_LIMIT = 500
        const val SESSION_ID_LIMIT = 256
        const val MESSAGE_LIMIT = 500
        const val EMOJI_LIMIT = 32
        const val USER_ID_LIMIT = 128
        const val PLACE_NAME_LIMIT = 100

        /** The server's rule for a type, which it lowercases first. */
        private val TYPE_PATTERN = Regex("[A-Za-z][A-Za-z0-9_.]*")
        private val COUNTRY_PATTERN = Regex("[A-Za-z]{2}")

        /** Not white space, but a name made only of these looks empty too. */
        private const val ZERO_WIDTH = "\u200B\u200C\u200D\u2060\uFEFF"

        /**
         * Two decimals, about 1 km: what the server keeps. Rounding here means
         * an exact position never leaves the process. A string because
         * CloudEvents has no decimal type.
         */
        private fun coordinate(degrees: Double): String = String.format(Locale.ROOT, "%.2f", degrees)

        /** The server's cap on `data`, as compact UTF-8 JSON (56 KiB). */
        const val DATA_BYTES_LIMIT = 57_344

        /** The server's cap on the whole request body (64 KiB). */
        const val BODY_BYTES_LIMIT = 65_536

        /** The most requests under way at once; the rest wait their turn, inside their own timeout. */
        private const val MAX_REQUESTS = 64

        private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]", "::1")

        /**
         * [baseUrl] followed by [path], or `null` unless [baseUrl] is an absolute
         * https URL with a host. Plain http is allowed for loopback only, so a
         * key never crosses a network in the clear.
         */
        fun endpoint(baseUrl: String, path: String): String? {
            val uri = try {
                URI(baseUrl.trim())
            } catch (_: URISyntaxException) {
                return null
            }
            val host = uri.host?.lowercase() ?: return null
            val ok = when (uri.scheme?.lowercase()) {
                "https" -> true
                "http" -> host in LOOPBACK
                else -> false
            }
            return if (ok) "${baseUrl.trim().trimEnd('/')}$path" else null
        }

        /** [value] in milliseconds: 0 when negative, saturated rather than overflowing. */
        fun millisOf(value: Duration): Long = when {
            value.isNegative -> 0
            value.seconds >= Int.MAX_VALUE -> Int.MAX_VALUE.toLong() * 1000
            else -> value.toMillis()
        }

        /** A usable limit in milliseconds, or `null` for none (zero, negative or too long), as .NET. */
        fun asLimit(value: Duration): Long? {
            if (value.isNegative || value.isZero) return null
            val millis = try {
                value.toMillis()
            } catch (_: ArithmeticException) {
                return null
            }
            return if (millis in 1 until Int.MAX_VALUE) millis else null
        }

        private val ISO_INSTANT: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT
    }
}
