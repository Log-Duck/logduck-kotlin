# Changelog

All notable changes to this SDK. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/).

## [1.2.0-beta.1] - 2026-12-23

The first beta. Until 1.2.0, a new beta may contain breaking changes; this file lists them.

### Added

- `userId` on an event: the end user who acted, with the client's `userId` as the default for events that set none.
- `LogDuckUsageOptions.userId`, so `app.open` is linked to the user too, and `LogDuckUsage.clearIdentity()` for sign-out.
- Where the end user is: `userIp`, `userCountry`, `userRegion`, `userCity`, `userLatitude` and `userLongitude`.
- `LogDuckClient.sendAsync(event)`, returning a `CompletableFuture`, for Java
  callers who must not block.
- `LogDuckEvent.builder(type)`, so Java can set `data` without passing nulls.
- `LogDuckException.code`: the server's error code, e.g. `EVENT_CAP_EXCEEDED`.
- `LogDuckUsage.close(timeout)`; `close()` now waits up to 2 seconds for the
  final send.
- `LogDuckUsage.screen(name)` is callable from Java without `previous`.
- `FileUsageStorage(dir, logger)`, for where its warnings go.
- `LogDuckException.PAYLOAD_TOO_LARGE`.

### Changed

- `LogDuckUsage` reports `jvm` outside Android. Every hit said `android` before.
- An event type the server would refuse, such as `order-placed`, is refused before it is sent.
- `timeout` is the total for one attempt, not a connect timeout plus a
  per-read timeout, and a whole send, retry and waits included, never takes
  longer than `timeout + maxRetryDelay` (40 s by default). It could take
  about 70 s before. A zero or negative `timeout` means no limit.
- The API key is trimmed. An empty key, a key with a control character in it,
  and a `baseUrl` that is not https (http is allowed for localhost only) fail
  every send locally, are never retried, and are reported by
  `validateConfiguration()`.
- A request body over 64 KiB is refused before sending, with status 413 and
  code `PAYLOAD_TOO_LARGE`.
- A 1xx or 3xx response is not retried, and a redirect is not followed, so the
  API key is never passed on to another address.
- `LogDuckUsage` trims its key.
- Error messages are the server's when the response has one; 401, 403 and 413
  have clearer defaults.
- Usage hits are batched by size (64 KiB) as well as count. A 413 splits the
  batch; after a 429 nothing is sent until `Retry-After` has passed.
- `appId` is cut to 253 characters instead of every hit being refused.
- Built with Kotlin 2.5.0 at language and API version 2.2, against
  kotlin-stdlib 2.2.21, kotlinx-coroutines 1.11.0 and
  kotlinx-serialization-json 1.9.0, so Kotlin 2.1 or newer can consume it.
  Still Java 11 bytecode. Tested on JDK 17, 21 and 25.

### Fixed

- `send` threw on `NaN` or infinity in `data`, and overflowed the stack on a
  map that contains itself, despite `throwOnError = false`. Non-finite
  numbers are now sent as `null`, and any encoding failure goes through the
  normal failure path.
- Primitive arrays (`IntArray` and the rest) in `data` were sent as
  `"[I@1b6d3586"`; they are JSON arrays now.
- `data` over 56 KiB is refused before sending, as the server would.
- The monthly event cap (`EVENT_CAP_EXCEEDED`) was reported as a rate limit
  with a 60-second `retryAfter`. It is never retried, and `retryAfter` is the
  time to the reset, or `null` when unknown.
- Cancelling the calling coroutine could return `null` instead of cancelling.
- `LogDuckUsage.close()` lost every queued hit when the JVM exited during
  the final send: the queue is now written to `queueDir` before that send.
  A hit recorded while `close()` runs is saved there too, or dropped with a
  warning, never silently.
- `FileUsageStorage` threw from its constructor on an unreadable file. It now
  reads on the SDK's thread, starts empty with a warning when the file is
  corrupt, and writes through a temporary file and a rename, as the offline
  queue does, so a crash mid-write cannot truncate it.

## [1.1.0] - 2026-10-31

### Added

- `LogDuckUsage`: screen views and app lifecycle for the dashboard's Site tab.

## [1.0.0] - 2026-08-09

First release on Maven Central: events with the flat CloudEvents wire names
(`sessionid`) and a `message` field, one retry on 5xx, network failures and
short rate limits, and a Java-callable API.

[1.2.0-beta.1]: https://github.com/Log-Duck/logduck-kotlin/compare/v1.1.0...v1.2.0-beta.1
[1.1.0]: https://github.com/Log-Duck/logduck-kotlin/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/Log-Duck/logduck-kotlin/releases/tag/v1.0.0
