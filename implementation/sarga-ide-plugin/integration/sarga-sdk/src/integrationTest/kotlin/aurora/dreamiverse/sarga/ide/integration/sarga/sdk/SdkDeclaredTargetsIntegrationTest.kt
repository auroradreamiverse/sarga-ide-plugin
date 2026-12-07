package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeclaredProjectTargets
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DependencyView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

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
            val targets = discover(adapter, workspace).targets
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
            var snapshot = discover(adapter, workspace)
            assertEquals(snapshot, discover(adapter, workspace))
            for (file in listOf("sarga.build.json", "sarga.run.json", "sarga.project.json")) {
                Files.writeString(root.resolve(file), "\n", APPEND)
                val changed = discover(adapter, workspace)
                assertEquals(snapshot.targets.map { it.ref.target }, changed.targets.map { it.ref.target })
                assertNotEquals(snapshot.fingerprint, changed.fingerprint, file)
                val previousTarget = snapshot.targets.first().ref
                val currentTarget = changed.targets.first().ref
                assertNotEquals(previousTarget.graphFingerprint, currentTarget.graphFingerprint, file)
                snapshot = changed
            }
        }
    }

    @Test
    fun readsAndRepinsDeclarationsWhenAProjectHasNoRegisteredTargets() {
        val workspace = InstalledSdkProject(temporary).initialize().workspace
        val root = Path.of(workspace.root)
        val declaration = root.resolve("sarga.project.json")
        val support = Files.createDirectories(root.resolve("support"))
        Files.writeString(
            declaration,
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""},{"projectPath":":support","directory":"support"}],
              "targets": []
            }
            """.trimIndent(),
        )

        SargaSdkAdapter().use { adapter ->
            val original = discover(adapter, workspace)
            assertTrue(original.targets.isEmpty())
            assertEquals(mapOf(":" to root.toUri(), ":support" to support.toUri()), original.modules)
            assertEquals(original, discover(adapter, workspace))

            Files.writeString(declaration, "\n", APPEND)
            val revised = discover(adapter, workspace)
            assertTrue(revised.targets.isEmpty())
            assertNotEquals(original.fingerprint, revised.fingerprint)
            assertEquals(revised, discover(adapter, workspace))
        }

        assertFalse(Files.exists(root.resolve(".gradle")))
        assertFalse(Files.exists(root.resolve("build")))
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

    @Test
    fun exposesDeclaredLibraryAttachmentsOnlyWhileTheirArchiveMatchesThePublishedDigest() {
        val workspace = publishedCourse()
        val root = Path.of(workspace.root)
        val archive = Files.createDirectories(root.resolve("libs")).resolve("scene-math.jar")
        writeSceneLibrary(archive, "course-scene-math-v1")
        val digest = sdkFixtureDigest(archive)
        val json = ObjectMapper()
        val manifest = json.readTree(courseManifest) as ObjectNode
        val editor = manifest.withArray("targets").first() as ObjectNode
        val coordinate =
            json
                .createObjectNode()
                .put("group", "course.scenes")
                .put("module", "math")
                .put("version", "1")
        editor
            .withArray("apiLibraries")
            .addObject()
            .put("kind", "jvmModule")
            .set<JsonNode>("coordinate", coordinate)
        manifest
            .putArray("libraries")
            .addObject()
            .put("path", "libs/scene-math.jar")
            .put("sha256", digest)
            .put("url", "https://example.invalid/course/scene-math.jar")
            .set<JsonNode>("coordinate", coordinate)
        json.writeValue(root.resolve("sarga.project.json").toFile(), manifest)

        SargaSdkAdapter().use { adapter ->
            val approved = sceneMathDependencies(discover(adapter, workspace).targets.first())
            for (dependency in approved) {
                val binary = checkNotNull(dependency.binary)
                assertEquals(archive.toUri(), binary.uri)
                assertEquals(digest, binary.identity)
                assertEquals("jar", binary.format)
            }

            writeSceneLibrary(archive, "course-scene-math-v2")
            sceneMathDependencies(discover(adapter, workspace).targets.first()).forEach { assertNull(it.binary) }

            Files.delete(archive)
            sceneMathDependencies(discover(adapter, workspace).targets.first()).forEach { assertNull(it.binary) }
        }
        assertFalse(Files.exists(root.resolve(".gradle")))
        assertFalse(Files.exists(root.resolve("build")))
    }

    private fun sceneMathDependencies(target: TargetModel): List<DependencyView> {
        val entries = target.dependencies.filter { it.coordinate == "course.scenes:math:1" }
        assertEquals(listOf("compile", "runtime"), entries.map { it.scope })
        assertTrue(entries.all { it.kind == "jvmModule" })
        return entries
    }

    private fun writeSceneLibrary(
        archive: Path,
        content: String,
    ) {
        JarOutputStream(Files.newOutputStream(archive)).use { output ->
            output.putNextEntry(JarEntry("course/scenes/math.version"))
            output.write(content.toByteArray(Charsets.UTF_8))
            output.closeEntry()
        }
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
    ): DeclaredProjectTargets =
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
