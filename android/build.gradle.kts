// Declared here so all modules share one Kotlin Gradle plugin version (AGP's built-in
// Kotlin uses the KGP on this classpath).
plugins {
    id("com.android.application") apply false
    id("org.jetbrains.kotlin.jvm") apply false
    id("org.jetbrains.kotlin.plugin.serialization") apply false
}
