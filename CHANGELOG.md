# Changelog

All notable changes to this SDK. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and versions follow
[Semantic Versioning](https://semver.org/).

## [1.2.0-beta.1] - 2026-12-23

The first beta. Until 1.2.0, a new beta may contain breaking changes; this file lists them. 1.0.0 and 1.1.0 were pre-launch builds; nothing in this version is kept for them.

### Added

- `LogDuckClient`: sends an event to LogDuck, from Kotlin with `send` and from Java with `sendAsync` or `sendBlocking`. One retry on a 5xx, a network failure or a short rate limit, under one `Idempotency-Key`. Cancelling the coroutine cancels the send.
- Errors are logged and `send` returns `null`, or `LogDuckException` is thrown with `throwOnError`. It carries the server's status, `code` and message, and `retryAfter` on a 429.
- `userId` on an event, with a default on the client, and where the user is: `userIp`, or `userCountry`, `userRegion` and `userCity`, or `userLatitude` and `userLongitude`.
- `LogDuckUsage`: screen views and the app lifecycle for the Site tab, as `android` or `jvm`. Unsent hits wait in `queueDir`, without the user id. Nothing identifying is stored before `consent(true)`. The `userId` parameter, `identify()` and `clearIdentity()` link hits to a signed-in user.
- Checks the event against the server's rules before sending it: field lengths, the type's characters, 56 KiB of `data` and 64 KiB in all.
- A send never blocks longer than `timeout + maxRetryDelay`, retry included (40 seconds by default).
- The API key is sent over https only (http for localhost), never to a redirect's target, and never written to a log.
- Java 11 or later, Android with minSdk 26, Kotlin 2.1 or newer.

[1.2.0-beta.1]: https://github.com/Log-Duck/logduck-kotlin/releases/tag/v1.2.0-beta.1
