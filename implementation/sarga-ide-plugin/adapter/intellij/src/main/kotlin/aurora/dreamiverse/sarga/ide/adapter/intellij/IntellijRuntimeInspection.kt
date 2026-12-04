package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import java.util.concurrent.ConcurrentHashMap

/** Presents SDK observations and capture receipts using IntelliJ's normal runtime views. */
internal class IntellijRuntimeInspection(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    private val recent = ConcurrentHashMap<String, RuntimeCapture>()

    suspend fun show(
        run: RunRef?,
        target: TargetRef,
        capture: Boolean,
    ) {
        requests.requireTrust()
        if (capture) {
            checkNotNull(run?.sdkReview) { "Select a managed SDK run to capture runtime evidence." }
            capture(run, target)
            return
        }
        val candidates =
            recent.values.filter { item ->
                val owner = item.run.build.target
                owner != null && owner.workspace.root == target.workspace.root &&
                    owner.module == target.module && owner.target == target.target
            }
        val pairs =
            candidates
                .groupBy(RuntimeCapture::kind)
                .values
                .filter { it.size > 1 }
                .flatten()
        val modes =
            buildList {
                if (run?.sdkReview != null) add("Live checkpoint")
                add("Saved evidence")
                if (pairs.isNotEmpty()) add("Compare recent captures")
            }
        when (requests.choose("Sarga Runtime Inspection", modes) { it }) {
            "Live checkpoint" -> run?.let { inspect(it) }
            "Saved evidence" -> savedCapture(target)?.let { openCapture(it) }
            "Compare recent captures" -> compare(pairs)
        }
    }

    private suspend fun compare(captures: List<RuntimeCapture>) {
        val before = requests.choose("First Runtime Capture", captures, ::captureLabel) ?: return
        val matching = captures.filter { it.kind == before.kind && it.artefact != before.artefact }
        val after = requests.choose("Second Runtime Capture", matching, ::captureLabel) ?: return
        val result =
            requests.query<ComparisonView>(
                mapOf("before" to before, "after" to after),
            ) { request -> (this as SargaRuntimeServer).compareCaptures(request) }
        views.show("Sarga runtime comparison", wireJson.toJson(result))
    }

    private fun captureLabel(capture: RuntimeCapture): String {
        val role = capture.run.nativeBinding?.roleId ?: capture.run.role
        return "${capture.kind} · $role · ${capture.artefact.receiptId}"
    }

    private suspend fun savedCapture(target: TargetRef): ArtefactRef? {
        val captures =
            readSavedArtefacts(requests, target)
                .filter { it.isAvailable() && it.ref.receiptId != null && it.ref.format in formats }
        check(captures.isNotEmpty()) { "No saved SDK runtime captures are available for this target." }
        val selected =
            requests.choose("Saved Sarga Runtime Receipt", captures) { capture ->
                "${capture.ref.format} · ${capture.ref.receiptId}"
            }
        return selected?.ref
    }

    private suspend fun openCapture(ref: ArtefactRef) {
        checkNotNull(ref.receiptId) { "The SDK did not return a capture receipt." }
        val capture = requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact)
        if (capture.ref.format == "sarga-unreal-insights" && offerInsights(capture.ref)) return
        if (capture.ref.format == "sarga-unreal-frame") {
            views.open(capture.ref.uri)
        } else {
            views.show("Sarga runtime evidence", capture.representation ?: wireJson.toJson(capture))
        }
    }

    private suspend fun offerInsights(ref: ArtefactRef): Boolean {
        val mode = requests.choose("Saved Insights Trace", listOf("Open in Unreal Insights", "View receipt")) { it }
        if (mode != "Open in Unreal Insights") return mode == null
        val target = checkNotNull(ref.target) { "The trace receipt does not identify a Sarga target." }
        val grant =
            requests.review(
                target.workspace,
                "inspection.open-native",
                ref.identity,
                "Open ${ref.receiptId} in Unreal Insights?\n${ref.identity}",
            )
        if (grant != null) {
            val locator =
                requests.query<String>(mapOf("selection" to ref, "grant" to grant)) { request ->
                    (this as SargaRuntimeServer).openSavedInsights(request)
                }
            views.show("Unreal Insights capture", locator)
        }
        return true
    }

    private suspend fun inspect(
        run: RunRef,
        receipt: String? = null,
    ) {
        val query =
            query(run, receipt).let {
                if (run.nativeBinding?.worldId != null) it.copy(topics = gameTopics) else it
            }
        val observation = requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
        views.show("Sarga runtime observation", wireJson.toJson(observation))
        val entities = observation.gameRecords.mapNotNull { it.entity }.distinct()
        if (entities.isNotEmpty()) {
            requests.choose("Inspect an Observed SDK Entity", entities) { it }?.let { entity ->
                val selection = query.copy(entity = entity, observedAt = observation.sequence)
                val inspected = requests.query<RuntimeObservation>(selection, SargaWorkflowServer::inspect)
                views.show("Sarga runtime entity", wireJson.toJson(inspected))
            }
        }
    }

    private suspend fun capture(
        run: RunRef,
        target: TargetRef,
    ) {
        val query = query(run)
        val reported = requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
        val kinds = reported.captureKinds
        check(kinds.isNotEmpty()) { "The SDK reported no captures for this checkpoint." }
        val kind = kinds.singleOrNull() ?: requests.choose("Sarga Runtime Capture", kinds) { it } ?: return
        val (selected, reviewed) = reviewFrame(query, reported, kind) ?: return
        checkNotNull(reviewed.revision) { "The SDK did not return a checkpoint revision to review." }
        val role = run.nativeBinding?.roleId ?: run.role
        val identity = listOfNotNull(role, reviewed.world, reviewed.profile).joinToString(" · ")
        val grant =
            requests.review(
                target.workspace,
                "inspection.capture",
                target.graphFingerprint,
                "Save $kind for $identity, checkpoint ${reviewed.sequence}?",
            )
        if (grant != null) {
            val request = CaptureRequest(selected, kind, null, grant, reviewed)
            val output =
                requests.run<RuntimeCapture>(
                    "Saving Sarga runtime evidence",
                    request,
                    send = SargaWorkflowServer::capture,
                )
            val receipt = checkNotNull(output.artefact.receiptId) { "The SDK did not return a capture receipt." }
            recent[receipt] = output
            if (kind == "trace") inspect(run, receipt) else openCapture(output.artefact)
        }
    }

    private suspend fun reviewFrame(
        query: InspectionQuery,
        observation: RuntimeObservation,
        kind: String,
    ): Pair<InspectionQuery, RuntimeObservation>? {
        val current = query.copy(observedAt = observation.sequence)
        if (kind != "unreal-frame") return current to observation
        return requests.text("Sarga Frame Index", "Leave empty to capture the current frame.", "")?.let { input ->
            if (input.isBlank()) return@let current to observation
            val frame = requireNotNull(input.toLongOrNull()?.takeIf { it >= 0 }) { "Enter a nonnegative frame index." }
            val selected = current.copy(captureFrame = frame)
            val reviewed = requests.query<RuntimeObservation>(selected, SargaWorkflowServer::inspect)
            check(kind in reviewed.captureKinds) {
                reviewed.captureOptions
                    .firstOrNull { it.id == kind }
                    ?.prerequisites
                    .orEmpty()
                    .joinToString("\n") { it.message }
                    .ifBlank { "The SDK cannot capture this frame." }
            }
            selected to reviewed
        }
    }

    private fun query(
        run: RunRef,
        receipt: String? = null,
    ): InspectionQuery = InspectionQuery(run, null, null, setOf("boundary", "process", "source"), null, receipt)

    private companion object {
        const val TRACE_FORMAT = "sarga-runtime-trace"
        val formats = setOf(TRACE_FORMAT, "sarga-unreal-log", "sarga-unreal-insights", "sarga-unreal-frame")
        val gameTopics = setOf("boundary", "process", "source", "world", "entity", "visual", "gameplay", "replication")
    }
}
