// Compiled with the oldest supported Kotlin against the published artifact:
// if this compiles and runs, a customer on that Kotlin can use the SDK.
// No network: every transport is a stub.
import com.logduck.*
import kotlinx.coroutines.runBlocking
import java.time.Duration

fun main() = runBlocking {
    val ok = LogDuckClient(
        LogDuckOptions(apiKey = "ld_x", source = "consumer"),
        transport = LogDuckTransport { TransportResponse(200, """{"success":true,"eventId":"evt_1","time":"t"}""", emptyMap()) },
    )
    val sent = ok.send(LogDuckEvent(type = "order.placed", message = "m", data = mapOf("n" to Double.NaN, "a" to intArrayOf(1))))
    check(sent?.eventId == "evt_1")
    check(ok.sendAsync(LogDuckEvent.builder("x.y").build()).get()?.eventId == "evt_1")

    val capped = LogDuckClient(
        LogDuckOptions(apiKey = "ld_x", source = "consumer", throwOnError = true),
        transport = LogDuckTransport { TransportResponse(429, """{"error":{"code":"EVENT_CAP_EXCEEDED","message":"m"}}""", emptyMap()) },
    )
    val code = try { capped.send(LogDuckEvent(type = "x.y")); null } catch (e: LogDuckException) { e.code }
    check(code == LogDuckException.EVENT_CAP_EXCEEDED)

    val usage = LogDuckUsage(LogDuckUsageOptions(key = "ld_c", appId = "com.example", transport = LogDuckTransport { TransportResponse(204, "", emptyMap()) }))
    usage.screen("Home")
    usage.close(Duration.ofSeconds(1))
    println("consumer OK (compiled with Kotlin 2.1, running on kotlin-stdlib ${KotlinVersion.CURRENT})")
}
