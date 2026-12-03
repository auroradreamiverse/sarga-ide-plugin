package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Presents SDK observations and trace receipts using IntelliJ's normal runtime views. */
internal class IntellijRuntimeInspection(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    suspend fun show(
        run: RunRef,
        capture: Boolean,
    ) {
        requests.requireTrust()
        checkNotNull(run.sdkReview) { "Select a managed SDK run to inspect runtime checkpoints." }
        val target = checkNotNull(run.build.target)
        if (capture) capture(run, target) else chooseObservation(run, target)
    }

    private suspend fun chooseObservation(
        run: RunRef,
        target: TargetRef,
    ) {
        val modes = listOf("Live checkpoint", "Saved trace")
        when (requests.choose("Sarga Runtime Inspection", modes) { it }) {
            modes[0] -> inspect(run)
            modes[1] -> savedTrace(target)?.let { inspect(run, it) }
        }
    }

    private suspend fun savedTrace(target: TargetRef): String? {
        val query = ArtefactQuery(target, "sarga-runtime-trace", null, null)
        val results = requests.query<Page<ArtefactView>>(query, SargaWorkflowServer::artefacts)
        val traces = results.items.mapNotNull { it.ref.receiptId }
        check(traces.isNotEmpty()) { "No saved SDK runtime traces are available for this target." }
        return requests.choose("Saved Sarga Trace Receipt", traces) { it }
    }

    private suspend fun inspect(
        run: RunRef,
        receipt: String? = null,
    ) {
        val observation = requests.query<RuntimeObservation>(query(run, receipt), SargaWorkflowServer::inspect)
        views.show("Sarga runtime observation", wireJson.toJson(observation))
    }

    private suspend fun capture(
        run: RunRef,
        target: TargetRef,
    ) {
        val query = query(run)
        val reported = requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
        checkNotNull(reported.revision) { "The SDK did not return a checkpoint revision to review." }
        val grant =
            requests.review(
                target.workspace,
                "inspection.capture",
                target.graphFingerprint,
                "Save the SDK trace for ${run.role}, checkpoint ${reported.sequence}, on ${reported.profile}?",
            ) ?: return
        val request = CaptureRequest(query.copy(observedAt = reported.sequence), "trace", null, grant, reported)
        val output =
            requests.run<RuntimeCapture>(
                "Saving Sarga runtime trace",
                request,
                send = SargaWorkflowServer::capture,
            )
        val receipt = checkNotNull(output.artefact.receiptId) { "The SDK did not return a trace receipt." }
        inspect(run, receipt)
    }

    private fun query(
        run: RunRef,
        receipt: String? = null,
    ): InspectionQuery = InspectionQuery(run, null, null, setOf("boundary", "process", "source"), null, receipt)
}
