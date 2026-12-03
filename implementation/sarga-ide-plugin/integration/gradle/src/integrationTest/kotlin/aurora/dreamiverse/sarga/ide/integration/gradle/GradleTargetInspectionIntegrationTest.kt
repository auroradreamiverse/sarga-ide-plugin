package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleBuildModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GradleTaskRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class GradleTargetInspectionIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `imports custom Sarga roots using the installed SDK starter and target inspection`() {
        val project = createStarter()
        val sargaSources = Files.createDirectories(project.resolve("gallery/models"))
        val kotlinSources = Files.createDirectories(project.resolve("gallery/interop"))
        Files.writeString(
            project.resolve("build.gradle.kts"),
            "\nsarga.targets.named(\"main\") {\n" +
                "    sourceRoots.pair(\"gallery\", \"gallery/models\", \"gallery/interop\")\n}\n",
            APPEND,
        )
        val main = readModel(project).project.targets.single { it.ref.target == "main" }
        val expected = listOf(sargaSources, kotlinSources).map { it.toRealPath().toUri() }
        assertTrue(main.sources.containsAll(expected), main.sources.toString())
    }

    @Test
    fun importsEverySourcePageAndPreservesTheDeclaredLibraryLanes() {
        val project = createStarter().toRealPath()
        Files.writeString(project.resolve("build.gradle.kts"), "\n$pagedDeclarations\n", APPEND)
        val model =
            GradleAdapter().use { gradle ->
                val imported = readModel(project, gradle)
                val target =
                    imported.project.targets
                        .single { it.ref.target == "main" }
                        .ref
                val task = ":sargaCompile__main"
                val grant = ActionGrant(target.workspace, task, true, target.graphFingerprint, "approved")
                val build = BuildRequest(target, "main", "preview", "jvm", "any", "preview", task, grant)
                assertEquals(
                    Result.Success(Unit),
                    gradle.validateTask(GradleTaskRequest(target, task, emptyList(), grant, build)),
                )
                imported
            }
        val main = model.project.targets.single { it.ref.target == "main" }
        val pagedSources =
            (1..ROOTS_ACROSS_TWO_PAGES).flatMap { number ->
                listOf("sarga", "kotlin").map { language -> project.resolve("gallery/zone-$number/$language").toUri() }
            }

        assertEquals(pagedSources, main.sources)
        val content = model.project.targets.single { it.ref.target == "content" }
        assertEquals("LIBRARY", content.kind)
        assertEquals(true, content.resourceOnly)
        assertEquals("MODEL", main.kind)
        assertEquals(false, main.resourceOnly)
        assertEquals(listOf("preview"), main.profileIds)
        assertEquals(
            listOf(
                Triple("api", "projectComponent", ":materials"),
                Triple("implementation", "moduleComponent", "gallery:shapes:1.0"),
                Triple("runtime", "jvmModule", "org.example:mesh-interop:2.0"),
            ),
            main.dependencies.map { Triple(it.scope, it.kind, it.coordinate) },
        )
        assertEquals(
            listOf(
                "library/library.jar",
                "resources",
            ).map { project.resolve("build/sarga/targets/materials/$it").toUri() },
            model.outputsByTask[":sargaPackage__materials"],
        )
        assertFalse(Files.exists(project.resolve("build/sarga/targets/main/compiled/code.jar")))
    }

    private fun createStarter(): Path {
        val project = directory.resolve("gallery")
        val init =
            ProcessBuilder(System.getenv("SARGA_SDK_EXECUTABLE"), "init", project.toString())
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(directory.resolve("sarga-init.log").toFile())
                .start()
        if (!init.waitFor(90, TimeUnit.SECONDS)) {
            init.destroyForcibly()
            error("Sarga starter creation timed out.")
        }
        check(init.exitValue() == 0) { Files.readString(directory.resolve("sarga-init.log")) }
        return project
    }

    private fun readModel(project: Path): GradleBuildModel = GradleAdapter().use { readModel(project, it) }

    private fun readModel(
        project: Path,
        gradle: GradleAdapter,
    ): GradleBuildModel {
        val workspace = WorkspaceRef("gallery", project.toUri(), 1)
        val grant = ActionGrant(workspace, "gradle.import", true, "", "approved")
        val terminal = gradle.readModel(workspace, grant).events().use { it.toList().last().terminal }
        return when (terminal) {
            is Result.Success -> terminal.value
            is Result.Failure -> error(terminal.diagnostics.joinToString { it.message })
            null -> error("Gradle import ended without a result.")
        }
    }

    private companion object {
        const val ROOTS_ACROSS_TWO_PAGES = 101

        val pagedDeclarations =
            """
            sarga.targets.register("materials") {
                kind.set(TargetKind.LIBRARY)
                providerClass.set("example.MainModel")
                libraryCoordinate.set(aurora.dreamiverse.sarga.gradle.plugin.dsl.GradleModuleCoordinate("gallery", "materials", "1.0"))
            }
            sarga.targets.register("content") {
                kind.set(TargetKind.LIBRARY)
                resourceOnly.set(true)
                libraryCoordinate.set(aurora.dreamiverse.sarga.gradle.plugin.dsl.GradleModuleCoordinate("gallery", "content", "1.0"))
            }
            sarga.targets.named("main") {
                for (number in 1..$ROOTS_ACROSS_TWO_PAGES) {
                    val root = "gallery/zone-" + number
                    sourceRoots.pair("zone-" + number, root + "/sarga", root + "/kotlin")
                }
                selectProfile("quality", "preview")
                apiLibraries.add(aurora.dreamiverse.sarga.gradle.plugin.dsl.GradleLibraries.project(":", "materials"))
                implementationLibraries.add(aurora.dreamiverse.sarga.gradle.plugin.dsl.GradleLibraries.module("gallery", "shapes", "1.0"))
                runtimeLibraries.add(aurora.dreamiverse.sarga.gradle.plugin.dsl.GradleLibraries.jvm("org.example", "mesh-interop", "2.0"))
            }
            """.trimIndent()
    }
}
