import java.io.File

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.serialization)
}

kotlin {
    jvmToolchain(28)
}

dependencies {
    // Pure JVM coroutines + serialization + DI annotations
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jakarta.inject)
}

// ============================================================================
// Manual bytecode patching: Kotlin compiles with JDK 28 toolchain (major version
// 72), but downstream tooling expects up to class file major version 65 (Java 21).
// Patch compiled .class files before packaging the JAR.
// ============================================================================

private fun patchClassFileMajorVersion(file: File, newMajor: Int) {
    // Guard against empty or truncated class files so D8/R8 never sees an invalid entry
    if (!file.exists() || file.length() == 0L) {
        file.delete()
        return
    }
    val data = file.readBytes()
    if (data.size < 8) return
    // Verify JVM class file magic number: 0xCAFEBABE (bytes 0..3)
    if (data[0] != 0xCA.toByte() || data[1] != 0xFE.toByte() ||
        data[2] != 0xBA.toByte() || data[3] != 0xBE.toByte()) return
    // Major version occupies bytes 6..7 (unsigned big-endian 16-bit integer)
    val major = (data[6].toInt() and 0xFF) shl 8 or (data[7].toInt() and 0xFF)
    if (major == 72) {
        val patched = data.copyOf(data.size)
        patched[6] = (newMajor shr 8 and 0xFF).toByte()
        patched[7] = (newMajor and 0xFF).toByte()
        file.writeBytes(patched)
    }
}

val classesDirProvider = layout.buildDirectory.dir("classes/kotlin/main")
val patchedMarkerDir = layout.buildDirectory.dir("patchedJvm28To21")

val patchJvm28To21 = tasks.register("patchJvm28To21") {
    group = "build"
    description = "Patch JVM 28 class files (major 72) down to JVM 21 (major 65)"
    dependsOn(tasks.named("compileKotlin"))
    inputs.dir(classesDirProvider).optional()
    outputs.dir(patchedMarkerDir)
    doLast {
        val dir = classesDirProvider.get().asFile
        if (dir.exists()) {
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .forEach { file -> patchClassFileMajorVersion(file, 65) }
        }
    }
}

// Ensure JAR packaging always runs after class file patching completes
tasks.named("jar") {
    dependsOn(patchJvm28To21)
}