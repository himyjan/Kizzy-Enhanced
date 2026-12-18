plugins {
    id("kizzy.android.library")
    id("kizzy.android.library.compose")
}

android {
    namespace = "com.himyjan.kizzy.ui.components"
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
    implementation(libs.material3.core)
    implementation(libs.material3.wsc)
    implementation(projects.color)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)
    implementation(libs.activity.compose)

    implementation(projects.common.resources)
    implementation(projects.common.preference)
    implementation(libs.compose.foundation.layout)
}
