plugins {
    id("kizzy.android.library")
    alias(libs.plugins.kotlinx.serialization)
}

android {
    namespace = "com.himyjan.kizzy.discord_ipc"

    buildFeatures {
        // The Discord Android app exposes a local Social SDK RPC service through
        // AIDL. These three interfaces are the reverse-engineered binder contract.
        aidl = true
    }

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(projects.gateway)

    // JVM tests for the pure acknowledgement/nonce registry (no Android Binder needed).
    testImplementation(libs.junit)
}
