package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkLanguageAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkUnrealEditorIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun analysesAndNavigatesUnrealAuthoringInAnIndependentlyDeclaredGameModule() {
        val saved = unrealSource()
        val authored = Path.of(saved.uri)
        val declaration = authored.resolveSibling("CourseProject.sarga")
        val target = saved.target
        val changed = saved.copy(version = 9, text = courseTarget.replace("UnrealTargetSpec.Kind.EDITOR", "17"))

        SargaSdkAdapter().use { adapter ->
            val provider = value(adapter.bind(target)).language
            val valid = value(provider.analyse(saved))
            assertEquals(saved, valid.source)
            assertFalse(valid.diagnostics.any { it.severity == "error" })

            val invalid = value(provider.analyse(changed))
            val mismatch = invalid.diagnostics.single { it.code == "ARGUMENT_TYPE_MISMATCH" }
            val span = checkNotNull(mismatch.authored)
            assertEquals(changed.uri, span.uri)
            assertEquals(changed.version, span.revision)
            assertEquals("17", changed.text.substring(span.range.start, span.range.end))

            val use = courseTarget.indexOf("courseProject") + 2
            val query = SourceQuery(saved, "declaration", use, null, null, null)
            val found = value(provider.navigate(query)).items.single()
            assertEquals(declaration.toUri(), found.source.uri)
            assertNull(found.source.revision)
            assertEquals(sdkFixtureDigest(declaration), found.source.contentDigest)
            assertEquals("courseProject", courseProject.substring(found.source.range.start, found.source.range.end))
            assertEquals(courseTarget, Files.readString(authored))
        }
    }

    @Test
    fun completesNativeUnrealAndBlenderMembersForTheirActualReceivers() {
        val saved = unrealSource()
        val source = saved.copy(version = 11, text = completionSource)
        SargaSdkAdapter().use { adapter ->
            val provider = value(adapter.bind(source.target)).language
            assertNativeCompletion(provider, source, "api.project", "proj", "UnrealProjectApi")
            assertNativeCompletion(provider, source, "world.createMap", "crea", "UnrealWorldApi")
            assertNativeCompletion(provider, source, "origin.component", "comp", "BlenderScriptOrigin")
            assertNativeCompletion(provider, source, "shadeValue()", "sh", null)

            val unavailable = value(provider.symbols(source, cursor(source, "api.createMap", "crea")))
            assertFalse(unavailable.symbols.any { it.label == "createMap" })
            assertEquals(saved.text, Files.readString(Path.of(saved.uri)))
        }
    }

    @Test
    fun reportsUnsupportedJavaCompletionWhileJavaAnalysisIsAvailable() {
        val saved = unrealSource()
        val source = saved.copy(target = saved.target.copy(dialect = SourceDialect.JAVA), text = completionSource)
        SargaSdkAdapter().use { adapter ->
            val provider = value(adapter.bind(source.target)).language
            val result = provider.symbols(source, cursor(source, "world.createMap", "crea"))
            assertTrue(
                assertInstanceOf(Result.Failure::class.java, result).diagnostics.any {
                    it.code ==
                        "JAVA_EDITOR_OPERATION_UNAVAILABLE"
                },
            )
        }
    }

    private fun assertNativeCompletion(
        provider: SdkLanguageAccess,
        source: SourceSnapshot,
        expression: String,
        prefix: String,
        receiver: String?,
    ) {
        val context = value(provider.symbols(source, cursor(source, expression, prefix)))
        val name = expression.substringAfterLast('.').substringBefore('(')
        val item = context.symbols.single { it.label == name }
        val edit = checkNotNull(item.edit)
        assertEquals(source, context.source)
        assertEquals(receiver, context.receiver)
        assertEquals(source.uri, edit.span.uri)
        assertEquals(source.version, edit.span.revision)
        assertEquals(name, edit.replacement)
        assertEquals(name, source.text.substring(edit.span.range.start, edit.span.range.end))
        assertTrue(context.accessibleExports.any { it.contains(name) })
        if (name == "project" || name == "createMap") {
            val published = context.publishedExports.entries.single { (_, value) -> value.signature.startsWith("$name(") }
            assertEquals(":authoring.unreal.core", published.value.moduleId)
            assertEquals(context.moduleFingerprints[published.value.moduleId], published.value.moduleFingerprint)
            assertTrue(published.key in context.accessibleExports)
        }
    }

    private fun cursor(
        source: SourceSnapshot,
        expression: String,
        prefix: String,
    ): Int = source.text.lastIndexOf(expression) + expression.indexOf(prefix) + prefix.length

    private fun unrealSource(): SourceSnapshot {
        val project = root.toRealPath()
        val module = project.resolve("gameplay")
        val sources = Files.createDirectories(module.resolve("src/main/sarga/example"))
        val declaration = sources.resolve("CourseProject.sarga")
        val authored = sources.resolve("CourseTarget.sarga")
        Files.writeString(project.resolve("sarga.project.json"), workspaceDeclarations)
        Files.writeString(module.resolve("sarga.project.json"), moduleDeclarations)
        Files.writeString(declaration, courseProject)
        Files.writeString(authored, courseTarget)

        val target =
            TargetRef(
                WorkspaceRef("course-review", project.toUri(), 1),
                ":gameplay",
                "game-editor",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                "course-review-model",
                SourceDialect.KOTLIN,
                module.toUri(),
            )
        return SourceSnapshot(target, authored.toUri(), SAVED_VERSION, courseTarget)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val SAVED_VERSION = 8L
        val workspaceDeclarations =
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}, {"projectPath": ":gameplay", "directory": "gameplay"}],
              "targets": []
            }
            """.trimIndent()
        val moduleDeclarations =
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}],
              "targets": [{
                "id": ":game-editor",
                "kind": "MODEL",
                "providerClass": "example.CourseModel",
                "profileRequests": [{"choiceId": "unreal.plugin.PythonScriptPlugin", "candidateId": "enabled"}],
                "sourceRoots": [{"id": "gameplay", "sargaRoot": "src/main/sarga", "kotlinRoot": "src/main/kotlin"}]
              }]
            }
            """.trimIndent()
        val courseProject =
            """
            package example

            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealProjectSpec

            val courseProject = UnrealProjectSpec("CourseReview", "5.8", setOf("PythonScriptPlugin"))
            """.trimIndent() + "\n"
        val completionSource =
            """
            package example

            import aurora.dreamiverse.sarga.authoring.blender.core.execution.BlenderScriptOrigin
            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealProjectApi
            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi

            fun makeProject(api: UnrealProjectApi) = api.project
            fun makeWorld(world: UnrealWorldApi) = world.createMap
            fun wrongReceiver(api: UnrealProjectApi) = api.createMap
            fun inspect(origin: BlenderScriptOrigin) = origin.component
            fun shadeValue() = 1
            fun frameShade() = shadeValue()
            """.trimIndent() + "\n"
        val courseTarget =
            """
            package example

            import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec

            val courseEditor = UnrealTargetSpec(courseProject.name, UnrealTargetSpec.Kind.EDITOR, listOf("CourseRuntime"))
            """.trimIndent() + "\n"
    }
}
