import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.serialization)
    `java-library`
}

kotlin {
    jvmToolchain(28)
}

dependencies {
    implementation(projects.domain)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.bundles.network.ktor)
    testImplementation(libs.junit)
}

// ============================================================================
// Manual bytecode patching: Patch major version 72 (JDK 28) class files down
// to major version 65 (Java 21) in compiled classes and packaged JARs.
// ============================================================================

private fun patchClassBytesMajorVersion(data: ByteArray, newMajor: Int): ByteArray {
    if (data.size < 8) return data
    // Verify JVM class file magic number: 0xCAFEBABE (bytes 0..3)
    if (
        data[0] != 0xCA.toByte() ||
        data[1] != 0xFE.toByte() ||
        data[2] != 0xBA.toByte() ||
        data[3] != 0xBE.toByte()
    ) return data
    val major = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
    if (major != 72) return data
    val out = data.copyOf(data.size)
    out[6] = ((newMajor shr 8) and 0xFF).toByte()
    out[7] = (newMajor and 0xFF).toByte()
    return out
}

private fun patchClassFileMajorVersion(file: File, newMajor: Int) {
    // Remove corrupt 0-byte class files so they cannot enter dexing/packaging
    if (!file.exists() || file.length() == 0L) {
        file.delete()
        return
    }
    file.writeBytes(patchClassBytesMajorVersion(file.readBytes(), newMajor))
}

private fun patchJarMajorVersion(jarFile: File, newMajor: Int) {
    if (!jarFile.exists() || jarFile.length() == 0L) return
    val tmpFile = File(jarFile.parentFile, "${jarFile.name}.patched")
    JarFile(jarFile).use { src ->
        JarOutputStream(tmpFile.outputStream().buffered()).use { dst ->
            val entries = src.entries()
            while (entries.hasMoreElements()) {
                val entry: JarEntry = entries.nextElement()
                val bytes = src.getInputStream(entry).readBytes()
                if (entry.name.endsWith(".class")) {
                    // Drop empty class entries rather than writing an invalid classfile
                    if (bytes.isEmpty()) continue
                    val outBytes = patchClassBytesMajorVersion(bytes, newMajor)
                    dst.putNextEntry(JarEntry(entry.name).apply { time = entry.time })
                    dst.write(outBytes)
                    dst.closeEntry()
                } else {
                    dst.putNextEntry(JarEntry(entry.name).apply { time = entry.time })
                    dst.write(bytes)
                    dst.closeEntry()
                }
            }
        }
    }
    tmpFile.copyTo(jarFile, overwrite = true)
    tmpFile.delete()
}

val classesDirProvider = layout.buildDirectory.dir("classes/kotlin/main")
val libsDirProvider = layout.buildDirectory.dir("libs")
val patchedMarkerDir = layout.buildDirectory.dir("patchedJvm28To21")

val patchJvm28To21 = tasks.register("patchJvm28To21") {
    group = "build"
    description = "Patch JVM 28 class files (major 72) down to JVM 21 (major 65)"
    inputs.dir(classesDirProvider).optional()
    outputs.dir(patchedMarkerDir)
    doLast {
        // Patch standalone compiled class files
        classesDirProvider.get().asFile.takeIf { it.exists() }?.let { dir ->
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .forEach { file -> patchClassFileMajorVersion(file, 65) }
        }
        // Patch any existing JARs under build/libs
        libsDirProvider.get().asFile.takeIf { it.exists() }?.let { dir ->
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "jar" }
                .forEach { jar -> patchJarMajorVersion(jar, 65) }
        }
    }
}

tasks.named("compileKotlin") {
    finalizedBy(patchJvm28To21)
}

tasks.named("jar") {
    dependsOn(patchJvm28To21)
    doLast {
        // Re-verify JAR artifacts right after jar task produces/updates them
        libsDirProvider.get().asFile.takeIf { it.exists() }?.let { dir ->
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "jar" }
                .forEach { jar -> patchJarMajorVersion(jar, 65) }
        }
    }
}