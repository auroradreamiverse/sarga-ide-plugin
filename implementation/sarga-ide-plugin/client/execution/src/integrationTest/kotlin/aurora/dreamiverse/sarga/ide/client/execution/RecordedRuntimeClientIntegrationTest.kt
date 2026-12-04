package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.service.creative.artefacts.ArtefactService
import aurora.dreamiverse.sarga.ide.service.execution.build.BuildService
import aurora.dreamiverse.sarga.ide.service.execution.debugger.DebuggerService
import aurora.dreamiverse.sarga.ide.service.execution.run.RunService
import aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection.RuntimeInspectionService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUS_RUNTIME_RECORDING", matches = ".+")
class RecordedRuntimeClientIntegrationTest {
    @Test
    fun reopensTheExactLotusTraceInAFreshSdkHost() {
        val saved = recording()
        val run = loadRun(saved)
        val target = checkNotNull(run.build.target)
        val trace = loadOutput(saved, target, "trace")
        val observedAt = saved.required("sequence").toLong()
        val query =
            InspectionQuery(run, null, null, setOf("boundary", "process", "source"), observedAt, trace.receiptId)
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val build = BuildService(gradle, sdk)
                val runs = RunService(sdk)
                val artefacts = ArtefactService(value(sdk.bind(target)).artefacts)
                val launch = GameLaunchFlow(artefacts, build, runs)
                val client =
                    ExecutionClient(
                        build,
                        runs,
                        launch,
                        DebugAttachFlow(launch, DebuggerService(sdk)),
                        RuntimeInspectionService(sdk),
                    )
                val recorded = value(client.inspect(query))
                assertEquals("recorded", recorded.mode)
                assertEquals(observedAt, recorded.sequence)
                assertEquals(saved.required("observationRevision"), recorded.revision)
                assertEquals(run.build.identity, recorded.settings["buildDigest"])
                assertTrue(recorded.sources.any { it.nativeInputId.endsWith(".py") && it.generatedDigest != null })
                val bytes = Files.readAllBytes(Path.of(trace.uri))
                assertEquals(
                    trace.identity,
                    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                )
                val capture =
                    RuntimeCapture(
                        run,
                        trace,
                        null,
                        null,
                        checkNotNull(recorded.profile),
                        recorded.settings,
                        "trace",
                        observationSequence = observedAt,
                        observationRevision = recorded.revision,
                    )
                assertTrue(value(client.compareCaptures(capture, capture)).differences.isEmpty())
                val approval =
                    ActionGrant(target.workspace, "inspection.capture", true, target.graphFingerprint, "selected")
                val refused =
                    client
                        .capture(CaptureRequest(query, "trace", null, approval, recorded))
                        .events()
                        .use { it.toList().last().terminal }
                assertEquals("inspection.capture-selection", code(checkNotNull(refused)))
                val handoff = approval.copy(action = "inspection.open-native")
                assertEquals("sdk.unsupported", code(client.openNative(run, "frame-debugger", handoff)))
            }
        }
    }

    private fun recording(): Properties {
        val path = Path.of(checkNotNull(System.getenv("SARGA_LOTUS_RUNTIME_RECORDING")))
        return Properties().apply { Files.newBufferedReader(path).use { load(it) } }
    }

    private fun loadRun(saved: Properties): RunRef {
        val workspace = WorkspaceRef("lotus-recorded", URI.create(saved.required("workspaceUri")), 1)
        val graph = saved.required("graphRevision")
        val target =
            TargetRef(
                workspace,
                ":",
                "component-cup",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                graph,
                SourceDialect.KOTLIN,
            )
        val review =
            SdkRunReview(
                saved.required("hostSession"),
                saved.required("hostGeneration"),
                saved.required("sdkRevision"),
                graph,
                saved.required("planId"),
                saved.required("planRevision"),
                saved.required("buildFingerprint"),
            )
        val id = saved.required("runId")
        return RunRef(
            id,
            loadOutput(saved, target, "build"),
            saved.required("destinationId"),
            saved.required("roleId"),
            saved.required("processRef"),
            id,
            saved.required("runOperationId"),
            ":cup",
            review,
        )
    }

    private fun loadOutput(
        saved: Properties,
        target: TargetRef,
        key: String,
    ): ArtefactRef =
        ArtefactRef(
            URI.create(saved.required("$key.uri")),
            saved.required("$key.format"),
            saved.required("$key.digest"),
            target,
            saved.required("$key.operationId"),
            null,
            saved.required("$key.receiptId"),
        )

    private fun Properties.required(key: String) =
        checkNotNull(getProperty(key)) {
            "The runtime recording is missing $key."
        }

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
