plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_custom_rpc"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            matchingFallbacks.add("play")
        }
        create("github") {
            dimension = "distribution"
            matchingFallbacks.add("github")
        }
    }
}

dependencies {
    implementation(libs.material3.core)
    
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.window)
    implementation(libs.material3.adaptive)
    implementation(libs.material3.wsc)
    implementation(projects.featureRpcBase)
    implementation(projects.featureProfile)
    implementation(projects.common.resources)
    implementation(projects.theme)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}