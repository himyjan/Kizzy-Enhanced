import org.gradle.api.JavaVersion
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.serialization)
    `java-library`
}

// Run with JDK 28 toolchain while emitting Java 21 bytecode for Android D8/R8 & KSP compatibility.
extensions.configure<JavaPluginExtension> {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(28))
    }
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

extensions.configure<KotlinJvmProjectExtension> {
    jvmToolchain(28)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(projects.domain)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.bundles.network.ktor)
    testImplementation(libs.junit)
    // Deterministic virtual-time tests for coroutine coordinators (no Thread.sleep).
    testImplementation(libs.kotlinx.coroutines.test)
}