@file:Suppress("UnstableApiUsage")

plugins {
    id("kizzy.android.application")
    id("kizzy.android.application.compose")
    id("kizzy.android.hilt")
    alias(libs.plugins.kotlinx.serialization)
    alias(libs.plugins.baselineprofile)
}

// Resolve VersionCatalog and Gradle properties safely using configuration-cache-friendly providers.
val libsCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val enableAbiSplits = providers.gradleProperty("enableAbiSplits")
    .map { it.toBoolean() }
    .orElse(true)

val gamesApiUrl = providers.gradleProperty("GAMES_API_URL")
    .orElse("https://raw.githubusercontent.com/himyjan/Kizzy-Enhanced/refs/heads/master/games.json")

android {
    namespace = "com.himyjan.kizzy"

    defaultConfig {
        applicationId = "com.himyjan.kizzy"
        versionCode = libsCatalog.findVersion("version-code")
            .orElse(null)?.requiredVersion?.toInt() ?: 1
        versionName = libsCatalog.findVersion("version-name")
            .orElse(null)?.requiredVersion ?: "1.0.0"

        // Normalize surrounding quotes/whitespace so BuildConfig always receives a clean URL literal.
        val normalizedGamesApiUrl = gamesApiUrl.get().trim().removeSurrounding("\"")
        buildConfigField("String", "GAMES_API_URL", "\"$normalizedGamesApiUrl\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            // Keep all target ABIs declared; confirm convention plugins do not override abiFilters.
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        }

        missingDimensionStrategy("distribution", "play")
    }

    splits {
        abi {
            // Disabled by default: AAB handles multiple architectures natively.
            // Enable only via -PenableAbiSplits=true for GitHub split-APK distribution.
            isEnable = enableAbiSplits.get()
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
            isUniversalApk = true
        }
    }

    flavorDimensions += "distribution"

    productFlavors {
        create("play") {
            dimension = "distribution"
            // Play Store Variant: strip copyrighted icons/assets, disable Gateway User-Token RPC,
            // disable platform spoofing, disable Usage Access (PACKAGE_USAGE_STATS not declared),
            // and gate code/manifest entries cleanly for compliance.
            // Do NOT request one-click battery optimization exemption — Android power management
            // is respected; users are guided to standard App Info / Battery settings manually.
            // targetSdk = 37 (finalized API level for Google Play compliance; compileSdk stays 38)
            targetSdk = 37
            buildConfigField("boolean", "ENABLE_DIRECT_APK_INSTALL", "false")
            buildConfigField("boolean", "ENABLE_GATEWAY_RPC", "false")
            buildConfigField("boolean", "ENABLE_PLATFORM_SPOOFING", "false")
            buildConfigField("boolean", "ENABLE_USAGE_ACCESS", "false")
            buildConfigField("boolean", "ALLOW_ONE_CLICK_BATTERY_EXEMPTION", "false")
            matchingFallbacks.add("play")
            applicationIdSuffix = ".play"
        }
        create("github") {
            dimension = "distribution"
            // GitHub Release Variant: retains full feature set including proxy icons,
            // Gateway User-Token RPC, and IDENTIFY platform spoofing.
            // targetSdk = 38 (Android 18) for GitHub-only distribution.
            targetSdk = 38
            buildConfigField("boolean", "ENABLE_DIRECT_APK_INSTALL", "true")
            buildConfigField("boolean", "ENABLE_GATEWAY_RPC", "true")
            buildConfigField("boolean", "ENABLE_PLATFORM_SPOOFING", "true")
            buildConfigField("boolean", "ENABLE_USAGE_ACCESS", "true")
            buildConfigField("boolean", "ALLOW_ONE_CLICK_BATTERY_EXEMPTION", "true")
            matchingFallbacks.add("github")
            applicationIdSuffix = ".github"
        }
    }

    signingConfigs {
        create("release") {
            // Populate from environment variables when provided, and validate strictly when
            // a release task is selected in the task graph so debug/non-release tasks never fail.
            System.getenv("KEYSTORE_FILE")?.let { storeFile = file(it) }
            System.getenv("KEYSTORE_PASSWORD")?.let { storePassword = it }
            System.getenv("KEY_ALIAS")?.let { keyAlias = it }
            System.getenv("KEY_PASSWORD")?.let { keyPassword = it }
        }
    }

    // GitHub flavor requires QUERY_ALL_PACKAGES for RPC scanning and APK installation;
    // Play flavor strips it via app/src/play/AndroidManifest.xml using tools:node="remove".
    lint {
        disable += "QueryAllPackagesPermission"
    }

    buildTypes {
        release {
            isShrinkResources = true
            isMinifyEnabled = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                file("proguard-rules.pro")
            )
            optimization {
                enable = true
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks.add("release")
            // Benchmark builds use debug signing and remain non-debuggable with profileable enabled.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = true
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
    }
    packaging.resources.excludes.add("/META-INF/gradle/incremental.annotation.processors")

    dependenciesInfo {
        // Keep dependency metadata out of standalone GitHub APKs; retain for Play App Bundles.
        includeInApk = false
        includeInBundle = true
    }

    baselineProfile {
        saveInSrc = true
        automaticGenerationDuringBuild = false
    }
}

// Fail fast if a Release task is about to execute without all required signing secrets.
gradle.taskGraph.whenReady {
    val hasReleaseTask = allTasks.any { it.name.contains("Release") }
    if (hasReleaseTask) {
        val missing = listOf("KEYSTORE_FILE", "KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
            .filter { System.getenv(it).isNullOrBlank() }
        if (missing.isNotEmpty()) {
            error(
                "Missing required release signing environment variables: ${missing.joinToString(", ")}. " +
                        "Never fall back to the debug keystore for release builds."
            )
        }
    }
}

dependencies {
    // Jetpack DataStore for catalog/preferences and Tink AEAD-encrypted secrets.
    implementation(libs.datastore.preferences)
    implementation(libs.datastore.tink)
    implementation(projects.domain)
    implementation(projects.data)
    implementation(projects.theme)
    implementation(projects.featureStartup)
    implementation(projects.featureCrashHandler)
    implementation(projects.featureProfile)
    implementation(projects.featureAbout)
    implementation(projects.featureSettings)
    implementation(projects.featureLogs)
    implementation(projects.featureRpcBase)
    implementation(projects.featureAppsRpc)
    implementation(projects.featureMediaRpc)
    implementation(projects.featureConsoleRpc)
    implementation(projects.featureCustomRpc)
    implementation(projects.featureManualRpc)
    implementation(projects.featureHome)
    implementation(projects.common.preference)
    implementation(projects.common.navigation)
    implementation(projects.common.components)
    implementation(projects.common.resources)
    implementation(libs.compose.foundation.layout)

    // AndroidX & Kotlin serialization / DI
    implementation(libs.androidx.browser)
    implementation(libs.app.compat)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.activity.compose)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.hilt.lifecycle.viewmodel.compose)

    // Material 3
    implementation(libs.material3.core)
    implementation(libs.material)
    implementation(libs.material3.wsc)

    // WorkManager + Hilt Work
    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    debugImplementation(libs.work.analytics)

    // Hilt KSP processor
    ksp(libs.hilt.compiler)
    ksp(libs.hilt.androidx.compiler)

    // Android AppFunctions KSP compiler (generates AppFunctionService from @AppFunctionServiceEntryPoint)
    ksp(libs.appfunctions.compiler)

    // Baseline Profiles & Macrobenchmark
    implementation(libs.profileinstaller)
    androidTestImplementation(libs.androidx.macrobenchmark.junit4)

    // Compose Runtime Tracing (use implementation across variants or move to debugImplementation if debug-only)
    implementation(libs.compose.runtime.tracing)

    // LeakCanary (debug only)
    debugImplementation(libs.leakcanary.android)
    debugImplementation(libs.leakcanary.android.instrumentation)

    // Coil image loading (Ktor 3 network fetcher)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    // Jetpack Glance - home screen widget (Android 14–18 best practice)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    // Jetpack WindowManager - foldable posture detection
    implementation(libs.window)

    // LiteRT-LM (Gemma 4 E2B on-device model + ToolSet voice commands)
    implementation(libs.litertlm.android)

    // ML Kit GenAI (Gemini Nano prompt & agentic AppFunctions orchestration)
    implementation(libs.mlkit.genai.agent)
    implementation(libs.mlkit.genai.prompt)

    // Android AppFunctions (needed by KizzyRpcController which references @AppFunctionSerializable)
    implementation(libs.appfunctions)

    // ML Kit GenAI (Gemini Nano via AICore + agentic AppFunctions orchestration)
    implementation(libs.mlkit.genai.prompt)
    implementation(libs.mlkit.genai.agent)
    implementation(libs.mlkit.genai.decision)

    // OkHttp client (used directly by OkHttpResumableDownloader for byte-range resumes)
    implementation(libs.ktor.client.okhttp.android)

    // Test dependencies for assistant download + voice pipeline
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    // Force no-op SLF4J binding on JVM tests (slf4j-android cannot initialize off-device).
    testImplementation(libs.slf4j.nop)
}

configurations {
    // Prevent compile-time code generators from leaking into runtime APKs/AABs.
    implementation {
        exclude(group = "com.google.dagger", module = "dagger-compiler")
        exclude(group = "com.squareup", module = "javapoet")
        exclude(group = "com.squareup", module = "kotlinpoet")
        exclude(group = "androidx.room", module = "room-compiler")
    }
}