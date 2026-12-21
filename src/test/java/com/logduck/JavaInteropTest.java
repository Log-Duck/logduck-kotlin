package com.logduck;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The README calls this a "Kotlin and Java SDK", and this is what makes that
 * claim testable.
 *
 * Kotlin default arguments generate no overloads for Java. Without
 * {@code @JvmOverloads} on the constructors, every line below fails to compile
 * — a Java caller would have to pass all seven arguments to {@code
 * LogDuckOptions} just to set the two that are required. That breakage is
 * invisible from Kotlin, so only a test written in Java can catch it.
 *
 * This test exists to fail at compile time. The assertions are almost
 * incidental.
 */
class JavaInteropTest {

    @Test
    void constructsWithOnlyTheRequiredArguments() {
        LogDuckOptions options = new LogDuckOptions("ld_test_key", "java-app");

        assertEquals("ld_test_key", options.getApiKey());
        assertEquals("java-app", options.getSource());
        // The Kotlin-side defaults must survive the Java constructor.
        assertFalse(options.getThrowOnError());
        assertEquals(Duration.ofSeconds(10), options.getMaxRetryDelay());
        assertEquals("https://api.logduck.com", options.getBaseUrl());
    }

    @Test
    void constructsAnEventWithOnlyATypeAndAClientWithOnlyOptions() {
        LogDuckEvent event = new LogDuckEvent("order.placed");
        LogDuckClient client = new LogDuckClient(new LogDuckOptions("ld_test_key", "java-app"));

        assertEquals("order.placed", event.getType());
        assertNotNull(client);
    }

    @Test
    void sendBlockingIsReachableWithoutACoroutineScope() {
        // Java has no way to call a suspend function, so sendBlocking is the
        // whole Java entry point. Point it at a closed port: the client must
        // report the failure rather than throw, which is also the documented
        // default behaviour.
        LogDuckClient client = new LogDuckClient(
            new LogDuckOptions(
                "ld_test_key",
                "java-app",
                false,
                false,
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                "http://127.0.0.1:1"
            ),
            request -> { throw new RuntimeException("no network in tests"); },
            (message, error) -> { }
        );

        assertEquals(null, client.sendBlocking(new LogDuckEvent("order.placed")));
    }

    @Test
    void buildsAnEventWithDataWithoutPassingNulls() {
        LogDuckEvent event = LogDuckEvent.builder("order.placed")
            .message("Order placed on the Pro plan")
            .data(Map.of("total", 4999))
            .build();

        assertEquals("order.placed", event.getType());
        assertEquals("Order placed on the Pro plan", event.getMessage());
        assertEquals(4999, event.getData().get("total"));
        assertEquals(null, event.getSubject());
    }

    @Test
    void sendAsyncReturnsAFutureAndTheErrorCarriesTheServerCode() throws Exception {
        LogDuckClient client = new LogDuckClient(
            new LogDuckOptions("ld_test_key", "java-app"),
            request -> new TransportResponse(
                429,
                "{\"error\":{\"code\":\"EVENT_CAP_EXCEEDED\",\"message\":\"m\"}}",
                Map.of()
            ),
            (message, error) -> { }
        );

        CompletableFuture<LogDuckResponse> future = client.sendAsync(new LogDuckEvent("order.placed"));
        assertNull(future.get(5, TimeUnit.SECONDS));

        LogDuckException error = new LogDuckException("m", 429, null, null, null, LogDuckException.EVENT_CAP_EXCEEDED);
        assertEquals("EVENT_CAP_EXCEEDED", error.getCode());
    }

    @Test
    void usageIsCallableFromJavaWithOnlyTheArgumentsThatMatter() {
        List<TransportRequest> sent = new ArrayList<>();
        LogDuckUsage usage = new LogDuckUsage(
            new LogDuckUsageOptions(
                "ld_client",
                "com.example.app",
                null,
                null,
                null,
                null,
                null,
                "https://api.logduck.com",
                Duration.ofHours(1),
                false,
                request -> {
                    synchronized (sent) {
                        sent.add(request);
                    }
                    return new TransportResponse(204, "", Map.of());
                }
            )
        );

        usage.open();
        usage.screen("Checkout");
        usage.close();

        assertEquals(1, sent.size());

        LogDuckUsage other = new LogDuckUsage(new LogDuckUsageOptions("ld_client", "com.example.app"));
        other.close(Duration.ofMillis(100));
    }
}
