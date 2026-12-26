package com.logduck

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A transport that answers from a script and records what it was asked to send. */
private class FakeTransport(replies: List<Reply>) : LogDuckTransport {
    sealed interface Reply {
        data class Http(
            val status: Int,
            val body: String = "{}",
            val headers: Map<String, String> = emptyMap(),
        ) : Reply

        data class Failure(val error: Exception) : Reply
    }

    private val queue = replies.toMutableList()
    val requests = mutableListOf<TransportRequest>()

    val callCount: Int get() = requests.size

    override fun perform(request: TransportRequest): TransportResponse {
        requests += request
        // The last scripted reply repeats, so a test asserting "never retries"
        // does not have to know how many attempts it is guarding against.
        val reply = if (queue.size > 1) queue.removeAt(0) else queue[0]

        return when (reply) {
            is Reply.Failure -> throw reply.error
            is Reply.Http -> TransportResponse(reply.status, reply.body, reply.headers)
        }
    }

    companion object {
        fun ok() = Reply.Http(
            200,
            """{"success":true,"eventId":"evt_1","time":"2026-08-02T09:00:00.000Z"}""",
        )

        fun status(code: Int, headers: Map<String, String> = emptyMap()) =
            Reply.Http(code, "{}", headers)

        fun failure() = Reply.Failure(IOException("connection refused"))
    }
}

/** Discards warnings so the test output stays readable. */
private val silent = LogDuckLogger { _, _ -> }

class LogDuckClientTest {

    private fun client(
        transport: FakeTransport,
        throwOnError: Boolean = false,
        retryEnabled: Boolean = true,
        // Zero by default so a rate-limit retry does not actually sleep.
        maxRetryDelay: Duration = Duration.ZERO,
        source: String = "test-suite",
    ) = LogDuckClient(
        apiKey = "ld_test_key",
        source = source,
        throwOnError = throwOnError,
        retryEnabled = retryEnabled,
        maxRetryDelay = maxRetryDelay,
        transport = transport,
        logger = silent,
    )

    private fun TransportRequest.json(): JsonObject =
        Json.parseToJsonElement(body).jsonObject

    // -- the request it builds ---------------------------------------------

    @Test
    fun `posts to v1 events with auth headers`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(LogDuckEvent(type = "user.signup"))

