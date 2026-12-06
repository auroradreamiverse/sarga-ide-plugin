package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class WorkspaceDiscoveryTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun discoversIndependentGroovyAndKotlinProjectsWithoutEvaluatingGradle() {
        val studio = Files.createDirectory(sandbox.resolve("preview-studio"))
        Files.writeString(studio.resolve("build.gradle"), "plugins { id 'aurora.dreamiverse.sarga' }\n")
        val module = Files.createDirectories(studio.resolve("storyboards/shots"))
        Files.writeString(module.resolve("build.gradle.kts"), "plugins { id(\"aurora.dreamiverse.sarga\") }\n")

        val nested = Files.createDirectories(studio.resolve("tools/lighting"))
        Files.writeString(nested.resolve("settings.gradle"), "rootProject.name = 'lighting'\n")
        Files.writeString(nested.resolve("gradle.properties"), "sarga.dialect=java\n")

        val scratch = Files.createDirectory(sandbox.resolve("scratch"))
        Files.writeString(scratch.resolve("build.gradle.kts"), "// id(\"aurora.dreamiverse.sarga\")\n")
        Files.writeString(scratch.resolve("gradle.properties"), "org.gradle.parallel=true\n")

        assertEquals(listOf(studio, nested), WorkspaceDiscovery.projects(sandbox))
        assertTrue(listOf(studio, module, nested, scratch).none { Files.exists(it.resolve(".gradle")) })
    }

    @Test
    fun ignoresGeneratedProjectsAndWatchesOnlyWorkspaceModelInputs() {
        val studio = Files.createDirectory(sandbox.resolve("storyboard-studio"))
        Files.writeString(studio.resolve("sarga.build.json"), "{\"kind\":\"gradle\"}\n")
        val hidden =
            listOf(".gradle", "build", "node_modules").map { directory ->
                val decoy = Files.createDirectories(studio.resolve("$directory/imported"))
                Files.writeString(decoy.resolve("sarga.project.json"), "{\"schemaVersion\":1}\n")
                decoy
            }
        val link = Files.createDirectory(sandbox.resolve("published-link"))
        Files.createSymbolicLink(link.resolve("sarga.build.json"), studio.resolve("sarga.build.json"))

        assertEquals(listOf(studio), WorkspaceDiscovery.projects(sandbox))
        assertTrue(hidden.none { WorkspaceDiscovery.contained(studio, it) })
        assertFalse(WorkspaceDiscovery.contained(studio, link))

        val providerInputs =
            listOf(
                "sarga.run.json",
                "gradle/libs.versions.toml",
                "gradle/dependency-locks/runtimeClasspath.lockfile",
                "gradle/wrapper/gradle-wrapper.properties",
            )
        assertTrue(providerInputs.all { WorkspaceDiscovery.watches(studio.resolve(it)) })
        assertFalse(WorkspaceDiscovery.changesGradle(studio.resolve("sarga.run.json")))
        assertFalse(WorkspaceDiscovery.watches(studio.resolve("gradle/recorded.lockfile")))
        assertFalse(WorkspaceDiscovery.watches(studio.resolve("storyboards/preview.yaml")))
    }
}
