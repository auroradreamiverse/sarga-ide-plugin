package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijRecentCaptureReplyTest : IntellijNativeReplyTestCase() {
    private val controls by lazy { IntellijRuntimeInspection(requests, project.service<IntellijEvidenceViews>()) }
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val run =
        RunRef(
            "play-course",
            artefact(target, "package-9", "unreal.game.archive"),
            "desktop-packaged",
            "client",
            "54",
            sdkReview = SdkRunReview("host", "generation", "sdk", "graph-r9", "runtime", "course-9", "build-def"),
            nativeBinding = SdkRuntimeBinding("runtime-binding", "desktop-packaged", "client", "BeaconCourse"),
        )
    private val gameTopics =
        setOf("boundary", "source", "process", "world", "entity", "visual", "gameplay", "replication")

    fun testCompareRecentCapturesUsesExactTwoDifferentReceiptsFromTheSameKindAndTarget() =
        withEvidenceWindow { window ->
            val before = retain(run, "server-start", 12)
            val after = retain(run, "server-ready", 15)
            retain(run, "startup-trace", 16, kind = "trace")
            val sibling = target.copy(module = ":other")
            val siblingRun = run.copy(id = "sibling", build = run.build.copy(target = sibling))
            retain(siblingRun, "other-module-start", 20)
            retain(siblingRun, "other-module-ready", 21)
            compareMode(run)
            select("First Runtime Capture") { labels ->
                assertEquals(setOf(label(before), label(after)), labels.toSet())
                label(before)
            }
            select("Second Runtime Capture") { labels ->
                assertEquals(listOf(label(after)), labels)
                labels.single()
            }
            val result = ComparisonView(before.artefact, after.artefact, mapOf("state" to "world ready"), emptyList())
            nativeReply("compareCaptures", result) { payload ->
                val selection = payload.asJsonObject
                assertEquals(before, decode<RuntimeCapture>(selection.get("before")))
                assertEquals(after, decode<RuntimeCapture>(selection.get("after")))
            }
            interact { controls.show(run, target, capture = false) }
            val displayed = evidenceText(window, "Sarga runtime comparison")
            assertEquals(
                result,
                decode<ComparisonView>(
                    com.google.gson.JsonParser
                        .parseString(displayed),
                ),
            )
        }

    fun testComparePickerCancelsAtEitherReceiptAndKeepsTheLastRenderedCapture() =
        withEvidenceWindow { window ->
            val before = retain(run, "before", 12)
            val after = retain(run, "after", 15)
            for (cancelFirst in listOf(true, false)) {
                compareMode(null)
                select(
                    "First Runtime Capture",
                    exit = if (cancelFirst) DialogWrapper.CANCEL_EXIT_CODE else DialogWrapper.OK_EXIT_CODE,
                ) { label(before) }
                if (!cancelFirst) {
                    select("Second Runtime Capture", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                        assertEquals(listOf(label(after)), labels)
                        labels.single()
                    }
                }
                interact { controls.show(null, target, capture = false) }
                assertEquals("Captured after", evidenceText(window, "Sarga runtime evidence"))
            }
        }

    fun testComparisonIsAbsentForDifferentKindsOrASelectionFromAnotherWorkspaceOrTarget() =
        withEvidenceWindow {
            retain(run, "log-9", 12)
            retain(run, "trace-9", 15, kind = "trace")
            for (scope in listOf(
                target.copy(workspace = workspace.copy(root = URI("file:///other/"))),
                target.copy(module = ":server"),
                target.copy(target = "preview"),
                target,
            )) {
                select("Sarga Runtime Inspection", exit = DialogWrapper.CANCEL_EXIT_CODE) { choices ->
                    assertEquals(listOf("Saved evidence"), choices)
                    choices.single()
                }
                interact { controls.show(null, scope, capture = false) }
            }
        }

    private fun compareMode(active: RunRef?) {
        select("Sarga Runtime Inspection") { modes ->
            assertEquals(
                listOfNotNull("Live checkpoint".takeIf { active != null }, "Saved evidence", "Compare recent captures"),
                modes,
            )
            "Compare recent captures"
        }
    }

    private fun retain(
        owner: RunRef,
        id: String,
        sequence: Long,
        kind: String = "unreal-log",
    ): RuntimeCapture {
        val observed = checkpoint(owner, sequence, kind)
        val format = if (kind == "trace") "sarga-runtime-trace" else "sarga-unreal-log"
        val ref = artefact(checkNotNull(owner.build.target), id, format)
        val capture =
            RuntimeCapture(
                owner,
                ref,
                observed.world,
                null,
                "desktop-packaged",
                emptyMap(),
                kind,
                world = observed.world,
                observationSequence = observed.sequence,
                observationRevision = observed.revision,
            )
        nativeReply("capture", capture) {
            val request = decode<WorkflowInput<CaptureRequest>>(it).input
            assertEquals(observed, request.reviewedObservation)
            assertEquals(kind, request.kind)
            assertEquals(owner, request.query.run)
            assertEquals(sequence, request.query.observedAt)
            assertEquals(observed.world, request.query.world)
            assertEquals(gameTopics, request.query.topics)
        }
        if (kind == "trace") {
            val reopened = observed.copy(mode = "recorded")
            nativeReply("inspect", reopened) {
                val query = decode<InspectionQuery>(it)
                assertEquals(owner, query.run)
                assertEquals(ref.receiptId, query.recordedReceiptId)
                assertEquals(ref.identity, query.recordedReceiptDigest)
            }
        } else {
            val row = ArtefactView(ref, emptyMap(), emptyList(), emptyList(), "Captured $id", false, emptyList())
            nativeReply("artefact", row) { assertEquals(ref, decode<ArtefactRef>(it)) }
        }
        withReview({ message ->
            assertEquals("Save $kind for client · BeaconCourse · desktop-packaged, checkpoint $sequence?", message)
            Messages.YES
        }) { interact { controls.contextual("run.capture", choice(owner, observed)) } }
        return capture
    }

    private fun checkpoint(
        owner: RunRef,
        sequence: Long,
        kind: String,
    ) = RuntimeObservation(
        owner,
        "BeaconCourse",
        "live",
        sequence,
        emptyList(),
        revision = "checkpoint-$sequence",
        profile = "desktop-packaged",
        captureKinds = listOf(kind),
    )

    private fun choice(
        owner: RunRef,
        observation: RuntimeObservation,
    ): IntellijWorkflowChoice =
        decode(
            wireJson.toJsonTree(
                mapOf(
                    "run" to owner,
                    "runtime" to observation,
                    "artefacts" to emptyList<ArtefactRef>(),
                    "logUris" to emptyList<URI>(),
                ),
            ),
        )

    private fun artefact(
        owner: TargetRef,
        id: String,
        format: String,
    ) = ArtefactRef(owner.workspace.root.resolve("$id.evidence"), format, "digest-$id", owner, id, null, receiptId = id)

    private fun label(capture: RuntimeCapture) = "${capture.kind} · client · ${capture.artefact.receiptId}"
}
