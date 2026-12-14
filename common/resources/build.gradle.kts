import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("kizzy.android.library")
}

android {
    namespace = "com.himyjan.kizzy.resources"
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
    lint {
        disable += setOf("MissingTranslation", "ExtraTranslation") // Prevent stale locale string keys from failing lint
    }
}

/**
 * Generates AAPT2-safe copies of `strings.xml` files under `build/generated/res/normalized`
 * without mutating `src/main/res`.
 *
 * Targets `<string ...>...</string>` and `<item ...>...</item>` leaf text nodes so container tags
 * like `<resources>`, `<string-array>`, and `<plurals>` are never wrapped in CDATA.
 */
abstract class NormalizeStringsTask @Inject constructor(
    private val fs: FileSystemOperations,
) : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val inputFiles: ConfigurableFileCollection

    @get:Input
    abstract val resRootDir: Property<File>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    // Matches leaf `<string ...>...</string>` or `<item ...>...</item>` elements with non-empty content.
    private val leafStringTagRegex = Regex(
        """(<(?:string|item)\b[^>]*>)([\s\S]*?)(</(?:string|item)>)""",
    )

    // Matches direct text outside nested XML/CDATA tags inside a leaf element.
    private val directTextRegex = Regex("""(?<!\?)>([^<>]*\S[^<>]*)<""")

    private val whitespaceCollapseRegex = Regex("""\s+""")

    @TaskAction
    fun normalize() {
        val targetRoot = outputDir.get().asFile
        val sourceRoot = resRootDir.get()

        // Clean stale generated outputs before writing fresh normalized resources.
        fs.delete {
            delete(targetRoot)
        }
        targetRoot.mkdirs()

        val sortedFiles = inputFiles.files
            .filter { it.exists() && it.isFile }
            .sortedBy { it.invariantSeparatorsPath }

        for (sourceFile in sortedFiles) {
            val relativePath = sourceFile.toRelativeString(sourceRoot)
            val destinationFile = File(targetRoot, relativePath)
            destinationFile.parentFile?.mkdirs()

            val rawXml = sourceFile.readText(Charsets.UTF_8)
            val normalizedXml = normalizeStringsXml(rawXml)
            destinationFile.writeText(normalizedXml, Charsets.UTF_8)
        }
    }

    internal fun normalizeStringsXml(xml: String): String =
        leafStringTagRegex.replace(xml) { tagMatch ->
            val openTag = tagMatch.groupValues[1]
            val innerContent = tagMatch.groupValues[2]
            val closeTag = tagMatch.groupValues[3]

            // Preserve translatable="false" or raw/formatted markup if it already contains CDATA or tags.
            if (innerContent.isBlank()) {
                return@replace tagMatch.value
            }

            val updatedInner = if (innerContent.contains("<![CDATA[") || innerContent.contains('<')) {
                // Only clean stray translation escape artifacts outside CDATA/tags without breaking markup.
                cleanTranslationArtifacts(innerContent)
            } else {
                val cleaned = cleanTranslationArtifacts(innerContent)
                // Collapse accidental multi-line indentation artifacts while preserving intentional text.
                val singleLineOrClean = cleaned.replace(whitespaceCollapseRegex, " ").trim()
                if (singleLineOrClean.isEmpty()) {
                    cleaned
                } else {
                    val safeCdata = singleLineOrClean.replace("]]>", "]]]]><![CDATA[>")
                    "<![CDATA[$safeCdata]]>"
                }
            }

            openTag + updatedInner + closeTag
        }

    private fun cleanTranslationArtifacts(input: String): String =
        input
            // Fix malformed escaped entities & broken brace placeholders from translators/tools
            .replace("\\&quot;", "&quot;")
            .replace("\\&apos;", "&apos;")
            .replace("\\{", "{")
            .replace("\\}", "}")
            .replace("&apos;{{&apos;;", "{{")
            .replace("&apos;{{&apos;", "{{")
            .replace("&apos;}}&apos;;", "}}")
            .replace("&apos;}}&apos;", "}}")
            .replace("&apos;&apos;", "")
            // Decode standard XML entities into literal characters
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            // Guard against stray unescaped backslashes before AAPT2 string compilation
            .replace(directTextRegex) { textMatch ->
                val text = textMatch.groupValues[1]
                ">" + text + "<"
            }
}

val normalizeStrings = tasks.register<NormalizeStringsTask>("normalizeStringResources") {
    group = "verification"
    description = "Normalizes string resource XML content into AAPT2-safe generated resources."

    val mainResDir = layout.projectDirectory.dir("src/main/res")
    resRootDir.set(mainResDir.asFile)
    inputFiles.from(
        mainResDir.asFileTree.matching {
            include("**/strings.xml")
        },
    )
    outputDir.set(layout.buildDirectory.dir("generated/res/normalized"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            taskProvider = normalizeStrings,
            wiredWith = NormalizeStringsTask::outputDir,
        )
    }
}