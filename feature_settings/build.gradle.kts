plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_settings"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
        create("github") {
            dimension = "distribution"
        }
    }
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
}

dependencies {
    implementation(libs.foundation)
    implementation(libs.compose.foundation.layout)
    implementation(libs.material)
    
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.okhttp.android)
    implementation(libs.androidx.browser)
    implementation(libs.activity.compose)
    // PickVisualMedia contract used by the Profile Widget Board artwork picker.
    implementation("androidx.activity:activity-ktx:1.14.0-alpha03")

    implementation(projects.color)
    implementation(projects.theme)
    implementation(projects.featureRpcBase)
    implementation(projects.common.components)

    implementation(libs.hilt.lifecycle.viewmodel.compose)

    // Offline unit tests for PKCE/state/callback/redirect validation.
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
}