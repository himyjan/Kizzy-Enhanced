import com.android.build.api.dsl.LibraryDefaultConfig

plugins {
    id("kizzy.android.library")
    id("kizzy.android.hilt")
    alias(libs.plugins.kotlinx.serialization)
}

android {
    namespace = "com.himyjan.kizzy.data"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_GATEWAY_RPC", "false")
            buildConfigField("boolean", "ENABLE_PLATFORM_SPOOFING", "false")
            buildConfigField("boolean", "ENABLE_APP_DETECTION", "false")
        }
        create("github") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_GATEWAY_RPC", "true")
            buildConfigField("boolean", "ENABLE_PLATFORM_SPOOFING", "true")
            buildConfigField("boolean", "ENABLE_APP_DETECTION", "true")
        }
    }
    defaultConfig {
        buildConfigFieldFromGradleProperty("BASE_URL", "BASE_URL")
        buildConfigFieldFromGradleProperty("GAMES_API_URL", "GAMES_API_URL")
        buildConfigFieldFromGradleProperty("DISCORD_API_BASE_URL", "DISCORD_API_URL")
        buildConfigFieldFromGradleProperty("GITHUB_API_BASE_URL", "GITHUB_API_URL")
        buildConfigField("String", "IMGUR_API_BASE_URL", "\"https://api.imgur.com/3\"")
    }

    buildFeatures {
        // Required so generated BuildConfig exposes ENABLE_GATEWAY_RPC for flavor-gated
        // transport selection (Play flavor forces local Discord IPC; GitHub allows Gateway).
        buildConfig = true
    }

    buildTypes {
        release {
            matchingFallbacks.clear()
            matchingFallbacks.addAll(listOf("release", "debug"))
        }
        debug {
            matchingFallbacks.clear()
            matchingFallbacks.addAll(listOf("debug", "release"))
        }
    }

    publishing {
        singleVariant("debug") {
            withSourcesJar()
        }
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(projects.domain)
    implementation(projects.common.preference)
    implementation(libs.bundles.network.ktor)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.logging)
    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    implementation(projects.common.resources)
    implementation(projects.gateway)
    implementation(projects.discordIpc)
    // Android AppFunctions for system Gemini / on-device agent tool declarations (KDoc-described)
    implementation(libs.appfunctions)

    // ML Kit GenAI (Gemini Nano via AICore + agentic AppFunctions orchestration)
    implementation(libs.mlkit.genai.prompt)
    implementation(libs.mlkit.genai.agent)
    implementation(libs.mlkit.genai.decision)
    testImplementation(libs.junit)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)

    // Hilt annotation processor
    ksp(libs.hilt.compiler)
    testImplementation(kotlin("test"))
}

fun LibraryDefaultConfig.buildConfigFieldFromGradleProperty(
    fieldName: String,
    gradlePropertyName: String
) {
    val propertyValue = project.findProperty(gradlePropertyName) as? String
    if (propertyValue != null) {
        buildConfigField("String", fieldName, propertyValue)
    }
}