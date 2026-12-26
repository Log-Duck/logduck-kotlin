package com.logduck

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The event type check, the user id and its default, and where the end user is. */
class UserFieldsTest {
    private val bodies = mutableListOf<Map<String, String>>()

    private fun client(userId: String? = null) = LogDuckClient(
        options = LogDuckOptions(apiKey = "ld_test_key", source = "test-suite", throwOnError = true, userId = userId),
        transport = { request ->
            bodies += Json.parseToJsonElement(request.body).jsonObject.mapValues { it.value.jsonPrimitive.content }
            TransportResponse(200, """{"success":true,"eventId":"e1"}""", emptyMap())
        },
        logger = { _, _ -> },
    )

    private fun sent(event: LogDuckEvent, userId: String? = null): Map<String, String> {
        client(userId).sendBlocking(event)
        return bodies.last()
    }

    private fun refusal(event: LogDuckEvent, userId: String? = null): String {
        val before = bodies.size
        val error = assertFailsWith<LogDuckException> { client(userId).sendBlocking(event) }
        assertEquals(400, error.status)
        assertNull(error.code)
        assertEquals(before, bodies.size)
        return error.message!!
    }

    private val event = LogDuckEvent("order.placed")

    @Test
    fun `refuses a type the server would refuse`() {
        listOf(
            "order-placed", "order placed", "2fa.enabled", ".order", "_order", "ordre.fullført", "order.placed\n",
            " order.placed",
        ).forEach { assertTrue("must start with a letter" in refusal(LogDuckEvent(it)), it) }
    }

    @Test
    fun `sends a valid type as written`() {
        listOf("order.placed", "Order.Placed", "a", "user_signup.v2")
            .forEach { assertEquals(it, sent(LogDuckEvent(it))["type"]) }
    }

    @Test
    fun `the event's user id wins over the default`() {
        listOf(
            Triple(null, "default", "default"),
            Triple("event", "default", "event"),
            Triple("event", null, "event"),
            Triple("", "default", null),
            Triple(null, "", null),
        ).forEach { (own, fallback, expected) ->
            assertEquals(expected, sent(event.copy(userId = own), fallback)["userid"])
        }
    }

    @Test
    fun `a changed default applies to the next send`() {
        val client = client()
        client.userId = "user_42"
        client.sendBlocking(event)
        client.userId = null
        client.sendBlocking(event)
        assertEquals(listOf("user_42", null), bodies.map { it["userid"] })
    }

    @Test
    fun `a user id is at most 128 characters`() {
        val tooLong = "x".repeat(129)
        assertEquals("userId exceeds 128 characters", refusal(event.copy(userId = tooLong)))
        assertEquals("default userId exceeds 128 characters", refusal(event, tooLong))
        // The event's own id is what would be sent, so the default does not matter.
        sent(event.copy(userId = "x".repeat(128)), tooLong)
        assertFalse(client(tooLong).validateConfiguration())
        assertTrue(client("user_42").validateConfiguration())
    }

    @Test
    fun `sends every field under its wire name, from the builder too`() {
        val expected = mapOf(
            "type" to "order.placed", "source" to "test-suite", "userid" to "user_42", "userip" to "203.0.113.7",
            "usercountry" to "NO", "userregion" to "Vestland", "usercity" to "Bergen", "userlat" to "60.39",
            "userlon" to "-5.32",
        )
        val named = LogDuckEvent(
            type = "order.placed", userId = "user_42", userIp = "203.0.113.7", userCountry = "NO",
            userRegion = "Vestland", userCity = "Bergen", userLatitude = 60.39205, userLongitude = -5.3221,
        )
        val built = LogDuckEvent.builder("order.placed").userId("user_42").userIp("203.0.113.7").userCountry("NO")
            .userRegion("Vestland").userCity("Bergen").userLatitude(60.39205).userLongitude(-5.3221).build()
        assertEquals(expected, sent(named))
        assertEquals(named, built)
    }

    @Test
    fun `sends nothing that is not set`() =
        assertEquals(mapOf("type" to "order.placed", "source" to "test-suite"), sent(event))

    @Test
    fun `refuses a country that is not two letters`() {
        listOf("NOR", "N", "", "N0", "ÅL", "NO\n")
            .forEach { assertTrue(refusal(event.copy(userCountry = it)).startsWith("userCountry must be"), it) }
    }

    @Test
    fun `refuses a blank ip or place name`() {
        assertTrue(refusal(event.copy(userIp = " ")).startsWith("userIp must not be blank"))
        listOf("", "  ", "\u00A0", "\u200B\u2060").forEach {
            assertTrue(refusal(event.copy(userCountry = "NO", userRegion = it)).startsWith("userRegion must not be blank"))
            assertTrue(refusal(event.copy(userCountry = "NO", userCity = it)).startsWith("userCity must not be blank"))
        }
    }

    @Test
    fun `measures a place name after trimming it`() {
        val hundred = "x".repeat(100)
        sent(event.copy(userCountry = "NO", userCity = " $hundred "))
        assertEquals("userCity exceeds 100 characters", refusal(event.copy(userCountry = "NO", userCity = hundred + "x")))
    }

    @Test
    fun `a region or city needs a country`() {
        assertEquals("userCountry is required with userCity", refusal(event.copy(userCity = "Bergen")))
        assertEquals("userCountry is required with userRegion", refusal(event.copy(userRegion = "Vestland")))
    }

    @Test
    fun `refuses a position the server would refuse`() {
        listOf(
            Triple(60.39, null, "must be set together"),
            Triple(null, 5.32, "must be set together"),
            Triple(90.001, 5.32, "userLatitude must be"),
            Triple(Double.NaN, 5.32, "userLatitude must be"),
            Triple(60.39, -180.001, "userLongitude must be"),
            Triple(60.39, Double.POSITIVE_INFINITY, "userLongitude must be"),
        ).forEach { (latitude, longitude, expected) ->
            val message = refusal(event.copy(userLatitude = latitude, userLongitude = longitude))
            assertTrue(expected in message, message)
        }
    }

    @Test
    fun `coordinates do not depend on the default locale`() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val body = sent(event.copy(userLatitude = -90.0, userLongitude = 180.0))
            assertEquals("-90.00" to "180.00", body["userlat"] to body["userlon"])
        } finally {
            Locale.setDefault(before)
        }
    }
}
