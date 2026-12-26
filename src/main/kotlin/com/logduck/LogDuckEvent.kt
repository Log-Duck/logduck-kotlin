package com.logduck

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant

/**
 * An event to send to LogDuck.
 *
 * `@JvmOverloads` so a Java caller can write `new LogDuckEvent("order.placed")`
 * rather than passing every argument — Kotlin default arguments generate no
 * overloads for Java on their own. To set a later field such as [data] from
 * Java without passing nulls for the ones before it, use [builder]:
 *
 * ```java
 * LogDuckEvent event = LogDuckEvent.builder("order.placed")
 *     .message("Order placed on the Pro plan")
 *     .data(Map.of("total", 4999))
 *     .build();
 * ```
 *
 * Length limits count UTF-16 code units (`String.length`), as the server does.
 */
public data class LogDuckEvent @JvmOverloads constructor(
    /**
     * What happened, e.g. `user.signup` (required, max 100 characters).
     *
     * Letters, digits, underscores and dots, starting with a letter. Anything
     * else, such as a hyphen, is refused before it is sent. The server
     * lowercases it.
     */
    public val type: String,

    /**
     * What the event happened to, e.g. an order id (max 500). The person who
     * acted goes in [userId].
     */
    public val subject: String? = null,

    /**
     * Groups related events within a session (max 256).
     *
     * Sent as `sessionid`: a CloudEvents extension attribute name must be
     * lowercase alphanumeric, so the wire name differs from this one.
     */
    public val sessionId: String? = null,

    /**
     * Human-readable summary of the event (max 500 characters).
     *
     * This is what a push notification shows. Without it the body falls back
     * to listing the first few [data] keys.
     */
    public val message: String? = null,

    /** When it happened. Defaults to server time if unset. */
    public val time: Instant? = null,

    /**
     * Arbitrary JSON payload, at most 56 KiB (57,344 bytes) as compact UTF-8
     * JSON; a larger one is refused before it is sent.
     *
     * Values may be strings, numbers, booleans, nulls, lists, arrays (primitive
     * arrays included) or nested maps. A number that JSON cannot carry (NaN,
     * infinity) is sent as `null`. Anything else is recorded as its
     * `toString()` rather than dropped — losing a field silently is worse than
     * recording an approximation.
     */
    public val data: Map<String, Any?>? = null,

    /** Shown alongside the event in the dashboard (max 10 characters). */
    public val emoji: String? = null,

    /**
     * The end user who acted, as your own id for them (max 128). Use an opaque
     * id rather than an email address. Overrides [LogDuckClient.userId]; an
     * empty string sends no user id at all.
     */
    public val userId: String? = null,

    /**
     * The end user's IPv4 or IPv6 address, for a server that sends events on
     * their behalf: without it, or one of the fields below, the event is placed
     * where the server is. LogDuck looks the location up and does not store the
     * address. Leave it out in an app on the user's own device, where LogDuck
     * already sees it. Ignored when a field below is set.
     */
    public val userIp: String? = null,

    /** ISO 3166-1 alpha-2 code, e.g. `NO`. Required with [userRegion] or [userCity]. */
    public val userCountry: String? = null,

    /** State, province or region, by name (max 100). */
    public val userRegion: String? = null,

    /** City, by name (max 100). */
    public val userCity: String? = null,

    /**
     * Decimal degrees, -90 to 90, together with [userLongitude]. Sent rounded
     * to 2 decimals, about 1 km.
     */
    public val userLatitude: Double? = null,

    /** Decimal degrees, -180 to 180, together with [userLatitude]. Sent rounded to 2 decimals. */
    public val userLongitude: Double? = null,
) {
    /** Builds a [LogDuckEvent] one field at a time; meant for Java callers. */
    public class Builder(private val type: String) {
        private var subject: String? = null
        private var sessionId: String? = null
        private var message: String? = null
        private var time: Instant? = null
        private var data: Map<String, Any?>? = null
        private var emoji: String? = null
        private var userId: String? = null
        private var userIp: String? = null
        private var userCountry: String? = null
        private var userRegion: String? = null
        private var userCity: String? = null
        private var userLatitude: Double? = null
        private var userLongitude: Double? = null

        public fun subject(subject: String?): Builder = apply { this.subject = subject }
        public fun sessionId(sessionId: String?): Builder = apply { this.sessionId = sessionId }
        public fun message(message: String?): Builder = apply { this.message = message }
        public fun time(time: Instant?): Builder = apply { this.time = time }
        public fun data(data: Map<String, Any?>?): Builder = apply { this.data = data }
        public fun emoji(emoji: String?): Builder = apply { this.emoji = emoji }
        public fun userId(userId: String?): Builder = apply { this.userId = userId }
        public fun userIp(userIp: String?): Builder = apply { this.userIp = userIp }
        public fun userCountry(userCountry: String?): Builder = apply { this.userCountry = userCountry }
        public fun userRegion(userRegion: String?): Builder = apply { this.userRegion = userRegion }
        public fun userCity(userCity: String?): Builder = apply { this.userCity = userCity }
        public fun userLatitude(userLatitude: Double?): Builder = apply { this.userLatitude = userLatitude }
        public fun userLongitude(userLongitude: Double?): Builder = apply { this.userLongitude = userLongitude }

        public fun build(): LogDuckEvent =
            LogDuckEvent(
                type, subject, sessionId, message, time, data, emoji,
                userId, userIp, userCountry, userRegion, userCity, userLatitude, userLongitude,
            )
    }

    public companion object {
        /** Starts a [Builder] for an event of [type]. */
        @JvmStatic
        public fun builder(type: String): Builder = Builder(type)
    }
}

