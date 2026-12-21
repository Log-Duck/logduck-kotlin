// A separate build, not part of the library's: it plays a customer's project
// on the oldest Kotlin this SDK promises to support. CI runs it in the
// "consumer" job against the artifact published to a local repository.
rootProject.name = "consumer-check"
