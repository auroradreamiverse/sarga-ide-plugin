package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkDeclaredTargetsIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun discoversPublishedCourseAndSceneLibraryWithoutEvaluatingGradle() {
        val workspace = publishedCourse()
        val root = Path.of(workspace.root)
        val script = root.resolve("build.gradle.kts")
        val rejectedScript = "error(\"Gradle must not be evaluated during IDE discovery.\")\n"
        Files.writeString(script, rejectedScript)

        SargaSdkAdapter().use { adapter ->
            val targets = discover(adapter, workspace)
            assertEquals(listOf("editor", "court-library"), targets.map { it.ref.target })
            assertTrue(targets.all { it.ref.workspace == workspace && it.ref.dialect == SourceDialect.KOTLIN })
            val editor = targets.first()
            val game = checkNotNull(editor.gameTarget)
            assertEquals(":editor", game.target.targetId)
            assertEquals("unreal", game.engine)
            assertEquals("editor", game.target.role)
            assertTrue("unreal-editor" in editor.profileIds)
            assertTrue(
                editor.dependencies.any {
                    it.coordinate == ":assets:scenes:court-library" &&
                        it.scope == "compile"
                },
            )
            assertTrue(editor.dependencies.any { it.coordinate == "org.joml:joml:1.10.8" && it.scope == "runtime" })
            assertTrue("editor.analyze" in editor.capabilities.available)
            verifySceneLibrary(targets.last(), root)
        }

        assertEquals(rejectedScript, Files.readString(script))
        assertFalse(Files.exists(root.resolve(".gradle")))
        assertFalse(Files.exists(root.resolve("build")))
    }

    @Test
    fun repinsDeclaredTargetsWhenBuildRunOrProjectEvidenceChanges() {
        val workspace = publishedCourse()
        val root = Path.of(workspace.root)
        SargaSdkAdapter().use { adapter ->
            var targets = discover(adapter, workspace)
            assertEquals(targets, discover(adapter, workspace))
            for (file in listOf("sarga.build.json", "sarga.run.json", "sarga.project.json")) {
                Files.writeString(root.resolve(file), "\n", APPEND)
                val changed = discover(adapter, workspace)
                assertEquals(targets.map { it.ref.target }, changed.map { it.ref.target })
                assertNotEquals(targets.first().ref.graphFingerprint, changed.first().ref.graphFingerprint, file)
                targets = changed
            }
        }
    }

    @Test
    fun reportsMissingDeclarationsAndRejectsAnUnownedModule() {
        val workspace = publishedCourse()
        val root = Path.of(workspace.root)
        val declaration = root.resolve("sarga.project.json")
        SargaSdkAdapter().use { adapter ->
            Files.delete(declaration)
            val missing = adapter.declaredTargets(workspace, SourceDialect.KOTLIN) as Result.Failure
            assertEquals("PROJECT_DECLARATIONS_REQUIRED", missing.diagnostics.single().code)

            Files.writeString(declaration, courseManifest.replace("assets/scenes", "../scenes"))
            val escaped = adapter.declaredTargets(workspace, SourceDialect.KOTLIN) as Result.Failure
            assertEquals("sdk.project-declarations", escaped.diagnostics.single().code)
            assertTrue(
                escaped.diagnostics
                    .single()
                    .message
                    .contains("canonical workspace"),
            )
        }
        assertFalse(Files.exists(root.resolve(".gradle")))
    }

    private fun verifySceneLibrary(
        library: TargetModel,
        root: Path,
    ) {
        val module = root.resolve("assets/scenes")
        assertEquals(":assets:scenes", library.ref.module)
        assertEquals(module.toUri(), library.ref.moduleRoot)
        assertEquals("LIBRARY", library.kind)
        assertEquals(true, library.resourceOnly)
        assertEquals(
            listOf(module.resolve("src/main/sarga").toUri(), module.resolve("src/main/kotlin").toUri()),
            library.sources,
        )
    }

    private fun discover(
        adapter: SargaSdkAdapter,
        workspace: WorkspaceRef,
    ): List<TargetModel> =
        when (val result = adapter.declaredTargets(workspace, SourceDialect.KOTLIN)) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { "${it.code}: ${it.message}" })
        }

    private fun publishedCourse(): WorkspaceRef {
        val project = InstalledSdkProject(temporary)
        val workspace = project.initialize().workspace
        val root = Path.of(workspace.root)
        Files.createDirectories(root.resolve("assets/scenes"))
        Files.writeString(root.resolve("sarga.project.json"), courseManifest)
        Files.writeString(
            root.resolve("sarga.run.json"),
            """{"operations":[],"pipelines":[],"nativeBuildActions":[]}""",
        )
        return workspace
    }

    private companion object {
        val courseManifest =
            """
            {
              "schemaVersion": 1,
              "projects": [
                {"projectPath":":","directory":""},
                {"projectPath":":assets","directory":"assets"},
                {"projectPath":":assets:scenes","directory":"assets/scenes"}
              ],
              "targets": [
                {
                  "id":":editor",
                  "kind":"MODEL",
                  "providerClass":"example.CoursePlan",
                  "sourceRoots":[{"id":"course","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}],
                  "gameTarget":{
                    "engine":"unreal","engineBaseline":"unreal-5.8.4-58902052","role":"editor","platform":"Mac",
                    "abi":"arm64","toolProfileId":"unreal-editor",
                    "toolProfileRevision":"course-editor-existing-baseline"
                  },
                  "apiLibraries":[
                    {"kind":"projectComponent","target":{"projectPath":":assets:scenes","localId":"court-library"}}
                  ],
                  "runtimeLibraries":[
                    {"kind":"jvmModule","coordinate":{"group":"org.joml","module":"joml","version":"1.10.8"}}
                  ]
                },
                {
                  "id":":assets:scenes:court-library",
                  "kind":"LIBRARY",
                  "libraryCoordinate":{"group":"course.scenes","module":"court","version":"1.0.0"},
                  "resourceOnly":true,
                  "sourceRoots":[{"id":"court","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
                }
              ]
            }
            """.trimIndent()
    }
}
