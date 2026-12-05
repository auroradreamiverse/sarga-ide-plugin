package aurora.dreamiverse.sarga.ide.client.authoring

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoringClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.authoring.analysis.AnalysisService
import aurora.dreamiverse.sarga.ide.service.authoring.completion.CompletionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class NativeAuthoringClientIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun preservesTheSelectedUnrealSourceForNavigationAndCompletion() {
        val saved = scene()
        SargaSdkAdapter().use { sdk ->
            val client = AuthoringClient(AnalysisService(sdk), CompletionService())
            assertSavedDeclaration(client, saved)
            val edited =
                saved.copy(
                    version = saved.version + 1,
                    text = saved.text.replace("UnrealTargetSpec.Kind.EDITOR", "17"),
                )
            val result = success(client.update(edited))
            val mismatch = result.diagnostics.single { it.code == "ARGUMENT_TYPE_MISMATCH" }
            val location = checkNotNull(mismatch.authored)
            assertEquals(edited.version, location.revision)
            assertEquals("17", edited.text.substring(location.range.start, location.range.end))

            val builder = edited.copy(version = edited.version + 1, text = WORLD_SOURCE)
            client.update(builder)
            val cursor = builder.text.indexOf("createMap") + "crea".length
            val completed = success(client.complete(builder, cursor))
            assertEquals(builder, completed.context.source)
            val map = completed.items.single { it.label == "createMap" && it.placeholders.isEmpty() }
            assertEquals(builder.version, map.edit?.span?.revision)
            assertEquals(map, success(client.resolve(builder, cursor, map.id)))

            val current = builder.copy(version = builder.version + 1, text = builder.text + "\n")
            client.update(current)
            val stale = client.resolve(builder, cursor, map.id) as Result.Failure
            assertEquals("analysis.stale", stale.diagnostics.single().code)
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
        }
    }

    @Test
    fun offersUnrealTemplateOnlyWhenTheSelectedProfileProvidesItsPrerequisite() {
        verifyProfileCompletion("enabled", true)
        verifyProfileCompletion("disabled", false)
    }

    @Test
    fun previewsAnUnsavedCourseMemberWithoutChangingEitherFile() {
        val saved = scene()
        val draft =
            saved.copy(
                version = saved.version + 1,
                text = "package example\nabstract class CourseLighting : LightingCue {}",
            )
        val peerUri = Path.of(saved.uri).resolveSibling("LightingCue.sarga").toUri()
        val peer = saved.copy(uri = peerUri, text = "package example\ninterface LightingCue { fun exposure(): Int }")
        SargaSdkAdapter().use { sdk ->
            val client = AuthoringClient(AnalysisService(sdk), CompletionService())
            success(client.update(draft))
            success(client.update(peer))
            val query = SourceQuery(draft, "generateMembers", null, null, null, null)
            val context = success(client.editContext(query))
            val candidate = context.editCandidates.single { it.label == "exposure" }
            assertEquals(draft, context.source)
            assertEquals(draft.version, candidate.source.revision)
            val selection = EditorActionSelection(typeSymbolId = candidate.symbolId, memberIds = listOf(candidate.id))
            val edit = success(client.edit(query.copy(selection = candidate.source.range, actionSelection = selection)))
            assertTrue(
                edit.changes
                    .single()
                    .replacement
                    .contains("override fun exposure(): Int"),
            )
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
            assertFalse(Files.exists(Path.of(peerUri)))

            client.close(peer)
            assertFalse(success(client.editContext(query)).editCandidates.any { it.id == candidate.id })
        }
    }

    private fun verifyProfileCompletion(
        profile: String,
        expectTemplate: Boolean,
    ) {
        val original = scene(profile)
        val source = original.copy(version = original.version + 1, text = WORLD_SOURCE)
        val cursor = source.text.indexOf("createMap") + "crea".length
        SargaSdkAdapter().use { sdk ->
            val completions = CompletionService()
            val client = AuthoringClient(AnalysisService(sdk), completions)
            success(client.update(source))
            val discovered = awaitPublicExports(client, source, cursor)
            assertEquals(source, discovered.context.source)
            val actual = discovered.context.moduleFingerprints[UNREAL_MODULE]
            assertNotNull(actual, discovered.diagnostics.toString())
            val bundled = completions.catalogueModules(SourceDialect.KOTLIN).getValue(UNREAL_MODULE)
            assertEquals(bundled, actual)
            assertFalse(
                discovered.diagnostics.any { it.code == "catalogue.incompatible" && UNREAL_MODULE in it.message },
            )
            val native = discovered.items.single { it.label == "createMap" && it.placeholders.isEmpty() }
            assertEquals(source.version, native.edit?.span?.revision)
            assertEquals(native, success(client.resolve(source, cursor, native.id)))
            val templates = discovered.items.filter { it.label == "createMap" && it.placeholders.isNotEmpty() }
            assertEquals(if (expectTemplate) 1 else 0, templates.size, discovered.diagnostics.toString())
            templates.forEach { template ->
                assertEquals(source.version, template.edit?.span?.revision)
                assertEquals(template, success(client.resolve(source, cursor, template.id)))
            }
        }
    }

    private fun awaitPublicExports(
        client: AuthoringClientApi,
        source: SourceSnapshot,
        cursor: Int,
    ): CompletionResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(EXPORT_DISCOVERY_SECONDS)
        var result = success(client.complete(source, cursor))
        while (result.context.incomplete && result.context.moduleFingerprints.isEmpty() &&
            System.nanoTime() < deadline
        ) {
            Thread.sleep(EXPORT_POLL_MILLIS)
            result = success(client.complete(source, cursor))
        }
        return result
    }

    private fun assertSavedDeclaration(
        client: AuthoringClient,
        source: SourceSnapshot,
    ) {
        assertFalse(success(client.update(source)).diagnostics.any { it.severity == "error" })
        val original = Path.of(source.uri).resolveSibling("CourseProject.sarga")
        val offset = source.text.indexOf("courseProject") + 1
        val query = SourceQuery(source, "declaration", offset, null, null, null)
        val match = success(client.navigate(query)).items.single()
        assertEquals(original.toUri(), match.source.uri)
        val bytes = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(original))
        assertEquals(HexFormat.of().formatHex(bytes), match.source.contentDigest)
        val declaration = Files.readString(original)
        assertEquals("courseProject", declaration.substring(match.source.range.start, match.source.range.end))
    }

    private fun scene(profile: String = "enabled"): SourceSnapshot {
        val project = Files.createDirectories(sandbox.resolve(profile)).toRealPath()
        val module = project.resolve("gameplay")
        val sources = Files.createDirectories(module.resolve("src/main/sarga/example"))
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "projects": [{"directory": "", "projectPath": ":"}, {"directory": "gameplay", "projectPath": ":gameplay"}],
              "schemaVersion": 1,
              "targets": []
            }
            """.trimIndent(),
        )
        Files.writeString(
            module.resolve("sarga.project.json"),
            """
            {
              "projects": [{"directory": "", "projectPath": ":"}],
              "schemaVersion": 1,
              "targets": [{
                "id": ":game-editor",
                "kind": "MODEL",
                "providerClass": "example.CourseModel",
                "sourceRoots": [{"id": "gameplay", "kotlinRoot": "src/main/kotlin", "sargaRoot": "src/main/sarga"}],
                "profileRequests": [{"choiceId": "unreal-plugin-pythonscriptplugin", "candidateId": "$profile"}]
              }]
            }
            """.trimIndent(),
        )
        Files.writeString(
            sources.resolve("CourseProject.sarga"),
            """
            package example

            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealProjectSpec

            val courseProject = UnrealProjectSpec("CourseReview", "5.8", setOf("PythonScriptPlugin"))
            """.trimIndent(),
        )
        val target =
            TargetRef(
                WorkspaceRef("course-authoring", project.toUri(), 1),
                ":gameplay",
                "game-editor",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                "course-authoring",
                SourceDialect.KOTLIN,
                module.toUri(),
            )
        val uri = Files.writeString(sources.resolve("CourseTarget.sarga"), TARGET_SOURCE).toUri()
        return SourceSnapshot(target, uri, 1, TARGET_SOURCE)
    }

    private fun <T> success(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val EXPORT_DISCOVERY_SECONDS = 120L
        const val EXPORT_POLL_MILLIS = 250L
        const val UNREAL_MODULE = ":authoring.unreal.core"

        val TARGET_SOURCE =
            """
            package example

            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec

            val courseEditor = UnrealTargetSpec(courseProject.name, UnrealTargetSpec.Kind.EDITOR, listOf("CourseRuntime"))
            """.trimIndent() + "\n"

        val WORLD_SOURCE =
            """
            package example

            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi

            fun makeWorld(world: UnrealWorldApi) = world.createMap
            """.trimIndent() + "\n"
    }
}
