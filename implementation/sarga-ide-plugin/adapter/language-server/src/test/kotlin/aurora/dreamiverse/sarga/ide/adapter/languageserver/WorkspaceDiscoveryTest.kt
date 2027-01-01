package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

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
    fun keepsModuleStoryboardsWithTheirDeclaredProjectAndDiscoversIndependentRoots() {
        val project = Files.createDirectory(sandbox.resolve("film"))
        val module = Files.createDirectories(project.resolve("characters/lead"))
        val game = Files.createDirectories(project.resolve("fixtures/beacon"))
        val presentation = Files.createDirectories(project.resolve("tools/gallery"))
        for (root in listOf(project, game)) {
            Files.writeString(root.resolve("sarga.project.json"), """{"schemaVersion":1,"projects":[],"targets":[]}""")
        }
        for (root in listOf(project, module, presentation)) {
            val library = Files.createDirectories(root.resolve("src/main/storyboards")).resolve("library.yaml")
            Files.writeString(library, "schemaVersion: 2\n")
        }
        val lock = Files.createDirectories(presentation.resolve("gradle")).resolve("presentation.lock.json")
        Files.writeString(lock, """{"schemaVersion":1}""")

        assertEquals(listOf(project, game, presentation), WorkspaceDiscovery.projects(sandbox))
        assertEquals(listOf(module), WorkspaceDiscovery.projects(module))
    }

    @Test
    fun stopsScanningNestedProjectsWhenTheDiscoveryThreadIsInterrupted() {
        val root = sandbox.toRealPath()
        Files.writeString(root.resolve("sarga.project.json"), "{\"schemaVersion\":1,\"projects\":[],\"targets\":[]}")
        val child = Files.createDirectory(root.resolve("lighting"))
        Files.writeString(child.resolve("sarga.project.json"), "{\"schemaVersion\":1,\"projects\":[],\"targets\":[]}")
        val result = CompletableFuture<List<Path>>()
        Thread.startVirtualThread {
            Thread.currentThread().interrupt()
            try {
                result.complete(WorkspaceDiscovery.projects(root))
            } catch (failure: Exception) {
                result.completeExceptionally(failure)
            }
        }
        assertEquals(listOf(root), result.get(5, TimeUnit.SECONDS))
        assertEquals(listOf(root, child), WorkspaceDiscovery.projects(root))
    }

    @Test
    fun ignoresInvalidGradleTextAndUnrelatedFilesInTheLockDirectory() {
        val broken = Files.createDirectory(sandbox.resolve("damaged-studio"))
        Files.write(broken.resolve("build.gradle.kts"), byteArrayOf(0xc3.toByte(), 0x28))
        val studio = Files.createDirectory(sandbox.resolve("preview-studio"))
        Files.writeString(studio.resolve("build.gradle.kts"), "plugins { id(\"aurora.dreamiverse.sarga\") }\n")
        val locks = Files.createDirectories(studio.resolve("gradle/dependency-locks"))
        val valid = Files.writeString(locks.resolve("editorRuntime.lockfile"), "empty=\n")
        val unrelated = Files.writeString(locks.resolve("work-notes.txt"), "Review the editor runtime plan\n")
        assertEquals(listOf(studio), WorkspaceDiscovery.projects(sandbox))
        assertTrue(WorkspaceDiscovery.watches(valid))
        assertFalse(WorkspaceDiscovery.watches(unrelated))
        assertFalse(Files.exists(studio.resolve(".gradle")))
    }

    @Test
    fun ignoresGeneratedProjectsAndWatchesOnlyWorkspaceModelInputs() {
        val studio = Files.createDirectory(sandbox.resolve("storyboard-studio"))
        Files.writeString(studio.resolve("sarga.build.json"), "{\"kind\":\"gradle\"}\n")
        val fixtureLocations = listOf("src/integrationTest/resources", "tests/ide-fixtures")
        val generatedLocations = listOf(".gradle", "build", "node_modules")
        val hidden =
            (generatedLocations + fixtureLocations).map { directory ->
                val decoy = Files.createDirectories(studio.resolve("$directory/imported"))
                Files.writeString(decoy.resolve("sarga.project.json"), "{\"schemaVersion\":1}\n")
                decoy
            }
        val link = Files.createDirectory(sandbox.resolve("published-link"))
        Files.createSymbolicLink(link.resolve("sarga.build.json"), studio.resolve("sarga.build.json"))

        assertEquals(listOf(studio), WorkspaceDiscovery.projects(sandbox))
        assertTrue(hidden.none { WorkspaceDiscovery.contained(studio, it, discovery = true) })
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
