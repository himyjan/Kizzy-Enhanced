plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
    id ("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_logs"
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
    implementation(projects.theme)
    implementation(projects.featureRpcBase)
    implementation(projects.domain)
    implementation(libs.activity.compose)
    

    // Hilt annotation processor
    ksp(libs.hilt.compiler)
}