package com.logduck

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Properties
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where [LogDuckUsage] keeps the two values that must outlive the process: the
 * install id (only after [LogDuckUsage.consent]) and the flag that `app.install`
 * was sent.
 *
 * On Android, back it with `SharedPreferences`; on a plain JVM use
 * [FileUsageStorage]. Called from the SDK's background thread only.
 */
public interface UsageStorage {
    public fun get(key: String): String?
    public fun put(key: String, value: String)
    public fun remove(key: String)
}

/**
 * A [UsageStorage] in a properties file inside [dir], for a plain JVM.
 *
 * Nothing touches the disk until the SDK's background thread first asks for a
 * value, and nothing it does throws: a file it cannot read is logged to
 * [logger] and replaced, and a failed write is logged and kept in memory.
 */
public class FileUsageStorage @JvmOverloads constructor(
    dir: File,
    private val logger: LogDuckLogger = StderrLogger,
) : UsageStorage {
    private val file = File(dir, "logduck-usage.properties")
    private val properties by lazy(::load)

    @Synchronized
    override fun get(key: String): String? = properties.getProperty(key)

    @Synchronized
    override fun put(key: String, value: String) {
        properties.setProperty(key, value)
        save()
    }

    @Synchronized
    override fun remove(key: String) {
        if (properties.remove(key) != null) save()
    }

    private fun load(): Properties {
        val loaded = Properties()
        if (!file.exists()) return loaded
        return try {
            file.inputStream().use(loaded::load)
            loaded
        } catch (error: Exception) {
            logger.warn("usage: $file is unreadable; starting with empty storage", error)
            Properties()
        }
    }

    private fun save() {
        try {
            file.parentFile?.mkdirs()
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.outputStream().use { properties.store(it, null) }
            replace(temp, file)
        } catch (error: Exception) {
            logger.warn("usage: could not save $file", error)
        }
    }
}

/**
 * Moves [temp] over [target] in one step, so a crash mid-write leaves either
 * the old file or the new one, never a truncated one. A rename within one
 * directory is atomic on Android and every Unix; Windows refuses to rename
 * over an existing file, hence the second try.
 */
internal fun replace(temp: File, target: File) {
    if (temp.renameTo(target)) return
    target.delete()
    if (!temp.renameTo(target)) throw IOException("could not replace $target")
}

/**
 * The usage surface for a native app: screen views and app lifecycle, for the
 * dashboard's Site tab. Hits are never events — no push, no webhooks, no alerts.
 *
 * ```kotlin
 * val usage = LogDuckUsage(key = "ld_...", appId = "com.example.app")
 * usage.open()
 * usage.screen("Checkout")
 * ```
 *
 * Anonymous until [consent]: nothing that identifies the device is stored, and
 * the session id lives in memory. Every method is safe from any thread and
 * returns at once — the work happens on one background daemon thread. Create
 * one instance per process.
 *
 * Every hit carries its platform: `android` on Android, `jvm` anywhere else.
 *
 * Android: needs minSdk 26 (it uses `java.time`).
 */
