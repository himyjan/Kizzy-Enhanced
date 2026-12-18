plugins {
    id ("kizzy.android.library")
    id ("kizzy.android.library.compose")
    alias(libs.plugins.kotlinx.serialization)
}

android {
    namespace = "com.himyjan.kizzy.preference"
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
    // :domain is a pure-JVM module (no Android flavors). Tell Gradle to use its
    // single variant when resolving :common:preference's flavored variants.
    defaultConfig {
        missingDimensionStrategy("distribution", "github")
    }
}

dependencies {
    implementation(projects.color)
    implementation(projects.domain)
    implementation(projects.common.resources)
    implementation(libs.material3.core)
    implementation(libs.datastore.preferences)
    implementation(libs.datastore.tink)
    implementation(libs.tink.android)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.compose.ui)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(kotlin("test"))
}