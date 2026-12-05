package aurora.dreamiverse.sarga.ide.service.execution.runtime.inspection

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path
import java.util.stream.Stream

class CaptureOperationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun deliversOnlyOutputsOwnedByTheReviewedCapture() {
        val request = request()
        val output = capture(request)
        val artefact = output.artefact
        val foreign =
            listOf(
                artefact.copy(target = null),
                artefact.copy(producer = "earlier-capture"),
                artefact.copy(uri = URI.create("frame.png")),
                artefact.copy(identity = ""),
            )
        val staged = event(snapshot = output, outputs = foreign + artefact)
        val done = event(terminal = Result.success(output), outputs = foreign + artefact)
        val native = RecordedCapture(listOf(staged, done))
        val operation = CaptureOperation(native, request)
        val accepted = operation.events().use { it.toList() }
        assertEquals(staged.copy(outputs = listOf(artefact)), accepted.first())
        assertEquals(done.copy(outputs = listOf(artefact)), accepted.last())
        assertEquals(Result.Success(Unit), operation.cancel())
        assertTrue(native.cancelled)
    }

    @Test
    fun declinesEvidenceFromAnotherOperationOrDifferentReviewedScope() {
        val request = request()
        val capture = capture(request)
        val invalids =
            listOf(
                capture.copy(profile = ""),
                capture.copy(run = request.query.run.copy(processId = "456")),
                capture.copy(kind = "trace"),
                capture.copy(world = "Lobby"),
                capture.copy(entity = "FillLight"),
                capture.copy(observationSequence = 10L),
                capture.copy(observationRevision = "old-review"),
                capture.copy(artefact = capture.artefact.copy(producer = "earlier-capture")),
            )
        for (invalid in invalids) {
            reject(request, event(terminal = Result.success(invalid)))
        }
        reject(request, event(terminal = Result.success(capture)).copy(operationId = "different-operation"))
        val unstaged = event(snapshot = invalids.last())
        val rejected =
            CaptureOperation(
                RecordedCapture(listOf(unstaged)),
                request,
            ).events().use { it.toList().single() }
        assertEquals(OperationPhase.FAILED, rejected.phase)
        assertNull(rejected.snapshot)
        assertNull(rejected.terminal)
        assertEquals("inspection.capture-mismatch", rejected.diagnostics.single().code)
    }

    @Test
    fun keepsProviderErrorsAndAcceptsCapturesWithoutAnExplicitScope() {
        val selected = request()
        val scope = selected.query.copy(world = null, entity = null, observedAt = null)
        val request = selected.copy(query = scope, reviewedObservation = null)
        val finished = event(terminal = Result.success(capture(selected)))
        val failure =
            event(terminal = inspectionFailure("RUNTIME_OBSERVATION_STALE", "The captured frame has expired."))
        val pending = event()
        for (result in listOf(finished, failure)) {
            val reported = listOf(pending, result)
            val checked = CaptureOperation(RecordedCapture(reported), request).events().use { it.toList() }
            assertEquals(reported, checked)
        }
    }

    @Test
    fun exposesOnlyObservationsFromTheSelectedProcessAndScope() {
        val request = request()
        val observation = checkNotNull(request.reviewedObservation)
        val invalids =
            listOf(
                observation.copy(run = observation.run.copy(processId = "456")),
                observation.copy(world = "Lobby"),
                observation.copy(entity = "FillLight"),
                observation.copy(mode = ""),
                observation.copy(sequence = -1L),
                observation.copy(sequence = observation.sequence + 1),
            )
        for (invalid in invalids) {
            val result = reviewObservation(request.query, invalid)
            val failure = assertInstanceOf(Result.Failure::class.java, result)
            assertEquals("inspection.observation-mismatch", failure.diagnostics.single().code)
        }
        val scope = request.query.copy(world = null, entity = null, observedAt = null)
        assertEquals(Result.Success(observation), reviewObservation(scope, observation))
        assertEquals(Result.Success(observation), reviewObservation(request.query, observation))
    }

    @Test
    fun requiresANativeHandoffLocationThatCanBeOpenedIndependently() {
        val nativeProject = root.resolve("Arena.uproject").toUri()
        assertEquals(Result.Success(nativeProject), reviewNativeLocation(nativeProject))
        val relative = reviewNativeLocation(URI.create("Arena.uproject"))
        val failure = assertInstanceOf(Result.Failure::class.java, relative)
        assertEquals("inspection.handoff", failure.diagnostics.single().code)
    }

    private fun reject(
        request: CaptureRequest,
        event: OperationEvent<RuntimeCapture>,
    ) {
        val operation = CaptureOperation(RecordedCapture(listOf(event)), request)
        val last = operation.events().use { it.toList().single() }
        assertEquals(operation.id, last.operationId)
        assertEquals(OperationPhase.FAILED, last.phase)
        assertTrue(last.outputs.isEmpty())
        val failure = assertInstanceOf(Result.Failure::class.java, last.terminal)
        assertEquals("inspection.capture-mismatch", failure.diagnostics.single().code)
    }

    private fun request(): CaptureRequest {
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        val target = TargetRef(workspace, ":game", "client", "sarga", "course-graph", SourceDialect.KOTLIN)
        val archive = ArtefactRef(root.resolve("Course.splan").toUri(), "splan", "course-build", target, "build", null)
        val run = RunRef("run", archive, "local-desktop", "client", "123")
        val scope = InspectionQuery(run, "Arena", "Camera", setOf("lighting"), 9L)
        val approval = ActionGrant(workspace, "inspection.capture", true, target.graphFingerprint, "approved")
        val observation =
            RuntimeObservation(run, "Arena", "live", 9L, emptyList(), entity = "Camera", revision = "review-9")
        return CaptureRequest(scope, "unreal-frame", null, approval, observation)
    }

    private fun capture(request: CaptureRequest): RuntimeCapture {
        val run = request.query.run
        val artifact =
            ArtefactRef(root.resolve("arena.png").toUri(), "png", "saved-frame", run.build.target, "capture", null)
        return RuntimeCapture(
            run,
            artifact,
            "Arena",
            48L,
            "preview",
            emptyMap(),
            "unreal-frame",
            "Arena",
            "Camera",
            9L,
            "review-9",
        )
    }

    private fun event(
        snapshot: RuntimeCapture? = null,
        terminal: Result<RuntimeCapture>? = null,
        outputs: List<ArtefactRef> = emptyList(),
    ): OperationEvent<RuntimeCapture> {
        val phase =
            when (terminal) {
                is Result.Success -> OperationPhase.COMPLETED
                is Result.Failure -> OperationPhase.FAILED
                null -> OperationPhase.RUNNING
            }
        val sequence = if (terminal == null) 1L else 2L
        return OperationEvent("capture", sequence, "frame", phase, null, outputs, emptyList(), terminal, snapshot)
    }

    private class RecordedCapture(
        private val history: List<OperationEvent<RuntimeCapture>>,
    ) : Operation<RuntimeCapture> {
        override val id = "capture"
        var cancelled = false
            private set

        override fun events(): Stream<OperationEvent<RuntimeCapture>> = history.stream()

        override fun cancel(): Result<Unit> {
            cancelled = true
            return Result.success(Unit)
        }
    }
}