/** What LogDuck returns for an accepted event. */
@Serializable
public data class LogDuckResponse(
    public val success: Boolean = false,
    public val eventId: String = "",
    public val time: String = "",
)

/**
 * Deeper than this is almost certainly a map or list that contains itself;
 * failing cleanly beats a StackOverflowError escaping a logging call.
 */
private const val MAX_DATA_DEPTH = 64

/** Converts a loosely typed payload value into JSON. */
internal fun Any?.toJsonElement(depth: Int = 0): JsonElement {
    require(depth <= MAX_DATA_DEPTH) {
        "data is nested more than $MAX_DATA_DEPTH levels deep (does it contain itself?)"
    }
    val next = depth + 1
    return when (this) {
        null -> JsonNull
        is JsonElement -> this
        is String -> JsonPrimitive(this)
        // JSON has no NaN or infinity; the encoder would throw on them.
        is Double -> if (isFinite()) JsonPrimitive(this) else JsonNull
        is Float -> if (isFinite()) JsonPrimitive(this) else JsonNull
        is Number -> JsonPrimitive(this)
        is Boolean -> JsonPrimitive(this)
        is Map<*, *> ->
            JsonObject(entries.associate { (k, v) -> k.toString() to v.toJsonElement(next) })
        is Iterable<*> -> JsonArray(map { it.toJsonElement(next) })
        is Array<*> -> JsonArray(map { it.toJsonElement(next) })
        // Primitive arrays are not Array<*>, and their toString() is "[I@1b6d3586".
        is IntArray -> JsonArray(map { JsonPrimitive(it) })
        is LongArray -> JsonArray(map { JsonPrimitive(it) })
        is ShortArray -> JsonArray(map { JsonPrimitive(it) })
        is ByteArray -> JsonArray(map { JsonPrimitive(it) })
        is DoubleArray -> JsonArray(map { it.toJsonElement() })
        is FloatArray -> JsonArray(map { it.toJsonElement() })
        is BooleanArray -> JsonArray(map { JsonPrimitive(it) })
        is CharArray -> JsonArray(map { JsonPrimitive(it.toString()) })
        else -> JsonPrimitive(toString())
    }
}
