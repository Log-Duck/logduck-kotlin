# LogDuck Kotlin SDK

Official Kotlin and Java SDK for [LogDuck](https://logduck.com) — send events
from your app and get notified about the ones that matter.

Runs on Java 11 or newer, and on Android with **minSdk 26** (the API uses
`java.time`). Kotlin callers need Kotlin 2.1 or newer.

> **Beta.** The API may still change: until 1.2.0, a new beta may contain breaking
> changes. The [changelog](CHANGELOG.md) lists them.

```kotlin
dependencies {
    implementation("com.logduck:logduck:1.2.0-beta.1")
}
```

## Quick start

Two settings are required: your API key, and a `source` naming the app sending
the event.

```kotlin
import com.logduck.LogDuckClient
import com.logduck.LogDuckEvent

val logduck = LogDuckClient(apiKey = System.getenv("LOGDUCK_API_KEY"), source = "checkout-api")

logduck.send(LogDuckEvent(type = "order.placed"))
```

That is the whole minimal setup. Create an API key in your project settings —
see [Authentication](https://logduck.com/docs#authentication).

`send` is a `suspend` function. From Java, use `sendAsync` (a
`CompletableFuture`) or `sendBlocking`, and `LogDuckEvent.builder` to set
fields:

```java
import com.logduck.LogDuckClient;
import com.logduck.LogDuckEvent;
import java.util.Map;

LogDuckClient logduck = new LogDuckClient(System.getenv("LOGDUCK_API_KEY"), "checkout-api");

logduck.sendAsync(
    LogDuckEvent.builder("order.placed")
        .message("Order placed on the Pro plan")
        .data(Map.of("total", 4999))
        .build()
).join();
```

`join()` waits for the result. Leave it out in a server or an app that keeps
running; a short program would exit before the event is sent.

`sendBlocking` blocks the calling thread — keep it off Android's main thread.

## Every option

Only `apiKey` and `source` are required. The values below are the defaults you
get by omitting each one.

```kotlin
import com.logduck.LogDuckClient
import com.logduck.LogDuckEvent
import com.logduck.StderrLogger
import java.time.Duration
import java.time.Instant

val logduck = LogDuckClient(
    apiKey = System.getenv("LOGDUCK_API_KEY"),  // required — your key, starts with `ld_`
    source = "checkout-api",                    // required — which app sent this, max 200 chars
    userId = null,                              // optional — user id for events without one, see The end user
    throwOnError = false,                       // optional — true throws instead of returning null
    retryEnabled = true,                        // optional — retry once on 5xx, network errors and 429
    maxRetryDelay = Duration.ofSeconds(10),     // optional — longest wait for a 429's Retry-After
    timeout = Duration.ofSeconds(30),           // optional — total per attempt; 0 means no limit
    baseUrl = "https://api.logduck.com",        // optional — https only (http for localhost); for self-hosting
    // transport = MyOkHttpTransport(),         // optional — swap the HTTP layer
    logger = StderrLogger,                      // optional — see Logging below
)

logduck.send(
    LogDuckEvent(
        type = "order.placed",                      // required — max 100 chars, naming rule below
        subject = "order_9127",                     // optional — what it happened to, max 500 chars
        sessionId = "sess_8f21c",                   // optional — groups related events, max 256 chars
        message = "Order placed on the Pro plan",   // optional — the push notification body, max 500 chars
        time = Instant.now(),                       // optional — defaults to when the server received it
        data = mapOf("total" to 4999, "currency" to "NOK"), // optional — strings, numbers, booleans, nulls,
                                                    //   lists, arrays, nested maps; max 56 KiB as JSON
        emoji = "🛒",                                // optional — shown next to the event, max 32 chars
        userId = "user_42",                         // optional — who did it, max 128 chars; more under The end user
    )
)
```

One client is enough for a process — it holds no per-request state and is safe
to share between threads.

Length limits count UTF-16 code units (`String.length`), as the server does. A
`data` value JSON cannot carry — `NaN`, infinity — is sent as `null`; anything
else unrecognised is sent as its `toString()`. Send an integer above 2^53 as a
string: the server reads JSON numbers as doubles and would round it.

The server answers 400 to an empty field name in `data`, one that starts and ends
with two underscores, more than 20 levels, and field names of over 1,300 bytes
together.

**`message` is what a push notification shows.** Without it the body falls back
to listing the first few `data` keys, which reads like `total: 4999, currency:
NOK` rather than "Order placed on the Pro plan".

**Wire names.** The event is a CloudEvents 1.0 document, and a CloudEvents
extension attribute name must be lowercase alphanumeric — so `sessionId` goes
out as `sessionid`. The SDK maps it for you; you only need this when comparing
against the raw HTTP API.

**Naming `type`:** letters, digits, `_` and `.`, starting with a letter. So
`order.placed` and `user.signup_completed` are fine; `order-placed` is refused
before it is sent. The server lowercases the type. Dots are the conventional
separator.

## The end user

An event can say who acted and where they are:

```kotlin
logduck.send(
    LogDuckEvent(
        type = "order.placed",
        subject = "order_9127",     // what it happened to
        userId = "user_42",         // who did it
        userIp = "203.0.113.7",     // where they are; only from a server
    )
)
```

**`userId`** is your own id for the person. Use an opaque id, not an email address. In an app with one signed-in user, set the default instead: `logduck.userId = "user_42"` at sign-in and `logduck.userId = null` at sign-out. You can also pass it to the constructor. It applies to every event that sets none of its own; an empty `userId` on an event sends no user id. Leave the default unset on a server that handles several users. It is separate from `identify` on the usage client.

**Where the user is.** An event from your server is otherwise placed where the server is. Send one of these:

- `userIp`: the user's address, for example the first address in `X-Forwarded-For`, without a port. LogDuck looks up the location and does not store the address. It is personal data, so your privacy notice should say that you send it. Leave it out in an app on the user's own device, where LogDuck already sees the address.
- `userCountry` (two-letter code), with `userRegion` and `userCity` by name. Add the region when the city's name is not unique in its country.
- `userLatitude` and `userLongitude`, together. They are rounded to 2 decimals, about 1 km, before they are sent.

If you set any of the last two, `userIp` is ignored.

## Errors

By default `send` **never throws**. It returns `null` and logs a warning — a
logging SDK that throws can take down the code it was only meant to observe.

```kotlin
val result = logduck.send(LogDuckEvent(type = "order.placed"))

if (result == null) {
    // The event did not reach LogDuck. A warning has already been logged.
}
```

Set `throwOnError = true` to get a `LogDuckException` instead. Note that `catch`
only sees anything when that option is on — with the default, the block below
would never run:

```kotlin
import com.logduck.LogDuckClient
import com.logduck.LogDuckEvent
import com.logduck.LogDuckException
import java.time.Instant

val logduck = LogDuckClient(
    apiKey = System.getenv("LOGDUCK_API_KEY"),
    source = "checkout-api",
    throwOnError = true,      // required, or the catch below never fires
)

// Your own queue — the SDK does not provide one.
data class QueuedEvent(val event: LogDuckEvent, val notBefore: Instant)
val retryQueue = mutableListOf<QueuedEvent>()

val event = LogDuckEvent(type = "order.placed", subject = "order_9127")

try {
    logduck.send(event)
} catch (error: LogDuckException) {
    error.retryAfter?.let { wait ->
        // Rate limited for longer than the client will wait — queue it rather than lose it.
        retryQueue += QueuedEvent(event, Instant.now().plus(wait))
    }
}
```

`LogDuckException` carries `status`, `body`, `retryAfter` and `code`, the
server's error code. Its message is the server's own when the response has one,
except on a 429, where it also says how long to wait.

| Status | `code` | Meaning |
|---|---|---|
| 400 | `VALIDATION_ERROR` | The event is invalid; the message says which field |
| 401 | `AUTHENTICATION_ERROR` | API key missing, invalid, expired or revoked |
| 403 | `AUTHORIZATION_ERROR` | Project or environment archived, or the key does not allow this origin |
| 413 | `PAYLOAD_TOO_LARGE` | Request body over 64 KiB |
| 429 | `RATE_LIMIT_ERROR` | Per-key rate limit; `retryAfter` says when |
| 429 | `EVENT_CAP_EXCEEDED` | The project's monthly event cap is reached; `retryAfter` is the time to the reset, or `null` if unknown |

Problems the SDK catches before sending — a field too long, `data` over 56 KiB,
an API key that is missing, empty or not printable ASCII, a `baseUrl` that is not
https (plain http is allowed for localhost only) — fail the same way, with status
400 and no `code`, and are never retried. A whole request body over 64 KiB is
refused before sending too, with status 413 and `PAYLOAD_TOO_LARGE`.

## Retries and rate limits

### The SDK sets `Idempotency-Key` for you

Every call generates an `Idempotency-Key` header, and reuses the **same** key on
the retry. The server deduplicates on it, so an event that timed out and got
retried is recorded once rather than twice.

You never set this header yourself. It is the main thing the SDK does for you
that raw HTTP does not — the endpoint *requires* the header (16–36 characters of
`[A-Za-z0-9_-]`) and rejects requests without one.

### What gets retried

| Response | Behaviour |
|---|---|
| 5xx, network failure, timeout | retried once after 1 second |
| 429 | retried once after the server's `Retry-After`, but only if that fits inside `maxRetryDelay` |
| 429 `EVENT_CAP_EXCEEDED` | never retried — nothing is accepted until the billing cycle resets |
| Any other non-2xx (4xx, 3xx) | never retried — it will fail identically the second time |

`timeout` bounds each attempt as a whole. A send never blocks longer than
`timeout + maxRetryDelay` (40 s by default): the retry is attempted only when
its wait fits in what is left, and gets only the remainder. Running out is
reported as a timeout. Cancelling the calling coroutine cancels the send.

A transport you pass yourself owns its own timeouts: the client stops waiting
after `timeout`, but the request runs on until the transport ends it.

The server rate-limits each API key in fixed one-minute windows, so `Retry-After`
can be as much as 60 seconds. Blocking your caller that long is rarely
acceptable, so beyond `maxRetryDelay` the client gives up immediately and puts
the remaining wait on `error.retryAfter`, letting you queue the event instead of
losing it.

## What the server adds

Every event comes back with more on it than you sent. LogDuck resolves the
request itself and stores the result as flat fields you cannot set — an event
can never claim an origin that is not its own:

| Field | |
|---|---|
| `requestip`, `requestagent` | The address and User-Agent the request came from. Server keys only |
| `requestdevice`, `requestbrowser`, `requestuaversion` | Device and browser classified from the User-Agent, and the classifier's version. Client keys only — they get no `requestip` or `requestagent` |
| `sourcetype` | The key's source type, e.g. `client` |
| `requestcountry`, `requestcontinent` | ISO 3166-1 alpha-2, and one of `AF`/`AN`/`AS`/`EU`/`NA`/`OC`/`SA` |
| `requestregion` | First-level subdivision — state, province or region — by name |
| `requestcity`, `requestcityid` | City name, and its GeoNames id, which tells Portland, Oregon from Portland, Maine |
| `requestlat`, `requestlon` | The city's approximate centre, as decimal-degree strings |
| `requesttimezone` | IANA name, e.g. `Europe/Brussels` |

A country resolves for nearly every routable address; a city for rather fewer.
Region and city are independent, so an address can resolve to one without the
other — do not guard one on the other. The last four are present **only**
alongside a city, and absent rather than guessed: the database answers them for
a country-only lookup too, from the country's centroid, which for anywhere
larger than a small country is wrong for most of the people in it.

These locate a city, not a device — the underlying accuracy radius is typically
5–200 km. If you need finer, resolve it yourself and put it in the event's data.

## Using the API without the SDK

The SDK is a convenience, not a requirement — `POST /v1/events` is a plain JSON
endpoint over HTTPS, usable from any language or from `curl`:

```bash
curl -X POST https://api.logduck.com/v1/events \
  -H "X-API-Key: ld_your_key_here" \
  -H "Idempotency-Key: $(uuidgen)" \
  -H "Content-Type: application/json" \
  -d '{"type":"order.placed","source":"checkout-api","subject":"order_9127"}'
```

Full request and response reference:
**[logduck.com/docs#api-reference](https://logduck.com/docs#api-reference)**.

Going direct means you take on what the SDK handles: generating a valid
`Idempotency-Key` per event and reusing it across retries, honouring
`Retry-After` on a 429, and deciding which failures are worth retrying.

## Site usage: screens and app lifecycle

`LogDuckUsage` records screen views and app lifecycle for the dashboard's Site
tab. These are hits, not events: no push, no webhooks, no alerts.

It needs a **client** key with **allow requests without an origin** switched on
in the dashboard — an app sends no `Origin` header. Not your server API key. An
Android app also needs the `android.permission.INTERNET` permission.

The lifecycle wiring below uses `ProcessLifecycleOwner`, from
`androidx.lifecycle:lifecycle-process`:

```kotlin
implementation("androidx.lifecycle:lifecycle-process:2.8.7")
```

```kotlin
import android.app.Application
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.logduck.LogDuckUsage
import com.logduck.UsageStorage
import java.io.File

class App : Application() {
    lateinit var usage: LogDuckUsage

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("logduck", MODE_PRIVATE)
        usage = LogDuckUsage(
            key = "ld_...",                          // required — a client key
            appId = packageName,                     // required — sent as `host`
            storage = object : UsageStorage {        // keeps the install flag and install id
                override fun get(key: String) = prefs.getString(key, null)
                override fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()
                override fun remove(key: String) = prefs.edit().remove(key).apply()
            },
            appVersion = BuildConfig.VERSION_NAME,
            osVersion = "Android ${Build.VERSION.RELEASE}",  // reads like iOS's "iOS 17.5"
            queueDir = File(filesDir, "logduck"),   // optional — keeps unsent hits across launches
            // userId = "user_42",                   // optional — the signed-in user, if known at launch
        )

        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                usage.open()        // counts once per process
                usage.foreground()
            }
            override fun onStop(owner: LifecycleOwner) = usage.background()
        })
    }
}

// In each screen:
usage.screen("Checkout")
```

Call `open()` there and not in `onCreate`, which also runs when a push or a
background job starts the process without showing the app.

The SDK has no Android dependency, so it installs no hooks of its own — the
observer above is the wiring. On a plain JVM, use `FileUsageStorage(dir)` and
call `usage.close()` before exiting: it sends what is queued, waiting up to 2
seconds (`close(timeout)` to change that). With `queueDir` set the queue is on
disk before that send starts, so hits survive a JVM that exits mid-send.

**What is sent.** `screen.view` (with `screen`, and `previousscreen` from the
call before), `app.install` (once ever), `app.open` (once per process),
`app.foreground` and `app.background`. Every hit carries a random id, the time,
the platform (`android`, or `jvm` anywhere else), your `appId` (cut to 253
characters), app and OS version, the SDK version, a session id, and any `dimensions` (at most ten lowercase keys, never an
identifier). The session id lives in memory and is renewed after 30 minutes in
the background.

**Batching.** Hits are sent in batches of up to 50 and 64 KiB, a second after
the first one queues. `background()` sends at once, in one request, and no
timer runs until `foreground()`. A failed send keeps the hits for the next one
(up to 500, on disk when `queueDir` is set); after a 429 nothing is sent until
its `Retry-After` has passed. A 413 splits the batch in half; any other 4xx
drops it and logs one warning. A hit that waited more than 7 days is recorded
with the time it arrived. Every method returns at once and is safe from
any thread.

**Consent and identity.** Anonymous by default: nothing that identifies the
device or the user is stored. Before consent only two things are written: the
flag that `app.install` was sent and, with `queueDir` set, the hits waiting to be
sent, with their session id.

```kotlin
usage.consent(true)       // mints a random install id, stores it, sends it as `installid`
usage.consent(false)      // deletes it, and strips it from hits still queued
usage.identify("user_42") // at sign-in: sends `userid` and `loggedin`; never stored
usage.clearIdentity()     // at sign-out: forgets the user id
```

When you know the signed-in user at launch, pass `userId` to the constructor
instead of calling `identify`: every hit is then linked to them, `app.open`
included.

The user ID is never written to `queueDir`, so a hit sent by a later launch has
none. A waiting hit keeps its install ID; withdrawing consent strips it.

Android's Auto Backup copies `SharedPreferences` and `filesDir` to a new phone, the
install ID included. Exclude both in your backup rules if a new phone should count
as a new install.

The server keeps `installid` and `userid` only once your organization has
switched identity collection on in the dashboard.

## Dependencies

kotlinx-coroutines and kotlinx-serialization, both `api` dependencies since they
appear in the public surface.

HTTP goes through `HttpURLConnection` rather than `java.net.http.HttpClient`,
because the latter does not exist on Android at any API level and the same
artifact is meant to work there. To use OkHttp or anything else, implement
`LogDuckTransport` — which is also the injection point for tests, so nothing has
to touch the network:

```kotlin
import com.logduck.LogDuckClient
import com.logduck.LogDuckTransport
import com.logduck.TransportResponse

val stub = LogDuckTransport { _ ->
    TransportResponse(
        status = 200,
        body = """{"success":true,"eventId":"evt_1","time":"2026-01-01T00:00:00Z"}""",
        headers = emptyMap(),
    )
}

val logduck = LogDuckClient(
    apiKey = "ld_test",
    source = "tests",
    transport = stub,
)
```

## Logging

Warnings go to stderr by default. Pass any `LogDuckLogger` to redirect them:

```kotlin
import com.logduck.LogDuckClient
import org.slf4j.LoggerFactory

val log = LoggerFactory.getLogger("logduck")

val logduck = LogDuckClient(
    apiKey = System.getenv("LOGDUCK_API_KEY"),
    source = "checkout-api",
    logger = { message, error -> log.warn(message, error) },
)
```

## Development

```bash
./gradlew build
./gradlew test -PtestJdk=25   # run the tests on another JDK; default is the Java 11 toolchain
```

Gradle needs JDK 17 or newer to run; the build compiles Java 11 bytecode
through a toolchain it downloads if missing.

The public API is under `explicitApi()` — every public declaration needs an
explicit visibility and return type, so adding to the compatibility surface is
deliberate rather than accidental.

Releases are published by CI to Maven Central. Bump `version` in
`build.gradle.kts` **and** `SDK_VERSION` in `LogDuckClient.kt`, commit, then
`git tag vX.Y.Z && git push origin vX.Y.Z`. The workflow refuses the release if
any of the three disagree, or if the version already exists on Central.

## License

MIT
