package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Copies the installed SDK's inputs for tests of unrelated SDK operations. */
class InstalledSdkInputs(
    launcher: String,
) {
    private val support =
        Path
            .of(launcher)
            .toRealPath()
            .parent.parent
            .resolve("build-support")

    private val json = ObjectMapper()
    private val toolchainBytes by lazy { Files.readAllBytes(support.resolve("toolchain.json")) }
    private val toolchain by lazy { json.readTree(toolchainBytes) }

    /** Pins a test project to the installed compiler without running project creation. */
    fun writeIdentity(root: Path) {
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(toolchainBytes))
        json.writeValue(
            root.resolve("sarga.build.json").toFile(),
            linkedMapOf(
                "schemaVersion" to 1,
                "templateVersion" to 1,
                "sargaVersion" to toolchain.path("sargaVersion").asText(),
                "compilerVersion" to toolchain.path("compilerVersion").asText(),
                "gradleVersion" to toolchain.path("gradleVersion").asText(),
                "jvmTarget" to toolchain.path("jvmTarget").intValue(),
                "releaseToolchainDigest" to digest,
            ),
        )
    }

    /** Provides the real Gradle target definitions used by project model tests. */
    fun copyModelProject(
        root: Path,
        wrapperProperties: Path,
    ) {
        writeIdentity(root)
        for (path in listOf(
            "settings.gradle.kts",
            "build.gradle.kts",
            "gradle.properties",
            "src/main/sarga/example/Main.sarga",
        )) {
            copySample(root, path)
        }
        val versions = copySample(root, "gradle/libs.versions.toml")
        Files.writeString(
            versions,
            Files.readString(versions).replace("@SARGA_VERSION@", toolchain.path("sargaVersion").asText()),
        )
        val wrapper = Files.createDirectories(root.resolve("gradle/wrapper"))
        Files.copy(wrapperProperties, wrapper.resolve("gradle-wrapper.properties"))
    }

    /** Copies an SDK sample input needed by a behavioral test of editor analysis or compilation. */
    fun copySample(
        root: Path,
        relative: String,
    ): Path {
        val templates = support.resolve("templates")
        val source = templates.resolve(relative).normalize()
        val target = root.resolve(relative).normalize()
        require(source.startsWith(templates) && target.startsWith(root))
        Files.createDirectories(target.parent)
        return Files.copy(source, target)
    }
}