        val request = transport.requests.single()
        assertEquals("https://api.logduck.com/v1/events", request.url)
        assertEquals("ld_test_key", request.headers["X-API-Key"])
        assertEquals("application/json", request.headers["Content-Type"])
        assertTrue(request.headers["User-Agent"]!!.startsWith("LogDuck-Kotlin/"))
    }

    @Test
    fun `sends an idempotency key the server will accept`() = runTest {
        // The server enforces ^[a-zA-Z0-9_-]{16,36}$ and rejects the request
        // outright without it, so this is part of the contract, not a nicety.
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(LogDuckEvent(type = "user.signup"))

        val key = transport.requests.single().headers["Idempotency-Key"]!!
        assertTrue(Regex("^[a-zA-Z0-9_-]{16,36}$").matches(key), "$key would be rejected")
    }

    @Test
    fun `source comes from the client not the event`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport, source = "checkout-api").send(LogDuckEvent(type = "order.placed"))

        assertEquals(
            "checkout-api",
            transport.requests.single().json()["source"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `omits absent fields rather than sending null`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(LogDuckEvent(type = "user.signup"))

        val body = transport.requests.single().json()
        assertFalse(body.containsKey("subject"))
        assertFalse(body.containsKey("emoji"))
        assertFalse(body.containsKey("time"))
        assertFalse(body.containsKey("message"))
        assertFalse(body.containsKey("sessionid"))
    }

    /**
     * The wire names are the contract, and they are not the Kotlin property
     * names. A CloudEvents extension attribute name must be lowercase
     * alphanumeric, so sessionId goes out as sessionid. The server discards
     * what it does not recognise rather than erroring, so getting this wrong
     * loses the field silently - hence asserting the camelCase spelling is
     * absent, not just that the lowercase one is present.
     */
    @Test
    fun `sends CloudEvents wire names`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(
            LogDuckEvent(
                type = "order.placed",
                subject = "order_9127",
                sessionId = "sess_8f21c",
                message = "Order placed on the Pro plan",
            ),
        )

        val body = transport.requests.single().json()
        assertEquals("sess_8f21c", body["sessionid"]!!.jsonPrimitive.content)
        assertEquals("Order placed on the Pro plan", body["message"]!!.jsonPrimitive.content)
        assertFalse(body.containsKey("sessionId"))
        assertFalse(body.containsKey("metadata"))
    }

    @Test
    fun `rejects an over-long message without touching the network`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        val result = client(transport).send(
            LogDuckEvent(type = "order.placed", message = "x".repeat(501)),
        )

        assertNull(result)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `encodes structured data including nesting`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(
            LogDuckEvent(
                type = "order.placed",
                data = mapOf(
                    "total" to 4999,
                    "gift" to false,
                    "customer" to mapOf("id" to "cus_1"),
                    "tags" to listOf("new", "eu"),
                ),
            ),
        )

        val data = transport.requests.single().json()["data"]!!.jsonObject
        assertEquals(4999, data["total"]!!.jsonPrimitive.int)
        assertEquals(false, data["gift"]!!.jsonPrimitive.boolean)
        assertEquals("cus_1", data["customer"]!!.jsonObject["id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `serialises time as ISO 8601`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(
            LogDuckEvent(type = "user.signup", time = Instant.parse("2026-08-02T09:00:00Z")),
        )

        assertEquals(
            "2026-08-02T09:00:00Z",
            transport.requests.single().json()["time"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `returns the parsed response`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        val response = client(transport).send(LogDuckEvent(type = "user.signup"))

        assertNotNull(response)
        assertTrue(response.success)
        assertEquals("evt_1", response.eventId)
    }

    @Test
    fun `tolerates unknown fields in the response`() = runTest {
        // A field the server adds later must not break an older client.
        val transport = FakeTransport(
            listOf(
                FakeTransport.Reply.Http(
                    200,
                    """{"success":true,"eventId":"evt_1","time":"t","futureField":42}""",
                ),
            ),
        )

        assertNotNull(client(transport).send(LogDuckEvent(type = "user.signup")))
    }

    // -- validation ---------------------------------------------------------

    @Test
    fun `rejects a blank type without touching the network`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        assertNull(client(transport).send(LogDuckEvent(type = "   ")))
        assertEquals(0, transport.callCount)
    }

    @Test
    fun `rejects over-long fields`() = runTest {
        val cases = listOf(
            LogDuckEvent(type = "a".repeat(101)),
            LogDuckEvent(type = "ok", subject = "a".repeat(501)),
            LogDuckEvent(type = "ok", sessionId = "a".repeat(257)),
            LogDuckEvent(type = "ok", emoji = "a".repeat(33)),
        )

        for (event in cases) {
            val transport = FakeTransport(listOf(FakeTransport.ok()))
            assertNull(client(transport).send(event))
            assertEquals(0, transport.callCount, "${event.type} should not reach the network")
        }
    }

    @Test
    fun `flags an api key without the ld prefix`() {
        val invalid = LogDuckClient(
            apiKey = "oops", source = "s",
            transport = FakeTransport(listOf(FakeTransport.ok())),
            logger = silent,
        )

        assertFalse(invalid.validateConfiguration())
    }

    @Test
    fun `accepts a well-formed configuration`() {
        assertTrue(client(FakeTransport(listOf(FakeTransport.ok()))).validateConfiguration())
    }

    // -- failure handling ---------------------------------------------------

    @Test
    fun `returns null instead of throwing by default`() = runTest {
        // A logging SDK must not take down the code it was meant to observe.
        val transport = FakeTransport(listOf(FakeTransport.status(401)))

        assertNull(client(transport).send(LogDuckEvent(type = "user.signup")))
    }

    @Test
    fun `throws when throwOnError is set`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.status(401)))

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true).send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(401, error.status)
    }

    @Test
    fun `does not retry a 4xx`() = runTest {
        // A validation error will fail identically the second time; retrying it
        // only doubles the load.
        val transport = FakeTransport(listOf(FakeTransport.status(400)))

        client(transport).send(LogDuckEvent(type = "user.signup"))

        assertEquals(1, transport.callCount)
    }

    @Test
    fun `retries a 5xx once and succeeds`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.status(503), FakeTransport.ok()))

        val response = client(transport).send(LogDuckEvent(type = "user.signup"))

        assertNotNull(response)
        assertEquals(2, transport.callCount)
    }

    @Test
    fun `retries a network failure once`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.failure(), FakeTransport.ok()))

        val response = client(transport).send(LogDuckEvent(type = "user.signup"))

        assertNotNull(response)
        assertEquals(2, transport.callCount)
    }

    @Test
    fun `reuses the same idempotency key across a retry`() = runTest {
        // This is what makes retrying safe: the server deduplicates on the key,
        // so a retry after a timeout cannot double-post the event.
        val transport = FakeTransport(listOf(FakeTransport.status(503), FakeTransport.ok()))

        client(transport).send(LogDuckEvent(type = "user.signup"))

        assertEquals(2, transport.requests.size)
        assertEquals(
            transport.requests[0].headers["Idempotency-Key"],
            transport.requests[1].headers["Idempotency-Key"],
        )
    }

    @Test
    fun `sends exactly once when retries are disabled`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.status(503)))

        assertNull(client(transport, retryEnabled = false).send(LogDuckEvent(type = "u.s")))
        assertEquals(1, transport.callCount)
    }

    @Test
    fun `a malformed success body is a failure not a crash`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.Reply.Http(200, "not json")))

        assertNull(client(transport).send(LogDuckEvent(type = "user.signup")))
    }

    // -- rate limits --------------------------------------------------------

    @Test
    fun `retries a rate limit within the cap`() = runTest {
        val transport = FakeTransport(
            listOf(
                FakeTransport.status(429, mapOf("Retry-After" to "0")),
                FakeTransport.ok(),
            ),
        )

        val response = client(transport, maxRetryDelay = Duration.ofSeconds(10))
            .send(LogDuckEvent(type = "user.signup"))

        assertNotNull(response)
        assertEquals(2, transport.callCount)
    }

    @Test
    fun `gives up immediately when retry-after exceeds the cap`() = runTest {
        // The server rate-limits in one-minute windows, so Retry-After can be
        // 60s. Blocking a caller that long is worse than dropping the event.
        val transport = FakeTransport(
            listOf(FakeTransport.status(429, mapOf("Retry-After" to "45"))),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true, maxRetryDelay = Duration.ofSeconds(10))
                .send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(429, error.status)
        assertEquals(Duration.ofSeconds(45), error.retryAfter)
        assertEquals(1, transport.callCount)
    }

    @Test
    fun `finds retry-after whatever its casing`() = runTest {
        val transport = FakeTransport(
            listOf(FakeTransport.status(429, mapOf("retry-after" to "45"))),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true, maxRetryDelay = Duration.ofSeconds(10))
                .send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(Duration.ofSeconds(45), error.retryAfter)
    }

    // -- never throws: encoding --------------------------------------------

    @Test
    fun `non-finite numbers are sent as null rather than thrown`() = runTest {
        // The JSON encoder throws on NaN; a computed metric produces one easily.
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        val response = client(transport).send(
            LogDuckEvent(
                type = "metric.recorded",
                data = mapOf(
                    "nan" to Double.NaN,
                    "inf" to Double.POSITIVE_INFINITY,
                    "neg" to Float.NEGATIVE_INFINITY,
                    "ok" to 1.5,
                    "list" to listOf(Double.NaN),
                ),
            ),
        )

        assertNotNull(response)
        val data = transport.requests.single().json()["data"]!!.jsonObject
        assertEquals(JsonNull, data["nan"])
        assertEquals(JsonNull, data["inf"])
        assertEquals(JsonNull, data["neg"])
        assertEquals(1.5, data["ok"]!!.jsonPrimitive.double)
        assertEquals(JsonNull, data["list"]!!.jsonArray[0])
    }

    @Test
    fun `primitive arrays are sent as JSON arrays`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        client(transport).send(
            LogDuckEvent(
                type = "order.placed",
                data = mapOf(
                    "ints" to intArrayOf(1, 2),
                    "longs" to longArrayOf(3L),
                    "doubles" to doubleArrayOf(0.5, Double.NaN),
                    "bools" to booleanArrayOf(true),
                    "chars" to charArrayOf('a'),
                ),
            ),
        )

        val data = transport.requests.single().json()["data"]!!.jsonObject
        assertEquals(listOf(1, 2), data["ints"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertEquals(3L, data["longs"]!!.jsonArray[0].jsonPrimitive.long)
        assertEquals(JsonNull, data["doubles"]!!.jsonArray[1])
        assertTrue(data["bools"]!!.jsonArray[0].jsonPrimitive.boolean)
        assertEquals("a", data["chars"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun `a value whose toString throws fails the send instead of throwing`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))
        val hostile = object {
            override fun toString(): String = throw IllegalStateException("boom")
        }

        assertNull(client(transport).send(LogDuckEvent(type = "x.y", data = mapOf("v" to hostile))))
        assertEquals(0, transport.callCount)

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true)
                .send(LogDuckEvent(type = "x.y", data = mapOf("v" to hostile)))
        }
        assertIs<IllegalStateException>(error.cause)
    }

    @Test
    fun `a map that contains itself fails the send instead of overflowing the stack`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))
        val loop = mutableMapOf<String, Any?>()
        loop["self"] = loop

        assertNull(client(transport).send(LogDuckEvent(type = "x.y", data = loop)))
        assertEquals(0, transport.callCount)
    }

    @Test
    fun `data over 56 KiB as JSON is refused before it is sent`() = runTest {
        // {"v":"…"} is 8 bytes of framing around the string.
        val atLimit = mapOf("v" to "a".repeat(LogDuckClient.DATA_BYTES_LIMIT - 8))
        val overLimit = mapOf("v" to "a".repeat(LogDuckClient.DATA_BYTES_LIMIT - 7))
        // Measured in UTF-8 bytes, not characters: "ø" is two.
        val multibyte = mapOf("v" to "ø".repeat(LogDuckClient.DATA_BYTES_LIMIT / 2))

        val transport = FakeTransport(listOf(FakeTransport.ok()))
        assertNotNull(client(transport).send(LogDuckEvent(type = "x.y", data = atLimit)))
        assertNull(client(transport).send(LogDuckEvent(type = "x.y", data = overLimit)))
        assertNull(client(transport).send(LogDuckEvent(type = "x.y", data = multibyte)))
        assertEquals(1, transport.callCount)

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true).send(LogDuckEvent(type = "x.y", data = overLimit))
        }
        assertEquals(400, error.status)
    }

    @Test
    fun `length limits count UTF-16 code units, as the server does`() = runTest {
        // An emoji outside the BMP is two code units.
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        assertNotNull(client(transport).send(LogDuckEvent(type = "x.y", message = "🦆".repeat(250))))
        assertNull(client(transport).send(LogDuckEvent(type = "x.y", message = "🦆".repeat(251))))
        assertEquals(1, transport.callCount)
    }

    // -- server errors ------------------------------------------------------

    private fun errorBody(code: String, message: String, details: String = "") =
        """{"error":{"code":"$code","message":"$message"$details},"statusCode":0}"""

    @Test
    fun `the monthly event cap is never retried and says when it resets`() = runTest {
        val transport = FakeTransport(
            listOf(
                FakeTransport.Reply.Http(
                    429,
                    errorBody(
                        "EVENT_CAP_EXCEEDED",
                        "Monthly event limit reached",
                        ""","details":{"resetsAt":"2027-01-01T00:00:00.000Z"}""",
                    ),
                    mapOf("Retry-After" to "864000"),
                ),
            ),
        )

        val error = assertFailsWith<LogDuckException> {
            // Even a generous retry cap must not make it wait.
            client(transport, throwOnError = true, maxRetryDelay = Duration.ofDays(30))
                .send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(1, transport.callCount)
        assertEquals(429, error.status)
        assertEquals(LogDuckException.EVENT_CAP_EXCEEDED, error.code)
        assertEquals(Duration.ofSeconds(864000), error.retryAfter)
        assertTrue(error.message!!.contains("Monthly event cap reached"), error.message)
        assertTrue(error.message!!.contains("2027-01-01T00:00:00.000Z"), error.message)
    }

    @Test
    fun `the monthly event cap without Retry-After has no retryAfter, not the 60s fallback`() = runTest {
        val transport = FakeTransport(
            listOf(FakeTransport.Reply.Http(429, errorBody("EVENT_CAP_EXCEEDED", "Monthly event limit reached"))),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true).send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(1, transport.callCount)
        assertNull(error.retryAfter)
        assertEquals(LogDuckException.EVENT_CAP_EXCEEDED, error.code)
    }

    @Test
    fun `a rate limit carries the server's code`() = runTest {
        val transport = FakeTransport(
            listOf(
                FakeTransport.Reply.Http(
                    429,
                    errorBody("RATE_LIMIT_ERROR", "Rate limit exceeded"),
                    mapOf("Retry-After" to "45"),
                ),
            ),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true, maxRetryDelay = Duration.ofSeconds(10))
                .send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals("RATE_LIMIT_ERROR", error.code)
        assertEquals(Duration.ofSeconds(45), error.retryAfter)
    }

    @Test
    fun `a 4xx uses the server's message when the body has one`() = runTest {
        val transport = FakeTransport(
            listOf(FakeTransport.Reply.Http(400, errorBody("VALIDATION_ERROR", "type: Invalid string"))),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true).send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals("type: Invalid string", error.message)
        assertEquals("VALIDATION_ERROR", error.code)
    }

    @Test
    fun `without a readable body each 4xx falls back to its own message`() = runTest {
        val cases = mapOf(
            400 to "Validation error",
            401 to "API key missing, invalid, expired or revoked",
            403 to "Refused: the project or environment is archived, or this key does not allow this origin",
            413 to "Payload too large",
        )
        for ((status, expected) in cases) {
            // A proxy's HTML page, not JSON.
            val transport = FakeTransport(listOf(FakeTransport.Reply.Http(status, "<html>nope</html>")))
            val error = assertFailsWith<LogDuckException> {
                client(transport, throwOnError = true).send(LogDuckEvent(type = "user.signup"))
            }
            assertEquals(expected, error.message)
            assertNull(error.code)
            assertEquals(1, transport.callCount, "$status should not retry")
        }
    }

    @Test
    fun `a 5xx after the retry carries the server's code and message`() = runTest {
        val transport = FakeTransport(
            listOf(FakeTransport.Reply.Http(500, errorBody("INTERNAL_ERROR", "Something went wrong. Try again."))),
        )

        val error = assertFailsWith<LogDuckException> {
            client(transport, throwOnError = true).send(LogDuckEvent(type = "user.signup"))
        }

        assertEquals(2, transport.callCount)
        assertEquals("INTERNAL_ERROR", error.code)
        assertTrue(error.message!!.startsWith("Something went wrong. Try again."), error.message)
    }

    // -- timeout, cancellation and async ------------------------------------

    /** A transport that never answers until [release] is counted down. */
    private class HangingTransport : LogDuckTransport {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()

        override fun perform(request: TransportRequest): TransportResponse {
            calls.incrementAndGet()
            started.countDown()
            release.await(30, TimeUnit.SECONDS)
            return TransportResponse(200, """{"success":true,"eventId":"late","time":"t"}""", emptyMap())
        }
    }

    private fun hangingClient(transport: HangingTransport, timeout: Duration, throwOnError: Boolean = false) =
        LogDuckClient(
            apiKey = "ld_test_key",
            source = "test-suite",
            throwOnError = throwOnError,
            retryEnabled = false,
            timeout = timeout,
            transport = transport,
            logger = silent,
        )

    @Test
    fun `timeout bounds the whole attempt, even when the transport hangs`() {
        val transport = HangingTransport()
        try {
            val started = System.nanoTime()
            val error = assertFailsWith<LogDuckException> {
                hangingClient(transport, Duration.ofMillis(200), throwOnError = true)
                    .sendBlocking(LogDuckEvent(type = "user.signup"))
            }
            val elapsed = Duration.ofNanos(System.nanoTime() - started)

            assertIs<SocketTimeoutException>(error.cause)
            assertNull(error.status)
            assertTrue(elapsed < Duration.ofSeconds(5), "took $elapsed")
        } finally {
            transport.release.countDown()
        }
    }

    @Test
    fun `a timed-out attempt is retried once with the same idempotency key`() {
        val transport = object : LogDuckTransport {
            val keys = mutableListOf<String?>()
            override fun perform(request: TransportRequest): TransportResponse {
                synchronized(keys) { keys += request.headers["Idempotency-Key"] }
                if (keys.size == 1) Thread.sleep(1_000)
                return TransportResponse(200, """{"success":true,"eventId":"e","time":"t"}""", emptyMap())
            }
        }
        val client = LogDuckClient(
            apiKey = "ld_test_key", source = "s", timeout = Duration.ofMillis(200),
            transport = transport,
            logger = silent,
        )

        assertNotNull(client.sendBlocking(LogDuckEvent(type = "user.signup")))
        assertEquals(2, transport.keys.size)
        assertEquals(transport.keys[0], transport.keys[1])
    }

    @Test
    fun `cancelling the caller propagates as cancellation, even on the last attempt`() = runBlocking {
        // retryEnabled = false makes the first attempt the last, which is where
        // cancellation used to turn into a null result.
        val transport = HangingTransport()
        try {
            val client = hangingClient(transport, Duration.ofSeconds(30))
            val call = async(Dispatchers.Default) { client.send(LogDuckEvent(type = "user.signup")) }
            assertTrue(transport.started.await(5, TimeUnit.SECONDS))

            val started = System.nanoTime()
            call.cancel()
            assertFailsWith<CancellationException> { call.await() }
            assertTrue(call.isCancelled)
            // Promptly, not after the hung request's own timeout.
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(5))
        } finally {
            transport.release.countDown()
        }
    }

    @Test
    fun `sendAsync completes the future with the response`() {
        val transport = FakeTransport(listOf(FakeTransport.ok()))

        val response = client(transport).sendAsync(LogDuckEvent(type = "user.signup")).get(5, TimeUnit.SECONDS)

        assertEquals("evt_1", response?.eventId)
    }

    @Test
    fun `sendAsync completes exceptionally only when throwOnError is set`() {
        val quiet = client(FakeTransport(listOf(FakeTransport.status(401))))
        assertNull(quiet.sendAsync(LogDuckEvent(type = "user.signup")).get(5, TimeUnit.SECONDS))

        val loud = client(FakeTransport(listOf(FakeTransport.status(401))), throwOnError = true)
        val error = assertFailsWith<ExecutionException> {
            loud.sendAsync(LogDuckEvent(type = "user.signup")).get(5, TimeUnit.SECONDS)
        }
        assertIs<LogDuckException>(error.cause)
    }
    // -- configuration ------------------------------------------------------

    @Test
    fun `the api key is trimmed before it is sent`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.ok()))
        val client = LogDuckClient(apiKey = "  ld_test_key\n", source = "s", transport = transport, logger = silent)

        assertTrue(client.validateConfiguration())
        assertNotNull(client.send(LogDuckEvent(type = "user.signup")))
        assertEquals("ld_test_key", transport.requests.single().headers["X-API-Key"])
    }

    @Test
    fun `an empty key or one with a control character fails locally and is never logged`() = runTest {
        for (key in listOf("", "   ", "ld_abc\r\nX-Evil: 1", "ld_a\tb", "ld_a\u007Fb")) {
            val warnings = mutableListOf<String>()
            val logger = LogDuckLogger { message, error -> warnings += message + (error?.message ?: "") }
            val transport = FakeTransport(listOf(FakeTransport.ok()))
            val client = LogDuckClient(apiKey = key, source = "s", transport = transport, logger = logger)

            assertFalse(client.validateConfiguration(), "key ${key.length}")
            assertNull(client.send(LogDuckEvent(type = "user.signup")))
            assertEquals(0, transport.callCount)
            if (key.isNotBlank()) {
                assertTrue(warnings.none { "ld_a" in it }, warnings.toString())
            }

            val loud = LogDuckClient(
                apiKey = key, source = "s", throwOnError = true,
                transport = transport,
                logger = silent,
            )
            val error = assertFailsWith<LogDuckException> { loud.send(LogDuckEvent(type = "user.signup")) }
            assertEquals(400, error.status)
            assertFalse("ld_a" in error.message!!)
        }
    }

    @Test
    fun `baseUrl must be absolute https, or http on loopback`() = runTest {
        val valid = listOf(
            "https://api.logduck.com",
            "https://self.example.com/logduck/",
            "http://localhost:8080",
            "http://127.0.0.1:5001",
            "http://[::1]:5001",
        )
        val invalid = listOf("api.logduck.com", "http://api.logduck.com", "ftp://api.logduck.com", "https://", "", "not a url")

        for (url in valid) {
            val transport = FakeTransport(listOf(FakeTransport.ok()))
            val client = LogDuckClient(apiKey = "ld_k", source = "s", baseUrl = url, transport = transport, logger = silent)
            assertTrue(client.validateConfiguration(), url)
            assertNotNull(client.send(LogDuckEvent(type = "user.signup")), url)
            assertEquals("${url.trimEnd('/')}/v1/events", transport.requests.single().url)
        }
        for (url in invalid) {
            val transport = FakeTransport(listOf(FakeTransport.ok()))
            val client = LogDuckClient(
                apiKey = "ld_k", source = "s", baseUrl = url, throwOnError = true,
                transport = transport,
                logger = silent,
            )
            assertFalse(client.validateConfiguration(), url)
            val error = assertFailsWith<LogDuckException>(url) { client.send(LogDuckEvent(type = "user.signup")) }
            assertEquals(400, error.status, url)
            assertEquals(0, transport.callCount, url)
        }
    }

    @Test
    fun `a zero or negative timeout means no limit`() = runTest {
        for (timeout in listOf(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofDays(365_000))) {
            val transport = FakeTransport(listOf(FakeTransport.ok()))
            val client = LogDuckClient(
                apiKey = "ld_k", source = "s", timeout = timeout,
                transport = transport,
                logger = silent,
            )
            assertNotNull(client.send(LogDuckEvent(type = "user.signup")), "$timeout")
        }
    }

    @Test
    fun `a whole body over 64 KiB is refused before it is sent`() = runTest {
        // data is within its own cap; control characters in the text fields
        // escape to six bytes each and take the body past 64 KiB.
        val transport = FakeTransport(listOf(FakeTransport.ok()))
        val client = LogDuckClient(
            apiKey = "ld_k", source = "\u0001".repeat(200), throwOnError = true,
            transport = transport,
            logger = silent,
        )
        val error = assertFailsWith<LogDuckException> {
            client.send(
                LogDuckEvent(
                    type = "a.b",
                    subject = "\u0001".repeat(500),
                    sessionId = "\u0001".repeat(256),
                    message = "\u0001".repeat(500),
                    data = mapOf("f" to "a".repeat(57_344 - 12)),
                ),
            )
        }
        assertEquals(413, error.status)
        assertEquals(LogDuckException.PAYLOAD_TOO_LARGE, error.code)
        assertEquals(0, transport.callCount)
    }

    @Test
    fun `a 3xx is not retried`() = runTest {
        val transport = FakeTransport(listOf(FakeTransport.status(302)))
        assertNull(client(transport).send(LogDuckEvent(type = "user.signup")))
        assertEquals(1, transport.callCount)
    }

    // -- the total budget ---------------------------------------------------

    @Test
    fun `a rate-limit retry gets only what is left of timeout plus maxRetryDelay`() = runBlocking {
        val calls = AtomicInteger()
        val client = LogDuckClient(
            apiKey = "ld_k",
            source = "s",
            throwOnError = true,
            timeout = Duration.ofSeconds(1),
            maxRetryDelay = Duration.ofSeconds(2),
            transport = {
                if (calls.incrementAndGet() == 1) {
                    TransportResponse(429, "", mapOf("Retry-After" to "2"))
                } else {
                    Thread.sleep(5_000)
                    TransportResponse(200, """{"success":true,"eventId":"e","time":"t"}""", emptyMap())
                }
            },
            logger = silent,
        )

        val started = System.nanoTime()
        val error = assertFailsWith<LogDuckException> { client.send(LogDuckEvent(type = "user.signup")) }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        assertEquals(2, calls.get())
        // Reported as a timeout, as a single timed-out attempt is.
        assertIs<SocketTimeoutException>(error.cause)
        assertTrue(elapsed < Duration.ofMillis(3_500), "took $elapsed, budget 3 s")
    }

    @Test
    fun `a retry that would outlast the budget is not attempted`() = runBlocking {
        val calls = AtomicInteger()
        val client = LogDuckClient(
            apiKey = "ld_k",
            source = "s",
            throwOnError = true,
            timeout = Duration.ofMillis(500),
            maxRetryDelay = Duration.ofMillis(500),
            transport = {
                calls.incrementAndGet()
                Thread.sleep(5_000)
                TransportResponse(200, "{}", emptyMap())
            },
            logger = silent,
        )

        val started = System.nanoTime()
        val error = assertFailsWith<LogDuckException> { client.send(LogDuckEvent(type = "user.signup")) }
        val elapsed = Duration.ofNanos(System.nanoTime() - started)

        // 500 ms spent, and the 1 s retry delay would end past the 1 s budget.
        assertEquals(1, calls.get())
        assertIs<SocketTimeoutException>(error.cause)
        assertTrue(error.message!!.endsWith("(after 1 attempt)"), error.message)
        assertTrue(elapsed < Duration.ofMillis(1_500), "took $elapsed")
    }

    // -- threads --------------------------------------------------------------

    @Test
    fun `a hanging server holds neither the limit nor the app's own dispatcher`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val client = LogDuckClient(
            apiKey = "ld_test",
            source = "tests",
            retryEnabled = false,
            timeout = Duration.ofSeconds(1),
            transport = LogDuckTransport {
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                error("unreachable")
            },
            logger = { _, _ -> },
        )
        try {
            val started = System.nanoTime()
            val sends = List(300) { client.sendAsync(LogDuckEvent(type = "a.b")) }
            Thread.sleep(200)
            // The app's own work still runs while every request hangs.
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(500) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {}
                }
            }
            sends.forEach { assertNull(it.get(10, java.util.concurrent.TimeUnit.SECONDS)) }
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(3))
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `sendAsync reads the event and the default user before it returns`() {
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        val client = LogDuckClient(
            apiKey = "ld_test",
            source = "tests",
            transport = LogDuckTransport { request ->
                bodies += request.body
                TransportResponse(200, """{"success":true,"eventId":"e","time":"t"}""", emptyMap())
            },
        )
        val data = HashMap<String, Any?>()
        val sends = List(500) {
            client.userId = "user_$it"
            data["n"] = it
            client.sendAsync(LogDuckEvent(type = "a.b", subject = "$it", data = data))
        }
        sends.forEach { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }

        assertEquals(500, bodies.size)
        for (body in bodies) {
            val n = Regex(""""subject":"(\d+)"""").find(body)!!.groupValues[1]
            assertTrue(""""userid":"user_$n"""" in body && """"n":$n""" in body, body)
        }
    }

    @Test
    fun `a missing key and a key a header cannot carry fail without a request`() {
        for (key in listOf(null, "ld_\u00e6", "ld_\u2026")) {
            val warnings = mutableListOf<String>()
            val client = LogDuckClient(
                apiKey = key,
                source = "tests",
                transport = LogDuckTransport { error("must not be called") },
                logger = { message, error -> warnings += "$message $error" },
            )
            assertNull(client.sendBlocking(LogDuckEvent(type = "a.b")))
            assertFalse(client.validateConfiguration())
            if (key != null) assertTrue(warnings.none { key in it })
        }
        val noSource = LogDuckClient("ld_test", null, transport = LogDuckTransport { error("must not be called") }, logger = silent)
        assertNull(noSource.sendBlocking(LogDuckEvent(type = "a.b")))
    }
}
