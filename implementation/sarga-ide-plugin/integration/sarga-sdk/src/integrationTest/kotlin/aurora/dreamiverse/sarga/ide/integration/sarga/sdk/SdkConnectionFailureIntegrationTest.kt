package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkConnectionFailureIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun preservesTheSelectedSdkFailureAcrossBuildAndRunCommands() {
        val project = InstalledSdkProject(root)
        val installed = project.initialize()
        val missing = project.root.resolve("missing-sdk")
        val target = installed.copy(sdk = missing.toString())
        val build =
            BuildRequest(
                target,
                target.target,
                "model",
                "jvm",
                "any",
                null,
                "compile",
                grant(target, "compile"),
            )
        val launch =
            LaunchRequest(
                installed,
                null,
                "local",
                installed.target,
                null,
                null,
                emptyList(),
                emptyList(),
                false,
                grant(installed, "run"),
            )
        SargaSdkAdapter().use { adapter ->
            val review = (adapter.resolve(launch) as Result.Success).value
            val request = launch.copy(target = target)
            val invalidPlan = review.copy(request = request)
            val replies =
                listOf(
                    adapter.bind(target),
                    adapter.check(build),
                    adapter.destinations(target),
                    adapter.resolve(request),
                )
            for (reply in replies) assertConnectionFailure(reply, missing)

            val operations =
                listOf(
                    adapter.build(build),
                    adapter.launch(invalidPlan, request.grant),
                )
            for (operation in operations) {
                val events = operation.events().use { it.toList() }
                assertConnectionFailure(checkNotNull(events.last().terminal), missing)
                assertEquals(OperationPhase.FAILED, events.last().phase)
                assertTrue(events.all { it.outputs.isEmpty() })
                assertTrue(events.none { it.stage == "process-started" })
            }
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))
        }
    }

    @Test
    fun preservesTheSelectedSdkFailureAcrossSourceDiscoveryAndRuntimeInspection() {
        val fixture = InstalledSdkProject(root)
        val installed = fixture.initialize()
        val missing = fixture.root.resolve("missing-sdk")
        val target = installed.copy(sdk = missing.toString())
        val file = fixture.root.resolve("src/main/sarga/Gallery.sarga")
        val source = SourceSnapshot(target, file.toUri(), 1, "class Gallery")
        val navigation = SourceQuery(source, "definition", 6, null, null, null)
        val build = sdkStarterWrapperArchive(fixture.root, target)
        val run = RunRef("gallery-run", build, "local", "local", "unstarted")
        val query = InspectionQuery(run, null, null, setOf("world"), null)
        val capture = CaptureRequest(query, "frame", null, grant(target, "runtime.capture"))

        SargaSdkAdapter().use { adapter ->
            val failures =
                listOf(
                    adapter.actions(target, "local"),
                    adapter.capabilities(target),
                    adapter.destinationOptions(RunDestinationQuery(target, build)),
                    adapter.sourceRunEntries(source, null),
                    adapter.sourcePipelineUses(source, null, ownsSource = true),
                    adapter.nativeSourceEntry(source, null),
                    adapter.analyse(source, null),
                    adapter.symbols(source, 6, emptyMap()),
                    adapter.navigate(navigation),
                    adapter.edit(navigation.copy(action = "rename")),
                    adapter.inspect(query),
                    adapter.openNative(run, "editor", grant(target, "runtime.open")),
                    adapter.openSavedInsights(build, grant(target, "runtime.open")),
                    adapter.pipelineSources(target.workspace, target.sdk),
                )
            failures.forEach { assertConnectionFailure(it, missing) }

            val rejected = adapter.capture(capture).events().use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, rejected.phase)
            assertConnectionFailure(checkNotNull(rejected.terminal), missing)
            assertTrue(rejected.outputs.isEmpty())
            assertFailureCode(adapter.stop(run), "sdk.run-unknown")
            assertFailureCode(adapter.resumeInputs(run), "sdk.run-unknown")

            val unattributed = run.copy(build = build.copy(target = null))
            assertFailureCode(adapter.inspect(query.copy(run = unattributed)), "sdk.run-unknown")
            assertFailureCode(
                adapter.openSavedInsights(unattributed.build, grant(target, "runtime.open")),
                "sdk.runtime-receipt",
            )
            assertFalse(Files.exists(fixture.root.resolve("build/sarga/ide")))
        }
    }

    private fun assertFailureCode(
        result: Result<*>,
        code: String,
    ) {
        val failure = result as Result.Failure
        assertEquals(code, failure.diagnostics.single().code)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun refusesCommandsOnReleasedProvidersAndInspectsAgainAfterRebinding() {
        val project = InstalledSdkProject(root)
        val target = project.initialize().copy(target = "acting-preview", sdk = authoredConverter(root).toString())
        registerPreview(project.root, ":acting-preview")
        val build =
            BuildRequest(target, target.target, "pipeline", "jvm", "any", null, "compile", grant(target, "compile"))

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val query = PipelineQuery(target, ":acting-preview", null, grant(target, "pipeline.discover"))
            val entry = value(providers.pipelines.discover(query)).items.single()
            val inspection =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    entry,
                )
            val original = value(providers.pipelines.graph(inspection))
            assertTrue(value(providers.build.check(build)).isEmpty())

            adapter.close(target.workspace)
            assertReleased(providers.build.check(build), "sdk.compile-selection")
            assertReleased(providers.pipelines.graph(inspection), "pipeline.graph")
            val event =
                providers.build
                    .build(build)
                    .events()
                    .use { it.toList().last() }
            assertEquals(OperationPhase.FAILED, event.phase)
            assertReleased(checkNotNull(event.terminal), "sdk.operation")
            assertFalse(Files.exists(project.root.resolve("build/sarga/ide")))

            val rebound = value(adapter.bind(target))
            assertEquals(original, value(rebound.pipelines.graph(inspection)))
            assertTrue(value(rebound.build.check(build)).isEmpty())
            assertReleased(providers.pipelines.graph(inspection), "pipeline.graph")
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun keepsOtherBindingsUsableWhenAnEditorClosesItsProject() {
        val gallery = InstalledSdkProject(Files.createDirectory(root.resolve("gallery-preview")))
        val galleryTarget = gallery.initialize()
        val review = InstalledSdkProject(Files.createDirectory(root.resolve("review-preview")))
        val reviewTarget = review.initialize()
        val otherEditor = galleryTarget.copy(workspace = galleryTarget.workspace.copy(id = "gallery-second-editor"))
        registerPreview(gallery.root, ":gallery-preview")
        registerPreview(review.root, ":review-preview")

        val sessions = SdkBindings()
        SargaSdkAdapter(sessions).use { adapter ->
            val galleryProvider = value(adapter.bind(galleryTarget)).pipelines
            val reviewProvider = value(adapter.bind(reviewTarget)).pipelines
            val otherProvider = value(adapter.bind(otherEditor)).pipelines
            val galleryQuery = PipelineQuery(galleryTarget, null, null, grant(galleryTarget, "pipeline.discover"))
            val reviewQuery = PipelineQuery(reviewTarget, null, null, grant(reviewTarget, "pipeline.discover"))
            val editorQuery = PipelineQuery(otherEditor, null, null, grant(otherEditor, "pipeline.discover"))
            val preview = value(galleryProvider.discover(galleryQuery)).items.single()
            val sibling = value(reviewProvider.discover(reviewQuery)).items.single()
            assertEquals(":gallery-preview", preview.id)
            assertEquals(":review-preview", sibling.id)

            adapter.close(galleryTarget.workspace)

            assertReleased(galleryProvider.discover(galleryQuery), "pipeline.catalogue")
            assertEquals(sibling, value(reviewProvider.discover(reviewQuery)).items.single())
            val stillOpenPreview = value(otherProvider.discover(editorQuery)).items.single()
            assertEquals(preview.id, stillOpenPreview.id)
            assertEquals(otherEditor, stillOpenPreview.ref?.target)
            assertEquals(
                setOf(reviewTarget.workspace to reviewTarget.sdk, otherEditor.workspace to otherEditor.sdk),
                sessions.pinnedSdk.keys,
            )
        }
    }

    private fun registerPreview(
        project: Path,
        id: String,
    ) {
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        Files.copy(
            reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
            project.resolve("preview.yaml"),
        )
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":"$id","source":"preview.yaml"}]}""",
        )
    }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun assertConnectionFailure(
        result: Result<*>,
        missing: Path,
    ) {
        val diagnostic = (result as Result.Failure).diagnostics.single()
        assertEquals("sdk.connection", diagnostic.code)
        assertTrue(diagnostic.message.contains(missing.toString()), diagnostic.message)
    }

    private fun assertReleased(
        result: Result<*>,
        code: String,
    ) {
        val diagnostic = (result as Result.Failure).diagnostics.single()
        assertEquals(code, diagnostic.code)
        assertEquals("The Sarga SDK workspace connection is closed.", diagnostic.message)
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
