plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.hilt")
    id ("kizzy.android.feature")
}

android {
    namespace = "com.himyjan.kizzy.feature_manual_rpc"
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
    
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)

    implementation(projects.featureRpcBase)
    implementation(projects.featureProfile)
    implementation(projects.featureCustomRpc)
    implementation(projects.theme)
    implementation(projects.common.resources)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}
