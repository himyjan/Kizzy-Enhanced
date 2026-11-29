import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Add or merge into data/build.gradle.kts:
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(28))
    }
}

android {
    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(28)
        targetCompatibility = JavaVersion.toVersion(28)
    }
}

kotlin {
    jvmToolchain(28)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_28)
    }
}