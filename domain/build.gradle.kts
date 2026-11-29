import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import org.gradle.api.artifacts.ConfigurablePublishArtifact
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.serialization)
}

// Forced JDK 28 toolchain as requested.
kotlin {
    jvmToolchain(28)
}

dependencies {
    // Pure JVM coroutines + serialization + DI annotations
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jakarta.inject)
}

private object ClassVersionPatcher {
    private const val CLASS_MAGIC_0 = 0xCA.toByte()
    private const val CLASS_MAGIC_1 = 0xFE.toByte()
    private const val CLASS_MAGIC_2 = 0xBA.toByte()
    private const val CLASS_MAGIC_3 = 0xBE.toByte()
    private const val JDK_28_MAJOR = 72
    private const val TARGET_MAJOR_70 = 70

    fun isClassFile(bytes: ByteArray): Boolean =
        bytes.size >= 8 &&
                bytes[0] == CLASS_MAGIC_0 &&
                bytes[1] == CLASS_MAGIC_1 &&
                bytes[2] == CLASS_MAGIC_2 &&
                bytes[3] == CLASS_MAGIC_3

    fun majorVersion(bytes: ByteArray): Int =
        ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)

    fun patchBytesIfNeeded(data: ByteArray, targetMajor: Int = TARGET_MAJOR_70): ByteArray {
        if (!isClassFile(data) || majorVersion(data) != JDK_28_MAJOR) return data
        return data.copyOf(data.size).apply {
            this[6] = ((targetMajor shr 8) and 0xFF).toByte()
            this[7] = (targetMajor and 0xFF).toByte()
        }
    }

    fun patchStandaloneClassFile(file: File, targetMajor: Int = TARGET_MAJOR_70) {
        if (!file.exists()) return
        if (file.length() == 0L) {
            file.delete()
            return
        }
        val original = file.readBytes()
        val patched = patchBytesIfNeeded(original, targetMajor)
        if (!patched.contentEquals(original)) {
            file.writeBytes(patched)
        }
    }

    fun patchJarInPlace(targetJar: File, targetMajor: Int = TARGET_MAJOR_70) {
        if (!targetJar.exists() || targetJar.length() == 0L) return
        targetJar.parentFile.mkdirs()

        val tmpPath = Files.createTempFile(targetJar.parentFile.toPath(), "${targetJar.name}.", ".patched")
        val tmpFile = tmpPath.toFile()
        try {
            JarFile(targetJar).use { src ->
                JarOutputStream(tmpFile.outputStream().buffered()).use { dst ->
                    val entries = src.entries()
                    while (entries.hasMoreElements()) {
                        val entry: JarEntry = entries.nextElement()
                        if (entry.isDirectory) {
                            dst.putNextEntry(JarEntry(entry.name).apply { time = entry.time })
                            dst.closeEntry()
                            continue
                        }
                        val bytes = src.getInputStream(entry).readBytes()
                        if (entry.name.endsWith(".class")) {
                            if (bytes.isEmpty()) continue
                            val outBytes = patchBytesIfNeeded(bytes, targetMajor)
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
            Files.move(tmpPath, targetJar.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(tmpPath)
        }
    }
}

val classesRootProvider = layout.buildDirectory.dir("classes")
val jarTaskProvider = tasks.named<Jar>("jar")
val patchMarkerFile = layout.buildDirectory.file("patchedJvm28To70/patch.stamp")

val patchJvm28To70 = tasks.register("patchJvm28To70") {
    group = "build"
    description = "Patch forced JDK 28 class files (major 72) in classes and output JAR to major 70"
    inputs.dir(classesRootProvider).optional()
    inputs.file(jarTaskProvider.flatMap { it.archiveFile }).optional()
    outputs.file(patchMarkerFile)

    doLast {
        var classCount = 0
        classesRootProvider.get().asFile.takeIf { it.exists() }?.let { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "class" }
                .forEach { file ->
                    ClassVersionPatcher.patchStandaloneClassFile(file)
                    classCount++
                }
        }

        var jarCount = 0
        val outputJar = jarTaskProvider.flatMap { it.archiveFile }.get().asFile
        if (outputJar.exists() && outputJar.length() > 0L) {
            ClassVersionPatcher.patchJarInPlace(outputJar)
            jarCount = 1
        }

        val marker = patchMarkerFile.get().asFile
        marker.parentFile.mkdirs()
        marker.writeText("targetMajor=70;classes=$classCount;jars=$jarCount\n")
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    finalizedBy(patchJvm28To70)
}

tasks.withType<JavaCompile>().configureEach {
    finalizedBy(patchJvm28To70)
}

jarTaskProvider.configure {
    finalizedBy(patchJvm28To70)
}

listOf("apiElements", "runtimeElements").forEach { configName ->
    configurations.findByName(configName)?.let { cfg ->
        cfg.outgoing.artifacts.forEach { publishArtifact ->
            (publishArtifact as? ConfigurablePublishArtifact)?.builtBy(patchJvm28To70)
        }
        cfg.outgoing.variants.forEach { variant ->
            variant.artifacts.forEach { publishArtifact ->
                (publishArtifact as? ConfigurablePublishArtifact)?.builtBy(patchJvm28To70)
            }
        }
    }
}