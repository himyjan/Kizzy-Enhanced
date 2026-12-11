plugins {
    id("kizzy.android.library")
    id("kizzy.android.library.compose")
    id("kizzy.android.feature")
    id("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_about"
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
    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "VERSION_NAME", "\"${project.version}\"")
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(projects.theme)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.ktor3)

    
    implementation(libs.activity.compose)
}