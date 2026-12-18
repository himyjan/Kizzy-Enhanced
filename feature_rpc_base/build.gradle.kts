import java.util.Properties

plugins {
    alias(libs.plugins.kotlinx.serialization)
    id("kizzy.android.library")
    id("kizzy.android.library.compose")
    id("kizzy.android.feature")
    id("kizzy.android.hilt")
}

// Load optional local secrets (such as Last.fm credentials) from root local.properties
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

// Escape backslashes and quotes so values remain valid Java/Kotlin string literals in BuildConfig
fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

val lastFmApiKey = escapeBuildConfigString(
    localProperties.getProperty("LASTFM_API_KEY")
        ?: System.getenv("LASTFM_API_KEY")
        ?: ""
)

val lastFmSecret = escapeBuildConfigString(
    localProperties.getProperty("LASTFM_SECRET")
        ?: System.getenv("LASTFM_SECRET")
        ?: ""
)

android {
    namespace = "com.himyjan.kizzy.feature_rpc_base"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            matchingFallbacks.add("play")
            buildConfigField("boolean", "ENABLE_USAGE_ACCESS", "false")
            buildConfigField("boolean", "ENABLE_APP_DETECTION", "false")
        }
        create("github") {
            dimension = "distribution"
            matchingFallbacks.add("github")
            buildConfigField("boolean", "ENABLE_USAGE_ACCESS", "true")
            buildConfigField("boolean", "ENABLE_APP_DETECTION", "true")
        }
    }
    buildFeatures {
        // Required so generated BuildConfig exposes LASTFM_API_KEY and LASTFM_SECRET
        buildConfig = true
    }

    defaultConfig {
        buildConfigField("String", "LASTFM_API_KEY", "\"$lastFmApiKey\"")
        buildConfigField("String", "LASTFM_SECRET", "\"$lastFmSecret\"")
    }

    buildTypes {
        // Explicit variant fallback lists when consuming library/project variants
        release {
            matchingFallbacks.clear()
            matchingFallbacks.addAll(listOf("release", "debug"))
        }
        debug {
            matchingFallbacks.clear()
            matchingFallbacks.addAll(listOf("debug", "release"))
        }
    }
}

dependencies {
    // Core AndroidX, Material, and Kotlin serialization
    implementation(libs.material)
    implementation(libs.core.ktx)
    implementation(libs.kotlinx.serialization.json)

    // Image loading via Coil + Ktor 3
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    // Jetpack Compose & Material 3
    implementation(libs.compose.ui)
    implementation(libs.compose.runtime)
    implementation(libs.material3.core)
    implementation(libs.material3.wsc)

    // Persistence, encryption, and background work
    implementation(libs.datastore.preferences)
    implementation(libs.tink.android)
    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)

    // Internal modules (JVM :gateway and :domain, plus Android :data)
    implementation(projects.gateway)
    implementation(projects.domain)
    implementation(projects.data)

    // Ktor HTTP client + JSON content negotiation
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp.android)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.content.negotiation)

    debugImplementation(libs.slf4j.android)
    releaseImplementation(libs.slf4j.nop)

    // Unit testing
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.slf4j.nop)

    // Hilt annotation processor
    ksp(libs.hilt.compiler)
}