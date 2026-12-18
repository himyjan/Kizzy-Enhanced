plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_profile"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
        }
        create("github") {
            dimension = "distribution"
        }
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.foundation)
    implementation(libs.compose.foundation.layout)
    implementation(projects.theme)
    implementation(projects.gateway)
    implementation(projects.common.navigation)
    implementation(projects.featureRpcBase)
    implementation(projects.featureLogs)
    implementation(projects.featureSettings)
    implementation(projects.data)
    implementation(projects.discordIpc)

    implementation(libs.activity.compose)
    implementation(libs.bundles.network.ktor)
    implementation(libs.ktor.client.okhttp.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
    implementation(libs.compose.material.icons.core)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}