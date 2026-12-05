package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkCatalogueReplyIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun refusesIncompleteModuleDiscoveryAndCanBindAfterReceivingACompleteCatalogue() {
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val work = Files.createDirectory(root.resolve("review")).toRealPath()
        val workspace = WorkspaceRef("review", work.toUri(), 1L)
        val target = TargetRef(workspace, ":", "main", launcher.toString(), "review-graph", SourceDialect.KOTLIN)
        val sessions = SdkBindings()
        val cases =
            mapOf(
                "version-multiple-lines" to "did not identify itself as the Sarga SDK",
                "version-without-revision" to "did not identify itself as the Sarga SDK",
                "missing-command" to "did not report its command catalogue",
                "missing-version-command" to "did not report its command catalogue",
                "module-error-stderr" to "--page requires a positive integer",
                "module-error-stdout" to "--page requires a positive integer",
                "module-error-silent" to "exited with code 2",
                "module-empty-response" to "Invalid page 1 from the Sarga module catalogue",
                "module-null-response" to "Invalid page 1 from the Sarga module catalogue",
                "module-nonobject-document" to "Invalid page 1 from the Sarga module catalogue",
                "module-missing-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-nonarray-rows" to "Invalid page 1 from the Sarga module catalogue",
                "module-wrong-row-count" to "Invalid page 1 from the Sarga module catalogue",
                "module-negative-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-total" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-page-count" to "Invalid page 1 from the Sarga module catalogue",
                "module-out-of-range-page-number" to "Invalid page 1 from the Sarga module catalogue",
                "module-trailing-document" to "Invalid page 1 from the Sarga module catalogue",
                "module-wrong-page" to "Invalid page 2 from the Sarga module catalogue",
                "module-total-changed" to "module catalogue changed during discovery",
                "module-missing-id" to "Invalid or duplicate Sarga module ID",
                "module-blank-id" to "Invalid or duplicate Sarga module ID",
                "module-duplicate-id" to "Invalid or duplicate Sarga module ID",
            )
        SargaSdkAdapter(sessions).use { adapter ->
            for ((mode, message) in cases) {
                Files.writeString(fault, mode)
                assertFailure(adapter.bind(target), "sdk.connection", message)
                assertTrue(sessions.pinnedSdk.isEmpty())
            }

            Files.writeString(fault, "module-empty-catalogue")
            val limited = value(adapter.capabilities(target))
            assertTrue("modules list" in limited.available)
            assertFalse(limited.available.any { it.startsWith("sarga.") })
            adapter.close(workspace)

            Files.delete(fault)
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))
            assertTrue("modules list" in capabilities.available)
            assertTrue(capabilities.available.any { it.startsWith("sarga.") })
            assertEquals(setOf(workspace to launcher.toString()), sessions.pinnedSdk.keys)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun reportsInvalidPipelineAndOperationPagesWithoutCachingThem() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString(), target = "acting-preview")
        registerPreview(project.root)

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            val faults =
                mapOf(
                    "pipeline-missing-count" to "invalid pipeline catalogue page",
                    "pipeline-missing-name" to "catalogue row lacks name",
                    "pipeline-trailing-document" to "invalid pipeline catalogue page",
                    "pipeline-text-run-status" to "lacks a runnable status",
                    "pipeline-text-project-version" to "lacks a valid version",
                    "pipeline-zero-project-version" to "lacks a valid version",
                    "pipeline-blank-origin" to "catalogue row lacks origin",
                    "pipeline-overflowing-version" to "lacks a valid version",
                    "pipeline-empty-library-version" to "lacks a valid version",
                    "pipeline-invalid-source" to "has an invalid source location",
                    "pipeline-missing-registration" to "lacks a project registration receipt",
                )
            for ((mode, message) in faults) {
                Files.writeString(fault, mode)
                assertFailure(providers.pipelines.discover(query), "pipeline.catalogue", message)
            }

            Files.writeString(fault, "pipeline-null-source")
            val template = value(providers.pipelines.discover(query)).items.single()
            val registration = checkNotNull(template.ref)
            assertEquals("pipeline-registration", registration.format)
            val declarations = project.root.resolve("sarga.run.json").toRealPath()
            assertEquals(declarations.toUri(), registration.uri)

            Files.writeString(fault, "pipeline-source-only")
            val sourceQuery = query.copy(term = "example.acting.preview")
            val sourceOnly = value(providers.pipelines.discover(sourceQuery)).items.single()
            assertEquals("example.acting.preview@1", sourceOnly.id)
            assertEquals("1", sourceOnly.version)
            assertFalse(sourceOnly.runnable)
            assertNull(sourceOnly.ref)

            val build =
                BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))
            Files.writeString(fault, "operation-wrong-size")
            assertFailure(providers.build.check(build), "sdk.compile-selection", "invalid operation catalogue page")

            Files.writeString(fault, "pipeline-nonrunnable-selection")
            val disabled = value(providers.pipelines.discover(query)).items.single()
            assertEquals(":acting-preview", disabled.id)
            assertFalse(disabled.runnable)
            assertFailure(
                providers.build.check(build),
                "sdk.compile-selection",
                "Select a runnable operation or pipeline",
            )
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))

            Files.delete(fault)
            val recovered = value(providers.pipelines.discover(query)).items.single()
            assertEquals(":acting-preview", recovered.id)
            assertTrue(value(providers.build.check(build)).isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun validatesTheExactSelectionWithTheSearchCapabilitiesReportedByTheSdk() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString(), target = "acting-preview")
        registerPreview(project.root)
        val build =
            BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))

        SargaSdkAdapter().use { adapter ->
            Files.writeString(fault, "missing-compile-command")
            assertFailure(adapter.check(build), "sdk.unsupported", "the native compile command")
            val terminal = adapter.build(build).events().use { events -> checkNotNull(events.toList().last().terminal) }
            assertFailure(terminal, "sdk.unsupported", "the native compile command")
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
            adapter.close(target.workspace)

            Files.writeString(fault, "missing-search-commands")
            assertFailure(adapter.check(build), "sdk.unsupported", "validation of the requested compile selection")
            adapter.close(target.workspace)

            Files.writeString(fault, "missing-pipeline-search")
            assertFailure(adapter.check(build), "sdk.compile-selection", "Select a runnable operation or pipeline")
            adapter.close(target.workspace)

            Files.writeString(fault, "missing-operation-search")
            assertTrue(value(adapter.check(build)).isEmpty())
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))

            adapter.close(target.workspace)
            Files.writeString(fault, "missing-pipeline-list")
            val pipelines = value(adapter.bind(target)).pipelines
            val blank = PipelineQuery(target, " ", null, grant(target, "pipeline.discover"))
            assertFailure(pipelines.discover(blank), "sdk.unsupported", "pipeline list")
            assertEquals(
                ":acting-preview",
                value(pipelines.discover(blank.copy(term = ":acting-preview"))).items.single().id,
            )

            adapter.close(target.workspace)
            Files.writeString(fault, "missing-pipeline-run")
            val discoveryOnly = value(adapter.bind(target)).pipelines
            val entry = value(discoveryOnly.discover(blank.copy(term = ":acting-preview"))).items.single()
            val request =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.run"),
                    entry,
                )
            val operation = discoveryOnly.run(request)
            val rejected = operation.events().use { events -> checkNotNull(events.toList().last().terminal) }
            assertFailure(rejected, "sdk.unsupported", "registered pipeline execution")
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun rejectsDuplicateRowsAndRefreshesWhenTheDeclarationsChangeDuringDiscovery() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString())
        val ids = listOf(":acting-preview", ":acting-preview-alternate")
        registerPreview(project.root, ids)
        val declarations = project.root.resolve("sarga.run.json")
        val saved = Files.readString(declarations)
        val replacement = project.root.resolve("sarga.run.updated.json")

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            val original = value(pipelines.discover(query))
            assertEquals(ids, original.items.map { it.id })

            Files.writeString(fault, "pipeline-duplicate-id")
            assertFailure(pipelines.discover(query), "pipeline.catalogue", "duplicate pipeline IDs")

            Files.writeString(fault, "pipeline-source-relocated")
            assertFailure(pipelines.discover(query), "pipeline.catalogue", "outside the workspace")
            val source = project.root.resolve("preview.yaml")
            Files.delete(source)
            Files.move(launcher.resolveSibling("relocated-preview.yaml"), source)

            Files.writeString(replacement, saved.replace(":acting-preview-alternate", ":acting-preview"))
            Files.writeString(fault, "pipeline-registration-invalid")
            assertFailure(pipelines.discover(query), "pipeline.catalogue-changed", "changed pipeline registration")
            Files.writeString(declarations, saved)

            val updatedSource = Files.copy(source, project.root.resolve("updated-preview.yaml")).toRealPath()
            val changed = saved.replace(":acting-preview-alternate", ":acting-preview-updated")
            Files.writeString(replacement, changed.replace("preview.yaml", updatedSource.fileName.toString()))
            Files.writeString(fault, "pipeline-registration-changed")
            assertFailure(pipelines.discover(query), "pipeline.catalogue-changed", "changed pipeline registration")
            assertFalse(Files.exists(source))

            Files.delete(fault)
            val refreshed = value(pipelines.discover(query))
            assertEquals(listOf(":acting-preview", ":acting-preview-updated"), refreshed.items.map { it.id })
            assertTrue(refreshed.items.all { it.ref?.uri == updatedSource.toUri() })
            assertNotEquals(original.revision, refreshed.revision)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun discardsThePageWhenPipelineDeclarationsChangeDuringSourceVerification() {
        val project = InstalledSdkProject(root)
        val launcher = writeSdkLauncher(root, "/sdk-catalogue-reply.sh")
        val fault = launcher.resolveSibling("fault")
        val target = project.initialize().copy(sdk = launcher.toString())
        registerPreview(project.root, listOf(":acting-preview"))
        val source = project.root.resolve("preview.yaml")
        val originalSource = Files.readString(source)
        val declarations = project.root.resolve("sarga.run.json")
        val previous = Files.readString(declarations)
        val updated = Files.writeString(root.resolve("updated-registration.json"), "$previous\n")
        val expanded = Files.copy(source, project.root.resolve("expanded-preview.yaml"))
        Files.newOutputStream(expanded, APPEND).use { output ->
            val whitespace = ByteArray(WHITESPACE_BLOCK_BYTES) { ' '.code.toByte() }
            repeat(WHITESPACE_BLOCKS) { output.write(whitespace) }
        }
        Files.writeString(fault, "pipeline-projecting-source")

        SargaSdkAdapter().use { adapter ->
            val pipelines = value(adapter.bind(target)).pipelines
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            val read = FutureTask { pipelines.discover(query) }
            val reader = Thread.ofPlatform().start(read)
            awaitSdkDigestRead(reader, "SdkPipelineCatalogue", "entry")
            Files.move(updated, declarations, ATOMIC_MOVE)
            assertFailure(
                read.get(SDK_CONCURRENT_TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                "pipeline.catalogue-changed",
                "Refresh the changed pipeline registration.",
            )

            Files.delete(fault)
            Files.writeString(source, originalSource)
            val current = value(pipelines.discover(query)).items.single()
            assertEquals(":acting-preview", current.id)
            assertEquals(source.toRealPath().toUri(), checkNotNull(current.ref).uri)
        }
    }

    private fun registerPreview(
        project: Path,
        ids: List<String> = listOf(":acting-preview"),
    ) {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        Files.copy(reference.resolve("examples/blender/acting/pipelines/preview.yaml"), project.resolve("preview.yaml"))
        val rows = ids.joinToString(",") { """{"id":"$it","source":"preview.yaml"}""" }
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[$rows]}""",
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertFailure(
        result: Result<*>,
        code: String,
        message: String,
    ) {
        val diagnostic =
            assertInstanceOf(
                Result.Failure::class.java,
                result,
                "Expected $code with $message",
            ).diagnostics.single()
        assertEquals(code, diagnostic.code)
        assertTrue(diagnostic.message.contains(message), diagnostic.message)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private companion object {
        const val WHITESPACE_BLOCK_BYTES = 1024 * 1024
        const val WHITESPACE_BLOCKS = 192
    }
}
