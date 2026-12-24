plugins {
    `java-library`
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.serialization") version "2.5.0"
    id("com.vanniktech.maven.publish") version "0.37.0"
}

group = "com.logduck"

// Single source of truth for the version. The release workflow checks the git
// tag against it and refuses to publish when they disagree.
version = "1.2.0-beta.1"

repositories {
    mavenCentral()
}

dependencies {
    // `api` rather than `implementation`: both types appear in the public
    // surface — suspend functions in the client, JsonElement in event data —
    // so a consumer needs them on its own compile classpath.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}

kotlin {
    // Compiled by Kotlin 2.5, but consumable from Kotlin 2.1: a compiler reads
    // metadata one version ahead of its own, so everything published — this
    // artifact's metadata, kotlin-stdlib, and the kotlinx libraries' own
    // stdlib requirement — has to stay on the 2.2 line. Android apps lag the
    // compiler (LogDuck's own was on 2.2.21 when this was set). That is also
    // why kotlinx-serialization is 1.9.0: 1.10+ needs stdlib 2.3+.
    // Coroutines 1.11.0 needs stdlib 2.2.20, which fits.
    coreLibrariesVersion = "2.2.21"
    compilerOptions {
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
    }

    // 11 rather than anything newer: this is meant to work from an Android app
    // (minSdk 26) as well as a server, and Android build tooling is the
    // constraint. Gradle itself needs 17+ to run; that does not move this.
    jvmToolchain(11)

    // The public API is a compatibility promise. Explicit API mode makes adding
    // to it deliberate — every public declaration needs an explicit visibility
    // and return type.
    //
    // Set through the extension rather than as a raw -Xexplicit-api compiler
    // arg: the extension applies it to production sources only, whereas the
    // flag also hits the test source set, where it is pure noise.
    explicitApi()
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }

    // The tests otherwise run on the Java 11 toolchain above, whichever JDK
    // runs Gradle, so a CI matrix over runner JDKs would test 11 every time.
    // `-PtestJdk=25` runs them on that JDK instead.
    providers.gradleProperty("testJdk").orNull?.let { version ->
        javaLauncher.set(
            javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(version)) },
        )
    }
}

mavenPublishing {
    // The Central Portal is the only host since 0.34, so the plugin no longer
    // takes a SonatypeHost argument.
    publishToMavenCentral(automaticRelease = true)
    // Maven Central rejects unsigned artifacts. In CI the key arrives as
    // ORG_GRADLE_PROJECT_signingInMemoryKey, which Gradle surfaces as a
    // project property; locally there usually is none, and signing is skipped
    // so `./gradlew build` works without a GPG setup.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }

    coordinates(group.toString(), "logduck", version.toString())

    pom {
        name.set("LogDuck")
        description.set("Official Kotlin and Java SDK for LogDuck event logging and notifications")
        url.set("https://logduck.com")

        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
            }
        }
        developers {
            developer {
                id.set("logduck")
                name.set("LogDuck")
                url.set("https://logduck.com")
            }
        }
        scm {
            url.set("https://github.com/Log-Duck/logduck-kotlin")
            connection.set("scm:git:git://github.com/Log-Duck/logduck-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/Log-Duck/logduck-kotlin.git")
        }
    }
}
