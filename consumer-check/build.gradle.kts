plugins {
    // The oldest Kotlin the README promises. A compiler reads metadata one
    // version ahead, so this fails as soon as kotlin-stdlib or a kotlinx
    // dependency in the SDK's POM moves past the 2.2 line.
    kotlin("jvm") version "2.1.21"
    application
}

repositories {
    maven { url = uri(providers.gradleProperty("logduckRepo").get()) }
    mavenCentral()
}

dependencies {
    implementation("com.logduck:logduck:${providers.gradleProperty("logduckVersion").get()}")
}

application {
    mainClass.set("MainKt")
}
