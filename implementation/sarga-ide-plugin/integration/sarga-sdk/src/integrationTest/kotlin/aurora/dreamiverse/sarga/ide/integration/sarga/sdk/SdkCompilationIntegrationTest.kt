package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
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
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkCompilationIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun opensAnArchiveProducedByTheInstalledSdkAndVerifiesItsIdentity() {
        SargaSdkAdapter().use { adapter ->
            val request = request()
            writeProject(adapter, request.target)
            val archive = compilePreviewArchive(request.target)
            val file = Path.of(archive.uri)

            val artefacts = value(adapter.bind(request.target)).artefacts
            val query = ArtefactQuery(request.target, "jar", null, null)
            assertTrue(value(artefacts.browse(query)).items.isEmpty())
            assertEquals("CURSOR_EXPIRED", errorCode(artefacts.browse(query.copy(cursor = "expired"))))
            val view = value(artefacts.open(archive))
            assertEquals(Files.size(file).toString(), view.metadata["bytes"])
            assertTrue(checkNotNull(view.representation).lineSequence().any { it == "gallery/PreviewCaption.class" })

            Files.writeString(file, "changed", APPEND)
            assertEquals("artefact.modified", errorCode(artefacts.open(archive)))
            Files.delete(file)
            assertEquals("artefact.read", errorCode(artefacts.open(archive)))
        }
    }

    @Test
    fun retainsProcessAndLogEvidenceWhenTheSdkRejectsAClassArchiveForLaunch() {
        SargaSdkAdapter().use { adapter ->
            val target = request().target
            writeProject(adapter, target)
            val archive = compilePreviewArchive(target)
            val grant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "approved")
            val request =
                LaunchRequest(
                    target,
                    archive,
                    "local",
                    target.target,
                    null,
                    null,
                    emptyList(),
                    listOf("preview"),
                    false,
                    grant,
                )
            assertEquals("local", value(adapter.destinations(target)).single().id)
            val plan = value(adapter.resolve(request))
            assertEquals(archive, plan.resolvedBuild)
            val operation = adapter.launch(plan, grant)
            val events = operation.events().use { it.toList() }
            val started = checkNotNull(events.single { it.stage == "process-started" }.snapshot)
            val completed = checkNotNull(events.single { it.stage == "process-exited" }.snapshot)
            val role = started.roles.single()
            val terminal = events.last()

            assertEquals("preview", role.role)
            assertTrue(role.processId.toLong() > 0)
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertEquals(OperationPhase.FAILED, completed.phase)
            val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", diagnostic.code)
            assertTrue(diagnostic.message.contains("JAR has no Sarga plan index"), diagnostic.message)
            val errorLog = checkNotNull(diagnostic.log)
            assertEquals(operation.id, errorLog.producer)
            assertTrue(Files.readString(Path.of(errorLog.uri)).contains("JAR has no Sarga plan index"))
            assertEquals("sdk.run-inactive", errorCode(adapter.stop(role)))
            val disarmed = request.copy(grant = grant.copy(trusted = false, confirmation = ""))
            assertEquals(disarmed, value(adapter.resumeInputs(role)))
        }
    }

    @Test
    fun rejectsStaleApprovalsAndIncompatibleBuildSelections() {
        SargaSdkAdapter().use { adapter ->
            val request = request()
            val build = value(adapter.bind(request.target)).build
            val grant = request.grant
            val newer = request.target.workspace.copy(revision = request.target.workspace.revision + 1)
            val rejections =
                listOf(
                    request.copy(grant = grant.copy(trusted = false)),
                    request.copy(grant = grant.copy(confirmation = " ")),
                    request.copy(grant = grant.copy(workspace = newer)),
                    request.copy(grant = grant.copy(selectionFingerprint = "older-graph")),
                    request.copy(grant = grant.copy(action = "inspect")),
                    request.copy(
                        target = request.target.copy(graphFingerprint = " "),
                        grant = grant.copy(selectionFingerprint = " "),
                    ),
                    request.copy(
                        target = request.target.copy(workspace = newer),
                        grant = grant.copy(workspace = newer),
                    ),
                )
            for (selection in rejections) {
                assertEquals("sdk.unapproved", errorCode(build.check(selection)))
                assertEquals("sdk.unapproved", errorCode(result(build.build(selection))))
            }

            val incompatible =
                listOf(
                    request.copy(action = "package", grant = grant.copy(action = "package")),
                    request.copy(target = request.target.copy(dialect = SourceDialect.JAVA)),
                    request.copy(variant = "preview"),
                    request.copy(platform = "Android"),
                    request.copy(architecture = "unavailable"),
                )
            for (selection in incompatible) {
                assertEquals("sdk.unsupported", errorCode(build.check(selection)))
                assertEquals("sdk.unsupported", errorCode(result(build.build(selection))))
            }
            assertFalse(Files.exists(root.resolve("build")))

            writeProject(adapter, request.target)
            val unknownProfile = request.copy(profile = "quality")
            assertEquals("sdk.build-selection", errorCode(build.check(unknownProfile)))
            assertEquals("sdk.build-selection", errorCode(result(build.build(unknownProfile))))
            assertFalse(Files.exists(root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun explainsMissingRunnableSelectionsAndRetainsNativeBuildDiagnostics() {
        SargaSdkAdapter().use { adapter ->
            val request = request()
            writeProject(adapter, request.target)
            val model = (adapter.check(request) as Result.Failure).diagnostics.single()
            assertEquals("sdk.compile-selection", model.code)
            assertTrue(model.message.contains("declared Gradle compile task"), model.message)
            val missing = request.copy(target = request.target.copy(target = "preview"), variant = "preview")
            val selection = (adapter.check(missing) as Result.Failure).diagnostics.single()
            assertEquals("sdk.compile-selection", selection.code)
            assertTrue(selection.message.contains(":preview"), selection.message)

            val operation = adapter.build(request)
            val terminal = operation.events().use { it.toList().last() }
            val error = (terminal.terminal as Result.Failure).diagnostics.single()
            assertEquals(OperationPhase.FAILED, terminal.phase)
            assertEquals("sdk.command", error.code)
            assertTrue(error.message.contains("sarga.run.json"), error.message)
            assertFalse(Files.exists(root.resolve("build/sarga/ide/${operation.id}/code.jar")))

            Files.writeString(root.resolve("sarga.run.json"), """{"operations":[{"role":"component"}]}""")
            val malformed = (adapter.check(request) as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", malformed.code)
            assertTrue(malformed.message.contains("execution declaration"), malformed.message)
        }
    }

    private fun request(): BuildRequest {
        val workspace = WorkspaceRef("gallery", root.toRealPath().toUri(), 1L)
        val target =
            TargetRef(
                workspace,
                ":",
                "main",
                System.getenv("SARGA_SDK_EXECUTABLE"),
                "gallery-graph",
                SourceDialect.KOTLIN,
            )
        val grant = ActionGrant(workspace, "compile", true, target.graphFingerprint, "approved")
        return BuildRequest(target, "main", "model", "jvm", "any", null, "compile", grant)
    }

    private fun writeProject(
        adapter: SargaSdkAdapter,
        target: TargetRef,
    ) {
        val scaffold =
            ScaffoldRequest(
                target.workspace,
                target.workspace.root,
                "gallery",
                "project",
                target.sdk,
                target.dialect,
                "default",
                emptyList(),
                emptySet(),
                emptyList(),
                true,
            )
        val starter = value(adapter.prepareScaffold(scaffold))
        val identity = starter.single { it.relativePath == "sarga.build.json" }
        Files.write(root.resolve(identity.relativePath), identity.content.toByteArray())
        val model = starter.single { it.relativePath == "src/main/sarga/example/Main.sarga" }
        val source = root.resolve(model.relativePath)
        Files.createDirectories(source.parent)
        Files.write(source, model.content.toByteArray())
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath": ":", "directory": ""}],
              "targets": [{"id": ":main", "kind": "MODEL", "providerClass": "example.MainModel"}]
            }
            """.trimIndent(),
        )
    }

    private fun compilePreviewArchive(target: TargetRef): ArtefactRef {
        val source =
            Files.writeString(
                root.resolve("PreviewCaption.sarga"),
                """
                package gallery

                class PreviewCaption {
                    fun label(): String = "Gallery lighting preview"
                }
                """.trimIndent(),
            )
        val output = root.resolve("preview.jar")
        val transcript = root.resolve("compile.log")
        val process =
            ProcessBuilder(
                target.sdk,
                "-C",
                root.toRealPath().toString(),
                "compile",
                source.toString(),
                "--jar",
                output.toString(),
            ).redirectErrorStream(true)
                .redirectOutput(transcript.toFile())
                .start()
        if (!process.waitFor(COMPILE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Sarga compilation timed out.")
        }
        check(process.exitValue() == 0) { Files.readString(transcript) }
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output))
        return ArtefactRef(output.toUri(), "jar", HexFormat.of().formatHex(digest), target, null, null)
    }

    private fun <T> result(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun errorCode(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private companion object {
        const val COMPILE_TIMEOUT_SECONDS = 90L
    }
}
