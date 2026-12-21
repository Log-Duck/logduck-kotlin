# Changelog

All notable changes to this SDK. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/).

## [1.2.0] - Unreleased

### Added

- `LogDuckClient.sendAsync(event)`, returning a `CompletableFuture`, for Java
  callers who must not block.
- `LogDuckEvent.builder(type)`, so Java can set `data` without passing nulls.
- `LogDuckException.code`: the server's error code, e.g. `EVENT_CAP_EXCEEDED`.
- `LogDuckUsage.close(timeout)`; `close()` now waits up to 2 seconds for the
  final send.
- `LogDuckUsage.screen(name)` is callable from Java without `previous`.

### Changed

- `timeout` is the total for one attempt, not a connect timeout plus a
  per-read timeout.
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
- The usage offline queue no longer uses `Files.move`, which needs API 26 and
  falls outside default core-library desugaring.

## [1.1.0] - 2026-10-31

### Added

- `LogDuckUsage`: screen views and app lifecycle for the dashboard's Site tab.

## [1.0.0] - 2026-08-09

First release on Maven Central: events with the flat CloudEvents wire names
(`sessionid`) and a `message` field, one retry on 5xx, network failures and
short rate limits, and a Java-callable API.

[1.2.0]: https://github.com/Log-Duck/logduck-kotlin/compare/v1.1.0...HEAD
[1.1.0]: https://github.com/Log-Duck/logduck-kotlin/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/Log-Duck/logduck-kotlin/releases/tag/v1.0.0