public class LogDuckUsage internal constructor(
    key: String,
    appId: String,
    userId: String?,
    storage: UsageStorage?,
    private val appVersion: String?,
    private val osVersion: String?,
    queueDir: File?,
    dimensions: Map<String, String>?,
    baseUrl: String,
    private val transport: LogDuckTransport,
    private val logger: LogDuckLogger,
    private val flushInterval: Duration,
    private val retryEnabled: Boolean,
    private val clock: Clock,
) {
    /**
     * Creates the tracker. Only [key] and [appId] are required.
     *
     * @param key A **client** key (`ld_...`) with "allow requests without an
     *   origin" switched on in the dashboard: an app sends no `Origin` header.
     * @param appId The app identifier, e.g. the Android application id. Sent as
     *   `host`, cut to the server's 253 characters.
     * @param userId Your own id for the signed-in user, when you know it at
     *   launch: every hit is linked to it, `app.open` included. For a sign-in
     *   that happens later, use [identify].
     * @param storage Keeps the install id and the installed flag across
     *   launches. `null` keeps them in memory, so `app.install` is then sent on
     *   every launch.
     * @param appVersion Your app's version name, e.g. `BuildConfig.VERSION_NAME`.
     * @param osVersion The OS version, e.g. `Build.VERSION.RELEASE`.
     * @param queueDir Where hits that could not be sent wait for the next launch
     *   (at most 500, oldest dropped). `null` keeps them in memory only.
     * @param dimensions Attached to every hit: at most ten lowercase keys with
     *   values of at most 256 characters. Never an identifier.
     * @param baseUrl Override only for a self-hosted deployment or in tests.
     * @param transport Swap the HTTP layer, mainly for tests.
     * @param logger Where warnings go.
     */
    @JvmOverloads
    public constructor(
        key: String,
        appId: String,
        userId: String? = null,
        storage: UsageStorage? = null,
        appVersion: String? = null,
        osVersion: String? = null,
        queueDir: File? = null,
        dimensions: Map<String, String>? = null,
        baseUrl: String = "https://api.logduck.com",
        transport: LogDuckTransport = HttpUrlConnectionTransport(),
        logger: LogDuckLogger = StderrLogger,
    ) : this(
        key, appId, userId, storage, appVersion, osVersion, queueDir, dimensions, baseUrl, transport, logger,
        flushInterval = Duration.ofSeconds(1),
        retryEnabled = true,
        clock = Clock.systemUTC(),
    )

    private val url = "${baseUrl.trimEnd('/')}/v1/usage"

    /** Trimmed, as the events client does: a trailing newline would get every hit refused. */
    private val key = key.trim()
    private val userAgent = "LogDuck-Kotlin/${LogDuckClient.SDK_VERSION}"
    private val json = Json
    private val storage: UsageStorage = storage ?: MemoryStorage()
    private val queueFile = queueDir?.let { File(it, "logduck-usage-queue.json") }
    private val host = appId.take(HOST_LIMIT)

    @Volatile private var worker: Thread? = null
    private val executor =
        ScheduledThreadPoolExecutor(1) { runnable ->
            Thread(runnable, "logduck-usage").apply { isDaemon = true }.also { worker = it }
        }.apply {
            // close() waits for the final flush; a pending flush timer must not
            // hold the executor open for its whole delay once it is shut down.
            removeOnCancelPolicy = true
            executeExistingDelayedTasksAfterShutdownPolicy = false
        }
    private val closed = AtomicBoolean(false)

    // Everything below is touched only on the executor thread.
    private val queue = ArrayDeque<JsonObject>()
    private var timer: ScheduledFuture<*>? = null
    private var dimensions: Map<String, String>? = null
    private var sessionId = randomId()
    private var backgroundedAt: Instant? = null
    private var installId: String? = null
    private var userId: String? = cleanUserId(userId)
    private var lastScreen: String? = null
    private var opened = false
    private var persisted = false
    private var warnedRefused = false
    private var finalFlushDone = false

    /** No send before this: the server answered 429 (or sent Retry-After). */
    private var notBefore: Instant? = null

    /** Bytes of `{"key":…,"hits":[]}`, the part of every body that is not a hit. */
    private val bodyOverhead: Int by lazy { utf8Size(body(emptyList())) }

    init {
        if (this.key.isEmpty()) warn("no key configured - every request will be refused")
        if (appId.isEmpty()) warn("no appId configured - hits cannot be attributed")
        if (appId.length > HOST_LIMIT) warn("appId is longer than $HOST_LIMIT characters - it is cut to fit")
        submit {
            this.dimensions = cleanDimensions(dimensions)
            installId = this.storage.get(INSTALL_ID_KEY)
            loadQueue()
            if (queue.isNotEmpty()) scheduleTimer()
        }
    }

    /**
     * Records a `screen.view`. [previous] defaults to the name passed to the
     * previous call in this session. A blank name is ignored.
     */
    @JvmOverloads
    public fun screen(name: String, previous: String? = null) {
        val at = clock.instant()
        val screen = name.trim().take(SCREEN_LIMIT)
        if (screen.isEmpty()) return
        submit(hit = true) {
            val previousScreen = (previous ?: lastScreen)?.take(SCREEN_LIMIT)
            lastScreen = screen
            enqueue("screen.view", at) {
                put("screen", screen)
                previousScreen?.let { put("previousscreen", it) }
            }
        }
    }

    /**
     * Records `app.open`, once per process; the first time ever it is preceded
     * by `app.install`. Call it from `Application.onCreate`.
     */
    public fun open() {
        val at = clock.instant()
        submit(hit = true) {
            if (opened) return@submit
            opened = true
            if (storage.get(INSTALLED_KEY) == null) {
                storage.put(INSTALLED_KEY, "1")
                enqueue("app.install", at)
            }
            enqueue("app.open", at)
        }
    }

    /**
     * Records `app.foreground` when the app returns from the background; does
     * nothing otherwise, so a cold start records `app.open` only. After 30
     * minutes or more in the background a new session starts.
     */
    public fun foreground() {
        val at = clock.instant()
        submit(hit = true) {
            val since = backgroundedAt ?: return@submit
            if (Duration.between(since, at) >= SESSION_TIMEOUT) {
                sessionId = randomId()
                lastScreen = null
            }
            backgroundedAt = null
            enqueue("app.foreground", at)
        }
    }

    /**
     * Records `app.background` and sends what is queued in a single request.
     * No timer runs until [foreground].
     */
    public fun background() {
        val at = clock.instant()
        submit(hit = true) {
            backgroundedAt = at
            enqueue("app.background", at)
            cancelTimer()
            // On disk before the send, in case the process dies during it.
            saveQueue()
            sendBatches(background = true)
        }
    }

    /**
     * Records that the user consented to being recognised across launches.
     * `true` mints a random install id, stores it and attaches it to every
     * later hit; `false` deletes it and strips it from hits still queued.
     * Nothing identifying is stored before this.
     */
    public fun consent(granted: Boolean) {
        submit {
            if (!granted) {
                installId = null
                storage.remove(INSTALL_ID_KEY)
                if (queue.any { "installid" in it }) {
                    val stripped = queue.map { hit -> JsonObject(hit - "installid") }
                    queue.clear()
                    queue.addAll(stripped)
                    if (persisted) saveQueue()
                }
            } else if (installId == null) {
                installId = randomId().also { storage.put(INSTALL_ID_KEY, it) }
            }
        }
    }

    /**
     * Links later hits to your own user id from a signed-in session, and marks
     * them logged in. Stores nothing on the device. When the user is known at
     * launch, pass `userId` to the constructor instead.
     */
    public fun identify(userId: String) {
        submit { this.userId = cleanUserId(userId) }
    }

    /**
     * Forgets the user id, at sign-out: later hits are no longer linked to it.
     * The install id is separate; `consent(false)` deletes that.
     */
    public fun clearIdentity() {
        submit { userId = null }
    }

    /** Replaces the dimensions attached to every later hit. */
    public fun setDimensions(dimensions: Map<String, String>?) {
        submit { this.dimensions = cleanDimensions(dimensions) }
    }

    /** Sends whatever is queued now. */
    public fun flush() {
        submit {
            cancelTimer()
            sendBatches(background = false)
        }
    }

    /**
     * Sends what is queued and stops the background thread, waiting up to
     * [timeout] (2 seconds by default) for that last send so a plain JVM does
     * not exit before it.
     * With `queueDir` set, the queue is written to disk before that send, so
     * hits survive even when the process exits while it is still running.
     * A hit recorded once close() has begun is saved there too, or, without
     * `queueDir`, dropped with a warning. Later calls do nothing.
     */
    @JvmOverloads
    public fun close(timeout: Duration = CLOSE_TIMEOUT) {
        if (!closed.compareAndSet(false, true)) return
        try {
            executor.execute {
                cancelTimer()
                // On disk before the send, in case the process exits during it.
                saveQueue()
                sendBatches(background = false)
                finalFlushDone = true
            }
        } catch (_: RejectedExecutionException) {
        }
        executor.shutdown()
        // From the SDK's own thread (a logger or storage calling back), waiting
        // would only wait for ourselves.
        if (Thread.currentThread() === worker) return
        try {
            executor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** Blocks until every task submitted so far has run. For tests. */
    internal fun awaitIdle() {
        executor.submit {}.get(10, TimeUnit.SECONDS)
    }

    // -- the queue -----------------------------------------------------------

    /** [hit]: whether [task] records a hit, which must not vanish without a word. */
    private fun submit(hit: Boolean = false, task: () -> Unit) {
        if (closed.get()) {
            if (hit) warn("a hit was dropped: close() was called")
            return
        }
        try {
            executor.execute {
                try {
                    task()
                } catch (error: Exception) {
                    logger.warn("usage: ${error.message}", error)
                }
            }
        } catch (_: RejectedExecutionException) {
            // Closed concurrently.
            if (hit) warn("a hit was dropped: close() was called")
        }
    }

    private fun enqueue(type: String, at: Instant, fields: JsonObjectBuilder.() -> Unit = {}) {
        queue.addLast(
            buildJsonObject {
                put("id", randomId())
                put("type", type)
                put("time", DateTimeFormatter.ISO_INSTANT.format(at))
                put("platform", PLATFORM)
                put("host", host)
                put("sessionid", sessionId)
                appVersion?.let { put("appversion", it.take(VERSION_LIMIT)) }
                osVersion?.let { put("osversion", it.take(VERSION_LIMIT)) }
                put("sdkversion", LogDuckClient.SDK_VERSION)
                put("samplerate", 1)
                dimensions?.let { map ->
                    put("dimensions", JsonObject(map.mapValues { JsonPrimitive(it.value) }))
                }
                installId?.let { put("installid", it) }
                userId?.let {
                    put("userid", it)
                    put("loggedin", true)
                }
                fields()
            },
        )
        while (queue.size > QUEUE_LIMIT) queue.removeFirst()

        // Recorded after close()'s final send: nothing will send it now.
        if (finalFlushDone) {
            if (queueFile != null) {
                saveQueue()
            } else {
                queue.removeLast()
                warn("a hit was dropped: it arrived after close() had sent the queue")
            }
            return
        }

        // In the background only background() itself sends, once.
        if (backgroundedAt != null) return
        if (queue.size >= HITS_PER_REQUEST && !held()) {
            cancelTimer()
            sendBatches(background = false)
        } else {
            scheduleTimer()
        }
    }

    private fun scheduleTimer() {
        if (timer != null || closed.get()) return
        // Not before a rate limit has lapsed.
        val hold = notBefore?.let { Duration.between(clock.instant(), it) }
        val delay = maxOf(flushInterval, hold ?: Duration.ZERO)
        timer = try {
            executor.schedule(
                {
                    timer = null
                    sendBatches(background = false)
                },
                delay.toMillis(),
                TimeUnit.MILLISECONDS,
            )
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun cancelTimer() {
        timer?.cancel(false)
        timer = null
    }

    /**
     * In the foreground, sends batch after batch until the queue is empty or a
     * send fails. In the background, sends one batch, without a retry: one
     * network call per [background]. Nothing is sent while a rate limit holds.
     */
    private fun sendBatches(background: Boolean) {
        var failed = held()
        while (!failed && queue.isNotEmpty()) {
            failed = !sendFront(batchSize(), retry = retryEnabled && !background)
            if (background) break
        }
        // Hits that are still here wait for the next flush; nothing reschedules
        // it, so an offline device does not wake up every second to fail again.
        if (failed || background || persisted) saveQueue()
    }

    /** Whether a rate limit still holds sends back. */
    private fun held(): Boolean {
        val until = notBefore ?: return false
        if (clock.instant() < until) return true
        notBefore = null
        return false
    }

    /**
     * How many hits from the front make one request: at most
     * [HITS_PER_REQUEST], and at most [MAX_BODY_BYTES] of body. Always at least
     * one, so an oversized hit is still tried, and dropped on its 413.
     */
    private fun batchSize(): Int {
        var bytes = bodyOverhead
        var count = 0
        for (hit in queue) {
            if (count == HITS_PER_REQUEST) break
            val size = utf8Size(json.encodeToString(JsonObject.serializer(), hit)) + if (count > 0) 1 else 0
            if (count > 0 && bytes + size > MAX_BODY_BYTES) break
            bytes += size
            count++
        }
        return count
    }

    /**
     * Sends the first [count] queued hits and removes what the server took or
     * refused. A 413 splits the batch in half and sends each half; a single
     * hit that is still too large is dropped. Returns false when a send
     * failed and the rest must wait.
     */
    private fun sendFront(count: Int, retry: Boolean): Boolean {
        val batch = queue.take(count)
        return when (send(batch, retry)) {
            Outcome.Sent, Outcome.Refused -> {
                repeat(count) { queue.removeFirst() }
                true
            }
            Outcome.TooLarge -> if (count == 1) {
                warn("a hit was dropped: the server refused it as too large")
                queue.removeFirst()
                true
            } else {
                val half = count / 2
                sendFront(half, retry) && sendFront(count - half, retry)
            }
            Outcome.Failed -> false
        }
    }

    private enum class Outcome { Sent, Refused, TooLarge, Failed }

    private fun body(batch: List<JsonObject>): String = json.encodeToString(
        JsonObject.serializer(),
        buildJsonObject {
            put("key", key)
            put("hits", JsonArray(batch))
        },
    )

    private fun send(batch: List<JsonObject>, retry: Boolean): Outcome {
        val request = TransportRequest(
            url = url,
            headers = mapOf("Content-Type" to "text/plain", "User-Agent" to userAgent),
            body = body(batch),
        )
        val maxAttempts = if (retry) 2 else 1

        for (attempt in 1..maxAttempts) {
            var retryAfterHeader: String? = null
            val decision = try {
                val response = transport.perform(request)
                retryAfterHeader = response.header("Retry-After")
                RetryPolicy.decide(
                    status = response.status,
                    retryAfterHeader = retryAfterHeader,
                    body = response.body,
                    attempt = attempt,
                    maxAttempts = maxAttempts,
                    // Never wait out a rate-limit window on this thread; the
                    // hits stay queued instead.
                    maxRetryDelay = Duration.ZERO,
                )
            } catch (error: Exception) {
                RetryPolicy.decideTransportFailure(error, attempt, maxAttempts)
            }

            when (decision) {
                RetryDecision.Succeed -> return Outcome.Sent
                is RetryDecision.Retry -> Thread.sleep(decision.delay.toMillis())
                is RetryDecision.Fail -> {
                    val status = decision.error.status
                    if (status == 413) return Outcome.TooLarge
                    if (status == null || status == 429 || status >= 500) {
                        // Every device on this key shares the limiter, so
                        // sending again before the window ends only extends it.
                        val wait = if (status == 429) {
                            decision.error.retryAfter
                        } else {
                            RetryPolicy.parseRetryAfterOrNull(retryAfterHeader)
                        }
                        // Capped, because an absurd header would overflow Instant.
                        wait?.let { notBefore = clock.instant().plus(minOf(it, MAX_HOLD)) }
                        return Outcome.Failed
                    }
                    if (!warnedRefused) {
                        warnedRefused = true
                        warn("the server answered $status; these hits are not being recorded", decision.error)
                    }
                    return Outcome.Refused
                }
            }
        }
        return Outcome.Failed
    }

    // -- offline persistence -------------------------------------------------

    private fun loadQueue() {
        val file = queueFile ?: return
        if (!file.exists()) return
        try {
            json.parseToJsonElement(file.readText()).let { it as JsonArray }
                .takeLast(QUEUE_LIMIT)
                .forEach { queue.addLast(it.jsonObject) }
            persisted = true
        } catch (error: Exception) {
            warn("discarded an unreadable offline queue", error)
            file.delete()
        }
    }

    private fun saveQueue() {
        val file = queueFile ?: return
        try {
            if (queue.isEmpty()) {
                file.delete()
                persisted = false
            } else {
                file.parentFile?.mkdirs()
                // Written whole to a temporary file, then renamed over the
                // queue, so a crash mid-write never leaves a truncated file.
                val temp = File(file.parentFile, "${file.name}.tmp")
                temp.writeText(json.encodeToString(JsonArray.serializer(), JsonArray(queue.toList())))
                replace(temp, file)
                persisted = true
            }
        } catch (error: IOException) {
            warn("could not save the offline queue", error)
        }
    }

    // -- helpers -------------------------------------------------------------

    private fun cleanDimensions(input: Map<String, String>?): Map<String, String>? {
        if (input == null) return null
        val out = LinkedHashMap<String, String>()
        for ((key, value) in input) {
            when {
                !DIMENSION_KEY.matches(key) ->
                    warn("dimension \"$key\" dropped: keys are lowercase identifiers of at most 64 characters")
                key in RESERVED_DIMENSION_KEYS ->
                    warn("dimension \"$key\" dropped: dimensions must not carry an identifier")
                out.size >= DIMENSION_KEYS_MAX ->
                    warn("dimension \"$key\" dropped: at most $DIMENSION_KEYS_MAX dimensions")
                else -> out[key] = value.take(DIMENSION_VALUE_MAX)
            }
        }
        return out.ifEmpty { null }
    }

    private fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    private fun warn(message: String, error: Throwable? = null) {
        logger.warn("usage: $message", error)
    }

    private class MemoryStorage : UsageStorage {
        private val values = HashMap<String, String>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    internal companion object {
        const val HITS_PER_REQUEST = 50

        /** The server answers 413 to a body over 64 KiB. */
        const val MAX_BODY_BYTES = 65_536
        const val HOST_LIMIT = 253

        /** Trimmed and cut to the server's limit; null when nothing is left. */
        fun cleanUserId(userId: String?): String? = userId?.trim()?.take(USER_ID_LIMIT)?.ifEmpty { null }

        /** As the server names them (`HIT_PLATFORMS` in its `hit.ts`); it stores any other as `other`. */
        val PLATFORM: String = platformOf(System.getProperty("java.vm.name"))

        /** Android's runtime calls itself Dalvik, ART included. */
        fun platformOf(vmName: String?): String = if (vmName == "Dalvik") "android" else "jvm"
        // Under Android's 5-second ANR threshold, in case close() is called on
        // the main thread.
        val CLOSE_TIMEOUT: Duration = Duration.ofSeconds(2)
        const val QUEUE_LIMIT = 500
        const val SCREEN_LIMIT = 128
        const val USER_ID_LIMIT = 128
        const val VERSION_LIMIT = 64
        const val DIMENSION_KEYS_MAX = 10
        const val DIMENSION_VALUE_MAX = 256
        const val INSTALL_ID_KEY = "logduck.installid"
        const val INSTALLED_KEY = "logduck.installed"
        val SESSION_TIMEOUT: Duration = Duration.ofMinutes(30)

        /** The longest `Retry-After` honoured. */
        val MAX_HOLD: Duration = Duration.ofDays(31)
        private val DIMENSION_KEY = Regex("^[a-z][a-z0-9_]{0,63}$")

        // Copied from RESERVED_DIMENSION_KEYS in the LogDuck server's
        // functions/src/shared/schemas/hit.ts. The server refuses a whole hit
        // that carries one of these, so they are dropped here instead.
        private val RESERVED_DIMENSION_KEYS = setOf(
            "id", "uid", "sub", "ip", "email", "mail", "phone", "name", "username", "address",
            "user", "userid", "user_id", "visitor", "visitorid", "visitor_id", "session", "sessionid", "session_id",
            "customer_id", "customerid", "member_id", "memberid", "account_id", "accountid",
            "device_id", "deviceid", "install_id", "installid", "token", "fingerprint",
        )

        fun randomId(): String = UUID.randomUUID().toString().replace("-", "")
    }
}
