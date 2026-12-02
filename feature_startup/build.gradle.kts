plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    id ("kizzy.android.feature")
}

android {
    namespace = "com.himyjan.kizzy.feature_startup"
}

dependencies {
    implementation(libs.activity.compose)
    
    implementation(libs.kotlinx.serialization.json)
}