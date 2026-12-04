plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_console_rpc"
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
    
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    implementation(libs.activity.compose)
    implementation(libs.kotlinx.serialization.json)

    // Hilt annotation processor required for @HiltViewModel
    ksp(libs.hilt.compiler)
}