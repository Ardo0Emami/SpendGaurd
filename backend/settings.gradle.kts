plugins {
    // Auto-provisions the Java 21 toolchain (host JDK may be older).
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "spendguard-core-api"
