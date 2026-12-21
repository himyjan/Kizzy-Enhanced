plugins {
    id("kizzy.android.library")
    id("kizzy.android.library.compose")
    id("kizzy.android.feature")
    id("kizzy.android.hilt")
}

android {
    namespace = "com.himyjan.kizzy.feature_home"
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
    implementation(projects.data)
    implementation(projects.featureRpcBase)
    implementation(projects.featureSettings)
    implementation(projects.common.navigation)
    implementation(projects.theme)
    implementation(projects.domain)

    implementation(libs.coil.compose)
    implementation(libs.compose.bom)
    implementation(libs.compose.material.icons.core)
    implementation(libs.material)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.hilt.lifecycle.viewmodel.compose)
    implementation(libs.work.runtime.ktx)
    implementation(libs.datastore.preferences)

    testImplementation(libs.junit)
}