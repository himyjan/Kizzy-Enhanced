plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
}

android {
    namespace = "com.himyjan.kizzy.feature_startup"
    flavorDimensions += "distribution"
    productFlavors {
        create("play") {
            dimension = "distribution"
            matchingFallbacks.add("play")
            buildConfigField("boolean", "ALLOW_ONE_CLICK_BATTERY_EXEMPTION", "false")
        }
        create("github") {
            dimension = "distribution"
            matchingFallbacks.add("github")
            buildConfigField("boolean", "ALLOW_ONE_CLICK_BATTERY_EXEMPTION", "true")
        }
    }
}

dependencies {
    implementation(projects.theme)
    implementation(projects.common.preference)
    implementation(libs.activity.compose)
    
    implementation(libs.kotlinx.serialization.json)
}