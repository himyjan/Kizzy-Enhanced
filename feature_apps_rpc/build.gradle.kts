plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_apps_rpc"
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
    implementation(projects.domain)
    implementation(projects.common.preference)
    implementation(projects.common.components)
    implementation(projects.theme)
    
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
    implementation(libs.window)
    implementation(libs.material3.adaptive)
    implementation(libs.material3.wsc)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}