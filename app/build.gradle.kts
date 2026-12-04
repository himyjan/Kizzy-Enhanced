@file:Suppress("UnstableApiUsage")

plugins {
    id("kizzy.android.application")
    id("kizzy.android.application.compose")
    id("kizzy.android.hilt")
    alias(libs.plugins.baselineprofile)
}

// Fetch the libs version catalog instance safely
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
        val normalizedGamesApiUrl = gamesApiUrl.get().trim().removeSurrounding("\"")
        buildConfigField("String", "GAMES_API_URL", "\"$normalizedGamesApiUrl\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            // Ship all major ABIs so bundletool generates per-architecture split APKs
            // (arm64-v8a, x86_64, armeabi-v7a, x86) instead of a single universal APK.
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        }
        splits {
            abi {
                isEnable = enableAbiSplits.get()
                reset()
                include("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
                isUniversalApk = true
            }
        }
    }

    flavorDimensions += "distribution"

    productFlavors {
        create("play") {
            dimension = "distribution"
            // Play Store Variant:
            // Package Name: com.himyjan.kizzy.play
            // ADB Launch: adb shell am start -n com.himyjan.kizzy.play/com.himyjan.kizzy.MainActivity
            buildConfigField("boolean", "ENABLE_DIRECT_APK_INSTALL", "false")
            applicationIdSuffix = ".play"
        }
        create("github") {
            dimension = "distribution"
            // GitHub Release Variant:
            // Package Name: com.himyjan.kizzy.github
            // ADB Launch: adb shell am start -n com.himyjan.kizzy.github/com.himyjan.kizzy.MainActivity
            buildConfigField("boolean", "ENABLE_DIRECT_APK_INSTALL", "true")
            applicationIdSuffix = ".github"
        }
    }

    signingConfigs {
        create("release") {
            // Populated from environment variables in CI (see .github/workflows/release.yml).
            // Strict mode: all four env vars are REQUIRED for release builds.
            // No debug keystore fallback — accidentally signing release with debug key
            // would cause INSTALL_FAILED_UPDATE_INCOMPATIBLE for existing users.
            // Only validate env vars when a release task is actually being executed,
            // so debug builds can configure without them.
            val releaseTasks = gradle.startParameter.taskNames.any { it.contains("Release") }
            if (releaseTasks) {
                val ksFile = System.getenv("KEYSTORE_FILE")
                    ?: error("KEYSTORE_FILE environment variable is required for release builds")
                val ksPassword = System.getenv("KEYSTORE_PASSWORD")
                    ?: error("KEYSTORE_PASSWORD environment variable is required for release builds")
                val ksAlias = System.getenv("KEY_ALIAS")
                    ?: error("KEY_ALIAS environment variable is required for release builds")
                val ksKeyPassword = System.getenv("KEY_PASSWORD")
                    ?: error("KEY_PASSWORD environment variable is required for release builds")

                storeFile = file(ksFile)
                storePassword = ksPassword
                keyAlias = ksAlias
                keyPassword = ksKeyPassword
            }
        }
    }

    // ┌──────────────────────────────────────────────────────────────┐
    // │ Lint 配置                                                      │
    // └──────────────────────────────────────────────────────────────┘
    // GitHub 變體確實需要 QUERY_ALL_PACKAGES（用於 Discord RPC 資產掃描與
    // APK 安裝），因此將 QueryAllPackagesPermission 設為忽略，避免
    // :app:lintGithubDebug / lintGithubRelease 中斷建置。
    //
    // 確認事項：play 變體的合併 Manifest 已透過 app/src/play/
    // AndroidManifest.xml 的 tools:node="remove" 移除本權限，故不會
    // 因關閉此 Lint 檢查而漏掉 Play 商店禁用的權限。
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
                enable = true // Enables code and resource optimizations.
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks.add("release")
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = true
        }
    }

    packaging.resources.excludes.add("/META-INF/{AL2.0,LGPL2.1}")
    packaging.resources.excludes.add("/META-INF/gradle/incremental.annotation.processors")

    // Disables dependency metadata when building APKs.
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        // This is for the signed .apk that we post to GitHub releases
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        // This is for the Google Play Store if we ever decide to publish there
        includeInBundle = true
    }

    // Baseline profile generation.
    // saveInSrc keeps the generated profile in source control so every release ships
    // it (profileinstaller applies it at install time). It is generated on demand by
    // `./gradlew :app:generateReleaseBaselineProfile` from the :macrobenchmark module,
    // not on every build, so a normal build never depends on a connected device.
    baselineProfile {
        saveInSrc = true
        automaticGenerationDuringBuild = false
    }
}

dependencies {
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

    // Extras
    implementation(libs.androidx.browser)
    implementation(libs.app.compat)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.hilt.lifecycle.viewmodel.compose)

    // Material
    implementation(libs.material3.core)
    implementation(libs.material)
    implementation(libs.material3.wsc)

    // WorkManager + Hilt Work
    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    // WorkManager execution/scheduling telemetry (debug only) to diagnose OS kills,
    // network-constraint stops, and timeouts without shipping it in release.
    debugImplementation(libs.work.analytics)

    // Hilt annotation processor
    ksp(libs.hilt.compiler)

    // Baseline Profiles for faster startup
    implementation(libs.profileinstaller)
    androidTestImplementation(libs.androidx.macrobenchmark.junit4)

    // Compose Runtime Tracing for Perfetto performance tracing
    debugImplementation(libs.compose.runtime.tracing)
    implementation(libs.compose.runtime.tracing)

    // LeakCanary - memory leak detection (debug builds only)
    debugImplementation(libs.leakcanary.android)
    debugImplementation(libs.leakcanary.android.instrumentation)

    // Coil image loading - configured in App.onCreate()
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
}

configurations {
    // Code generation libraries should not be in the runtime APK
    implementation {
        exclude(group = "com.google.dagger", module = "dagger-compiler")
        exclude(group = "com.squareup", module = "javapoet")
        exclude(group = "com.squareup", module = "kotlinpoet")
        exclude(group = "androidx.room", module = "room-compiler")
    }
}
