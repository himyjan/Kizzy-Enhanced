import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.serialization)
}

// Force JDK 28 toolchain and Java 28 bytecode (major 72).
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(28))
    }
    sourceCompatibility = JavaVersion.toVersion(28)
    targetCompatibility = JavaVersion.toVersion(28)
}

// Force Kotlin compiler to JDK 28 toolchain and JVM 28 target.
kotlin {
    jvmToolchain(28)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_28)
    }
}

dependencies {
    // Pure JVM coroutines, serialization, and DI annotations.
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jakarta.inject)
}