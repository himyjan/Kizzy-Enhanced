plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_media_rpc"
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
    implementation(projects.featureRpcBase)
    implementation(projects.data)
    implementation(projects.common.preference)
    implementation(projects.theme)
    
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.activity.compose)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}