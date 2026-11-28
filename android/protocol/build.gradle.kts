// Pure JVM module: the synq protocol (framing, messages, identity, pairing URI, file names).
// No Android dependencies, so its tests run on the JVM against protocol/vectors.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    val vectors = rootProject.projectDir.resolve("../protocol/vectors").canonicalFile
    inputs.dir(vectors)  // re-run tests when vectors change
    systemProperty("synq.vectors", vectors.path)
}
