// Pure JVM module: the client role over TLS (pinning, pairing, control connection, reconnect).
// No Android dependencies, so its tests run on the JVM, including against the Swift host.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":protocol"))
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
}

tasks.test {
    useJUnitPlatform()
    // Interop tests drive the Swift host (apple/SynqKit synq-testhost); scripts/test.sh builds it.
    val testhost = providers.gradleProperty("synq.testhost").orNull
    if (testhost != null) {
        inputs.file(testhost)
        systemProperty("synq.testhost", testhost)
    }
}
