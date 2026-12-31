package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.execution.ui.ConsoleViewContentType
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/** Presents SDK observations and capture receipts using IntelliJ's normal runtime views. */
internal class IntellijRuntimeInspection(
    private val requests: IntellijRequests,
    private val views: IntellijEvidenceViews,
) {
    private val recent = ConcurrentHashMap<String, RuntimeCapture>()

    val gameplay =
        IntellijDebugEvidenceActions(
            read = { run, receipt -> currentDebugCheckpoint(requests, run, receipt) },
            capture = { run, observed, option ->
                requests.requireTrust()
                val current = currentDebugCheckpoint(requests, run, null)
                check(
                    current.revision == observed.revision && current.sequence == observed.sequence &&
                        option in current.captureOptions.orEmpty() &&
                        option.state == "supported" && option.prerequisites.isEmpty(),
                ) { "The runtime checkpoint changed. Review the current capture." }
                val target = checkNotNull(run.build.target)
                val query = query(run).copy(world = current.world, topics = inspectionTopics(run))
                capture(run, target, query, current, option, present = false)
            },
            open = { openCapture(it, exact = true) },
        )

    suspend fun contextual(
        action: String,
        workflow: IntellijWorkflowChoice,
    ) {
        val run = checkNotNull(workflow.run) { "Select the exact Sarga run role." }
        val observed = checkNotNull(workflow.runtime) { "Sarga did not report a runtime checkpoint for this role." }
        check(observed.run == run) { "The runtime checkpoint belongs to a different run." }
        val query =
            query(
                run,
            ).copy(world = observed.world, topics = inspectionTopics(run), observedAt = observed.sequence)
        when (action) {
            "run.inspect" -> {
                val selection = requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
                check(selection.run == run && selection.sequence == observed.sequence) {
                    "The selected runtime checkpoint changed. Open the current runtime action."
                }
                presentObservation(query, selection)
            }

            "run.capture" -> {
                requests.requireTrust()
                val target = checkNotNull(run.build.target)
                val option = workflow.capture
                if (option != null) {
                    check(
                        option.state == "supported" && option.prerequisites.isEmpty() &&
                            option in observed.captureOptions.orEmpty(),
                    ) {
                        "The selected runtime capture changed. Open the current capture action."
                    }
                }
                capture(run, target, query, observed, option)
            }
        }
    }

    suspend fun showLogs(workflow: IntellijWorkflowChoice) {
        val run = checkNotNull(workflow.run) { "Select the exact Sarga run role." }
        val target = checkNotNull(run.build.target)
        val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
        val current = requests.actionContext(IntellijActionSelection(subject, target.workspace))
        val result =
            current.actions
                .singleOrNull { it.id == "run.results" }
                ?.takeIf { it.diagnostic == null }
                ?.candidates
                ?.singleOrNull {
                    it.workflow?.run == run && it.diagnostic == null
                }?.workflow
                ?.runResults
        val console = views.console("Sarga logs · ${run.role} · ${run.destinationId}")
        if (result?.sharedLogs == true) {
            console.print(
                "Shared run logs · Sarga did not associate these logs with an individual role.\n",
                ConsoleViewContentType.SYSTEM_OUTPUT,
            )
        }
        val receipts = if (result?.sharedLogs == true) workflow.artefacts.orEmpty() else result?.logs.orEmpty()
        val live = if (result?.sharedLogs == true) workflow.logUris.orEmpty() else result?.liveLogs.orEmpty()
        if (receipts.isEmpty() && live.isEmpty()) {
            console.print(
                "Sarga reported no current logs for the selected run role.\n",
                ConsoleViewContentType.SYSTEM_OUTPUT,
            )
        }
        receipts.distinct().forEach { views.receipt(console, it) }
        live.distinct().filterNot { uri -> receipts.any { it.uri == uri } }.forEach { views.location(console, it) }
    }

    suspend fun showResults(
        run: RunRef,
        evidence: IntellijContextRunResults,
        scoped: IntellijScopedResults,
    ) {
        val target = checkNotNull(run.build.target) { "Select the target that owns this run role." }
        val operation = evidence.operationId?.takeIf { it == run.nativeOperationId }
        val notes = mutableListOf("Run · ${run.id} · ${run.role} · ${run.destinationId}")
        evidence.phase?.let { notes += "Status · ${it.name.lowercase()}" }
        val receipts = linkedMapOf<Pair<String, String>, ArtefactView>()

        fun retain(
            ref: ArtefactRef,
            view: ArtefactView? = null,
        ) {
            val id = ref.receiptId ?: return
            if (ref.target != target) return
            val key = id to ref.identity
            if (view == null) {
                receipts.putIfAbsent(
                    key,
                    ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList()),
                )
            } else {
                receipts[key] = view
            }
        }
        (evidence.outputs + evidence.logs).forEach { retain(it) }
        recent.values.filter { it.run == run }.forEach { retain(it.artefact) }
        if (operation == null) {
            notes += "Sarga did not report a separate native operation for this role."
        } else {
            notes += "SDK operation · $operation"
            val query = ArtefactQuery(target, null, null, null, operationId = operation)
            for (row in resultRows(notes) { readScopedArtefacts(requests, query) }) {
                val role = row.metadata["roleId"]
                if (row.ref.nativeOperationId == operation && (role == null || role == run.role)) retain(row.ref, row)
            }
        }
        if (run.nativeRunId != null && run.sdkReview != null) {
            for (row in resultRows(notes) { readSavedArtefacts(requests, target) }) {
                if (row.ref.format in formats &&
                    belongsToRole(row.metadata["runtimeCapture"], run)
                ) {
                    retain(row.ref, row)
                }
            }
        }
        if (evidence.sharedLogs) notes += "Sarga reported shared logs without a link to this role."
        val logs = evidence.liveLogs.distinct()
        notes += logs.map { "Live log · $it" }
        if (receipts.isEmpty() && logs.isEmpty()) notes += "Sarga returned no retained outputs or logs for this role."
        val openLogs: (suspend () -> Unit)? =
            if (logs.isEmpty()) {
                null
            } else {
                suspend {
                    val console = views.console("Sarga run logs · ${run.role}")
                    logs.forEach { views.location(console, it) }
                }
            }
        scoped.present("Sarga Run Results · ${run.role}", receipts.values.toList(), notes, openLogs)
    }

    private suspend fun resultRows(
        notes: MutableList<String>,
        read: suspend () -> List<ArtefactView>,
    ): List<ArtefactView> =
        try {
            read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            notes += error.message ?: "Sarga could not read retained run receipts."
            emptyList()
        }

    private fun belongsToRole(
        metadata: String?,
        run: RunRef,
    ): Boolean {
        val revision = run.sdkReview ?: return false
        if (metadata == null || run.nativeRunId == null) return false
        return runCatching {
            val observation = JsonParser.parseString(metadata).asJsonObject.getAsJsonObject("observation")
            val binding = observation?.getAsJsonObject("binding") ?: return false
            observation.get("ownerGeneration")?.asString == revision.hostGeneration &&
                binding.get("runId")?.asString == run.nativeRunId &&
                binding.get("roleId")?.asString == run.role &&
                binding.get("destinationId")?.asString == run.destinationId &&
                binding.get("buildFingerprint")?.asString ==
                (run.nativeBinding?.buildFingerprint ?: revision.buildFingerprint)
        }.getOrDefault(false)
    }

    private suspend fun openCapture(
        ref: ArtefactRef,
        exact: Boolean = false,
    ) {
        checkNotNull(ref.receiptId) { "The SDK did not return a capture receipt." }
        val capture =
            requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact).also {
                check(!exact || it.ref == ref) { "Sarga returned a different runtime evidence receipt." }
            }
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

    private suspend fun presentObservation(
        query: InspectionQuery,
        observation: RuntimeObservation,
    ) {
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
        query: InspectionQuery = query(run),
        observation: RuntimeObservation? = null,
        option: RuntimeCaptureOption? = null,
        present: Boolean = true,
    ): RuntimeCapture? {
        val reported = observation ?: requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
        val kinds = listOfNotNull(option?.id).ifEmpty { reported.captureKinds.orEmpty() }
        check(kinds.isNotEmpty()) { "The SDK reported no captures for this checkpoint." }
        val kind = kinds.singleOrNull() ?: requests.choose("Sarga Runtime Capture", kinds) { it }
        val selection =
            kind?.let {
                when {
                    option?.frame != null -> {
                        query.copy(observedAt = reported.sequence, captureFrame = option.frame) to
                            reported
                    }

                    present -> {
                        reviewFrame(query, reported, it)
                    }

                    else -> {
                        query.copy(observedAt = reported.sequence) to reported
                    }
                }
            }
        val (selected, reviewed) = selection ?: return null
        check(reviewed.run == run && reviewed.sequence == reported.sequence) {
            "The reviewed runtime checkpoint changed. Select the current capture."
        }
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
        return grant?.let {
            val request = CaptureRequest(selected, checkNotNull(kind), null, it, reviewed)
            val output =
                requests.run<RuntimeCapture>(
                    "Saving Sarga runtime evidence",
                    request,
                    send = SargaWorkflowServer::capture,
                )
            val receipt = checkNotNull(output.artefact.receiptId) { "The SDK did not return a capture receipt." }
            if (!present) {
                check(output.run == run && output.observationSequence == reviewed.sequence) {
                    "The SDK returned evidence for a different checkpoint or role."
                }
                recent[receipt] = output
                return@let output
            }
            recent[receipt] = output
            if (kind == "trace") {
                val saved = query(run, output.artefact).copy(topics = inspectionTopics(run))
                presentObservation(saved, requests.query(saved, SargaWorkflowServer::inspect))
            } else {
                openCapture(output.artefact)
            }
            output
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
        receipt: ArtefactRef? = null,
    ): InspectionQuery =
        InspectionQuery(
            run,
            null,
            null,
            basicTopics,
            null,
            receipt?.receiptId,
            recordedReceiptDigest = receipt?.identity,
        )

    private fun inspectionTopics(run: RunRef): Set<String> =
        if (run.nativeBinding?.worldId == null) basicTopics else gameTopics

    private companion object {
        const val TRACE_FORMAT = "sarga-runtime-trace"
        val formats = setOf(TRACE_FORMAT, "sarga-unreal-log", "sarga-unreal-insights", "sarga-unreal-frame")
        val basicTopics = setOf("boundary", "process", "source")
        val gameTopics = basicTopics + setOf("world", "entity", "visual", "gameplay", "replication")
    }
}

private suspend fun currentDebugCheckpoint(
    requests: IntellijRequests,
    run: RunRef,
    receipt: ArtefactRef?,
): RuntimeObservation {
    requests.requireTrust()
    val target = checkNotNull(run.build.target) { "Select the exact Sarga runtime role." }
    val observed =
        if (receipt == null) {
            val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
            val current = requests.actionContext(IntellijActionSelection(subject, target.workspace))
            val action = current.actions.singleOrNull { it.id == "run.inspect" }
            val candidate = action?.candidates?.singleOrNull { it.workflow?.run == run }
            (action?.diagnostic ?: candidate?.diagnostic)?.let { error(it.description()) }
            candidate?.workflow?.runtime
        } else {
            val topics = setOf("boundary", "process", "source", "world", "entity", "visual", "gameplay", "replication")
            val query =
                InspectionQuery(
                    run,
                    null,
                    null,
                    topics,
                    null,
                    receipt.receiptId,
                    recordedReceiptDigest = receipt.identity,
                )
            requests.query<RuntimeObservation>(query, SargaWorkflowServer::inspect)
        }
    check(observed != null && observed.run == run) {
        "Sarga did not report a runtime checkpoint for this exact role."
    }
    return observed
}
