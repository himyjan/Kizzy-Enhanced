plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
}

android {
    namespace = "com.himyjan.kizzy.ui.theme"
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
    implementation(libs.material3.wsc)
    implementation(projects.domain)
    implementation(projects.common.preference)
    implementation(projects.common.resources)
    implementation(projects.color)
    implementation(libs.material)
    // Transparent custom background image rendered behind MaterialTheme content.
    implementation(libs.coil.compose)
}