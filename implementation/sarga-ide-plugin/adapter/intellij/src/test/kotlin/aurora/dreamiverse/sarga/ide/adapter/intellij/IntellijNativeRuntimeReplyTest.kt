package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCaptureOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeGameRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijNativeRuntimeReplyTest : IntellijNativeReplyTestCase() {
    private val workspace = WorkspaceRef("course", URI("file:///retained-course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val build = ref("course-package", "unreal.game.archive")
    private val run =
        RunRef(
            "run-course",
            build,
            "desktop-packaged",
            "client",
            "54",
            "native-course",
            "operation-9",
            ":course-play",
            SdkRunReview("host", "generation-9", "installed", "course-r9", "plan-9", "review-9", build.identity),
            SdkRuntimeBinding(build.identity, "desktop-packaged", "client", "BeaconCourse"),
        )
    private val report =
        RuntimeObservation(
            run,
            "BeaconCourse",
            "live",
            42,
            emptyList(),
            revision = "checkpoint-42",
            profile = "desktop-editor",
        )
    private val trace =
        RuntimeCaptureOption("trace", "sarga-runtime-trace", "live", "supported", "trace-review", emptyList())
    private val inspection get() = IntellijRuntimeInspection(requests, project.service())
    private val evidence =
        IntellijContextRunResults(null, OperationPhase.COMPLETED, emptyList(), emptyList(), emptyList(), false)

    fun testContextualInspectionKeepsTheReviewedCheckpointAndChoosesOneObservedEntity() =
        withEvidenceWindow { window ->
            val observed =
                report.copy(
                    gameRecords =
                        listOf(
                            RuntimeGameRecord("entity", 4, "Beacon", mapOf("visible" to "true")),
                            RuntimeGameRecord("entity", 5, "Beacon", mapOf("collision" to "ready")),
                            RuntimeGameRecord("world", 6, null, mapOf("landscape" to "ready")),
                            RuntimeGameRecord("entity", 7, "Door", mapOf("animation" to "closed")),
                        ),
                )
            val selected =
                observed.copy(
                    entity = "Door",
                    gameRecords =
                        observed.gameRecords.filter {
                            it.entity ==
                                "Door"
                        },
                )
            nativeReply("inspect", observed) { body ->
                val request = decode<InspectionQuery>(body)
                assertEquals(run, request.run)
                assertEquals("BeaconCourse", request.world)
                assertEquals(42L, request.observedAt)
                assertEquals(
                    setOf("boundary", "process", "source", "world", "entity", "visual", "gameplay", "replication"),
                    request.topics,
                )
                assertNull(request.entity)
            }
            select("Inspect an Observed SDK Entity") { choices ->
                assertEquals(listOf("Beacon", "Door"), choices)
                "Door"
            }
            nativeReply("inspect", selected) { body ->
                val request = decode<InspectionQuery>(body)
                assertEquals("Door", request.entity)
                assertEquals(42L, request.observedAt)
                assertEquals(run, request.run)
            }
            interact { inspection.contextual("run.inspect", workflow(observation = observed)) }
            assertEquals(
                selected,
                decode<RuntimeObservation>(JsonParser.parseString(evidenceText(window, "Sarga runtime entity"))),
            )
        }

    fun testDeclinedEntitySelectionKeepsTheReadOnlyCheckpointVisible() =
        withEvidenceWindow { window ->
            val observed = report.copy(gameRecords = listOf(RuntimeGameRecord("entity", 0, "Door", emptyMap())))
            nativeReply("inspect", observed)
            select("Inspect an Observed SDK Entity", DialogWrapper.CANCEL_EXIT_CODE) { options -> options.single() }
            interact { inspection.contextual("run.inspect", workflow(observation = observed)) }
            assertEquals(wireJson.toJson(observed), evidenceText(window, "Sarga runtime observation"))
        }

    fun testAChangedReturnedCheckpointCannotOpenTheEntityPicker() =
        withEvidenceWindow { window ->
            nativeReply("inspect", report.copy(sequence = 43))
            val failure =
                interact { runCatching { inspection.contextual("run.inspect", workflow()) }.exceptionOrNull() }
            assertEquals("The selected runtime checkpoint changed. Open the current runtime action.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testAnObservationForACompanionRoleCannotReplaceTheSelectedCheckpoint() =
        withEvidenceWindow { window ->
            nativeReply("inspect", report.copy(run = run.copy(id = "paired-server", role = "server")))
            val failure =
                interact { runCatching { inspection.contextual("run.inspect", workflow()) }.exceptionOrNull() }
            assertEquals("The selected runtime checkpoint changed. Open the current runtime action.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testDirectInspectionWithoutANativeWorldRequestsOnlyProcessTopics() =
        withEvidenceWindow { window ->
            val local = run.copy(nativeBinding = null)
            val snapshot = report.copy(run = local, world = null, profile = "local-desktop")
            select("Sarga Runtime Inspection") { options ->
                assertEquals(listOf("Live checkpoint", "Saved evidence"), options)
                "Live checkpoint"
            }
            nativeReply("inspect", snapshot) { body ->
                val query = decode<InspectionQuery>(body)
                assertEquals(local, query.run)
                assertNull(query.world)
                assertNull(query.recordedReceiptId)
                assertEquals(setOf("boundary", "process", "source"), query.topics)
            }
            interact { inspection.show(local, target, capture = false) }
            assertEquals(wireJson.toJson(snapshot), evidenceText(window, "Sarga runtime observation"))
        }

    fun testCapturedTraceReopensTheExactDigestAndShowsItsSavedObservation() =
        withEvidenceWindow { window ->
            val service = inspection
            val observed = report.copy(captureKinds = listOf(trace.id), captureOptions = listOf(trace))
            val ref = ref("trace-42", trace.format)
            val archived = observed.copy(mode = "recorded", availability = "saved")
            acceptTrace(observed, ref, archived)
            withReview({ message ->
                assertEquals("Save trace for client · BeaconCourse · desktop-editor, checkpoint 42?", message)
                Messages.YES
            }) {
                interact { service.contextual("run.capture", workflow(observation = observed, option = trace)) }
            }
            assertEquals(wireJson.toJson(archived), evidenceText(window, "Sarga runtime observation"))
        }

    fun testCompareRecentCapturesKeepsBothReviewedReceiptsAndTheirResult() =
        withEvidenceWindow { window ->
            val service = inspection
            val first = report.copy(captureKinds = listOf(trace.id), captureOptions = listOf(trace))
            val second = first.copy(sequence = 44, revision = "checkpoint-44")
            val before = ref("trace-before", trace.format)
            val after = ref("trace-after", trace.format)
            val old = acceptTrace(first, before)
            val fresh = acceptTrace(second, after)
            withReview({ Messages.YES }) {
                interact { service.contextual("run.capture", workflow(observation = first, option = trace)) }
                interact { service.contextual("run.capture", workflow(observation = second, option = trace)) }
            }
            select("Sarga Runtime Inspection") { options -> options.single { it == "Compare recent captures" } }
            select("First Runtime Capture") { choices ->
                assertEquals(setOf("trace · client · trace-before", "trace · client · trace-after"), choices.toSet())
                "trace · client · trace-before"
            }
            select("Second Runtime Capture") { options ->
                options.single().also {
                    assertEquals("trace · client · trace-after", it)
                }
            }
            val result = ComparisonView(before, after, mapOf("capture" to "earlier → later"), emptyList())
            nativeReply("compareCaptures", result) { body ->
                assertEquals(old, decode<RuntimeCapture>(body.asJsonObject.get("before")))
                assertEquals(fresh, decode<RuntimeCapture>(body.asJsonObject.get("after")))
            }
            interact { service.show(run, target, capture = false) }
            assertEquals(wireJson.toJson(result), evidenceText(window, "Sarga runtime comparison"))
        }

    fun testDecliningTheSecondCaptureKeepsTheExistingObservation() =
        withEvidenceWindow { window ->
            val service = inspection
            val observed = report.copy(captureKinds = listOf(trace.id), captureOptions = listOf(trace))
            acceptTrace(observed, ref("trace-older", trace.format))
            acceptTrace(observed, ref("trace-newer", trace.format))
            withReview({ Messages.YES }) {
                interact { service.contextual("run.capture", workflow(observation = observed, option = trace)) }
                interact { service.contextual("run.capture", workflow(observation = observed, option = trace)) }
            }
            val previous = window.contentManager.selectedContent
            select("Sarga Runtime Inspection") { options -> options.single { it == "Compare recent captures" } }
            select("First Runtime Capture") { choices -> choices.single { it.endsWith("trace-newer") } }
            select("Second Runtime Capture", DialogWrapper.CANCEL_EXIT_CODE) { options -> options.single() }
            interact { service.show(run, target, capture = false) }
            assertSame(previous, window.contentManager.selectedContent)
        }

    fun testCapturedResultWithoutAReceiptCannotBecomeSavedEvidence() =
        withEvidenceWindow { window ->
            val observed = report.copy(captureKinds = listOf(trace.id), captureOptions = listOf(trace))
            val unverified = ref("trace-42", trace.format).copy(receiptId = null)
            val capture = RuntimeCapture(run, unverified, null, null, "desktop-editor", emptyMap(), trace.id)
            nativeReply("capture", capture)
            val problem =
                withReview({ Messages.YES }) {
                    interact {
                        runCatching {
                            inspection.contextual("run.capture", workflow(observation = observed, option = trace))
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The SDK did not return a capture receipt.", problem?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testUnavailableExplicitFrameUsesTheReportedPrerequisiteBeforeReview() {
        val frame =
            RuntimeCaptureOption("unreal-frame", "sarga-unreal-frame", "live", "supported", "frame-42", emptyList())
        val initial = report.copy(captureKinds = listOf(frame.id), captureOptions = listOf(frame))
        val denied = Diagnostic("FRAME_NOT_RETAINED", "error", "Frame 73 has been evicted.", null, null, null)
        nativeReply(
            "inspect",
            report.copy(captureOptions = listOf(frame.copy(prerequisites = listOf(denied)))),
        ) { body ->
            val selection = decode<InspectionQuery>(body)
            assertEquals(73L, selection.captureFrame)
            assertEquals(42L, selection.observedAt)
        }
        val input =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Leave empty to capture the current frame.", prompt)
                "73"
            }
        try {
            val failure =
                withReview({ error("Unavailable frame requested approval: $it") }) {
                    interact {
                        runCatching {
                            inspection.contextual(
                                "run.capture",
                                workflow(observation = initial),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals(denied.message, failure?.message)
        } finally {
            TestDialogManager.setTestInputDialog(input)
        }
    }

    fun testExplicitFrameRejectedWithoutAPrerequisiteUsesTheAdapterDiagnostic() {
        val initial = report.copy(captureKinds = listOf("unreal-frame"))
        nativeReply("inspect", report)
        val input = TestDialogManager.setTestInputDialog { "1" }
        try {
            val problem =
                withReview({ error("Unavailable frame requested approval: $it") }) {
                    interact {
                        runCatching {
                            inspection.contextual(
                                "run.capture",
                                workflow(observation = initial),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The SDK cannot capture this frame.", problem?.message)
        } finally {
            TestDialogManager.setTestInputDialog(input)
        }
    }

    fun testExplicitFrameReviewCannotAdvanceTheCheckpointBeforeApproval() {
        val initial = report.copy(captureKinds = listOf("unreal-frame"))
        nativeReply("inspect", initial.copy(sequence = 43))
        val input = TestDialogManager.setTestInputDialog { "1" }
        try {
            val problem =
                withReview({ error("Changed checkpoint requested approval: $it") }) {
                    interact {
                        runCatching {
                            inspection.contextual(
                                "run.capture",
                                workflow(observation = initial),
                            )
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The reviewed runtime checkpoint changed. Select the current capture.", problem?.message)
        } finally {
            TestDialogManager.setTestInputDialog(input)
        }
    }

    fun testSavedCapturePickerFiltersUnavailableUnverifiedAndUnrelatedReceipts() =
        withEvidenceWindow { window ->
            val expected = ref("exact-trace", trace.format)
            val view = row(expected, representation = "Retained BeaconCourse frame 42.")
            val inventory =
                listOf(
                    row(ref("unpublished-insights", "sarga-unreal-insights").copy(receiptId = null)),
                    row(ref("stale-trace", trace.format), mapOf("availability" to "superseded")),
                    row(ref("course-project", "sarga.unreal.project")),
                    view,
                )
            select("Sarga Runtime Inspection") { options -> options.single() }
            nativeReply("artefacts", Page(inventory, null, "capture-index")) { body ->
                assertEquals(target, decode<ArtefactQuery>(body).target)
            }
            select("Saved Sarga Runtime Receipt") { options ->
                options.single().also {
                    assertEquals("sarga-runtime-trace · exact-trace", it)
                }
            }
            nativeReply("artefact", view) { body -> assertEquals(expected, decode<ArtefactRef>(body)) }
            interact { inspection.show(null, target, capture = false) }
            assertEquals(view.representation, evidenceText(window, "Sarga runtime evidence"))
        }

    fun testSavedInsightsCanBeReadAsAReceiptWithoutOpeningTheNativeTool() =
        withEvidenceWindow { window ->
            val saved = row(ref("insights-42", "sarga-unreal-insights"))
            selectSaved(saved)
            select("Saved Insights Trace") { options ->
                assertEquals(listOf("Open in Unreal Insights", "View receipt"), options)
                "View receipt"
            }
            interact { inspection.show(null, target, capture = false) }
            assertEquals(wireJson.toJson(saved), evidenceText(window, "Sarga runtime evidence"))
        }

    fun testSavedInsightsHandoffReviewKeepsItsDigestAndCanBeDeclined() =
        withEvidenceWindow { window ->
            val saved = row(ref("insights-42", "sarga-unreal-insights"))
            selectSaved(saved)
            select("Saved Insights Trace") { options -> options.first() }
            val previous = window.contentManager.selectedContent
            withReview({ prompt ->
                assertEquals("Open insights-42 in Unreal Insights?\n${saved.ref.identity}", prompt)
                Messages.NO
            }) {
                interact { inspection.show(null, target, capture = false) }
            }
            assertSame(previous, window.contentManager.selectedContent)
        }

    fun testApprovedInsightsHandoffPassesOnlyItsReviewedReceiptToTheSdk() =
        withEvidenceWindow { window ->
            val saved = row(ref("insights-42", "sarga-unreal-insights"))
            val endpoint = "sarga://runtime/insights/insights-42"
            selectSaved(saved)
            select("Saved Insights Trace") { options -> options.first() }
            nativeReply("openSavedInsights", endpoint) { body ->
                val handoff = decode<Confirmed<ArtefactRef>>(body)
                assertEquals(saved.ref, handoff.selection)
                assertEquals("inspection.open-native", handoff.grant.action)
                assertEquals(saved.ref.identity, handoff.grant.selectionFingerprint)
            }
            withReview({ Messages.YES }) { interact { inspection.show(null, target, capture = false) } }
            assertEquals(endpoint, evidenceText(window, "Unreal Insights capture"))
        }

    fun testSavedRuntimeFrameRemovedAfterSelectionReportsTheMissingExactFile() {
        val path = Files.createTempFile("sarga-retained-runtime-frame-", ".png").toRealPath()
        val editors = FileEditorManager.getInstance(project)
        try {
            val image = BufferedImage(12, 8, BufferedImage.TYPE_INT_ARGB)
            assertTrue(ImageIO.write(image, "png", path.toFile()))
            val saved =
                row(
                    ref(
                        "frame-42",
                        "sarga-unreal-frame",
                    ).copy(uri = path.toUri(), identity = storyboardFileDigest(path)),
                )
            assertNotNull(VfsUtil.findFile(path, true))
            val before = editors.openFiles.toList()
            select("Sarga Runtime Inspection") { options -> options.single() }
            nativeReply("artefacts", Page(listOf(saved), null, "saved-runtime-captures"))
            select("Saved Sarga Runtime Receipt") { options -> options.single() }
            nativeReply("artefact", saved) { body ->
                assertEquals(saved.ref, decode<ArtefactRef>(body))
                Files.delete(path)
            }
            val failure = interact { runCatching { inspection.show(null, target, capture = false) }.exceptionOrNull() }
            assertEquals("The selected Sarga output is no longer available.", failure?.message)
            assertEquals(before, editors.openFiles.toList())
        } finally {
            Files.deleteIfExists(path)
        }
    }

    fun testRoleResultsFilterRuntimeCaptureMetadataByEveryReviewedBinding() =
        withEvidenceWindow { window ->
            val exact = captureRow("exact")
            val unbound =
                listOf(
                    captureRow("stale-host", generation = "old-generation"),
                    captureRow("other-process", runId = "different-run"),
                    captureRow("server", role = "server"),
                    captureRow("other-device", destination = "desktop-editor"),
                    captureRow("rebuilt", digest = "replaced-build"),
                    row(ref("missing-metadata", trace.format)),
                    row(ref("broken-json", trace.format), mapOf("runtimeCapture" to "{")),
                    row(ref("missing-binding", trace.format), mapOf("runtimeCapture" to """{"observation":{}}""")),
                )
            nativeReply("artefacts", Page(unbound + exact, null, "trace-receipts")) { payload ->
                val query = decode<ArtefactQuery>(payload)
                assertEquals(target, query.target)
                assertNull(query.operationId)
            }
            interact { inspection.showResults(run, evidence, project.service()) }
            assertEquals(listOf(exact.ref), visibleReceipts(window))
            assertTrue(evidenceText(window, "Sarga Run Results · client").contains(exact.ref.identity))
        }

    fun testRoleResultsFallBackToTheSdkReviewBuildWhenTheRuntimeBindingIsAbsent() =
        withEvidenceWindow { window ->
            val exact = captureRow("exact")
            nativeReply(
                "artefacts",
                Page(listOf(captureRow("wrong", digest = "discarded-digest"), exact), null, "trace-receipts"),
            )
            interact { inspection.showResults(run.copy(nativeBinding = null), evidence, project.service()) }
            assertEquals(listOf(exact.ref), visibleReceipts(window))
        }

    fun testNativeOperationResultsKeepUnscopedLogsAndExcludeOtherRolesAndOperations() =
        withEvidenceWindow { window ->
            val log = row(ref("native-log", "log").copy(nativeOperationId = "operation-9"))
            val client =
                row(
                    ref("client-log", "log").copy(nativeOperationId = "operation-9"),
                    mapOf("roleId" to "client"),
                )
            val shared = row(ref("foreign-operation", "log").copy(nativeOperationId = "operation-1"))
            val server = row(ref("server", "log").copy(nativeOperationId = "operation-9"), mapOf("roleId" to "server"))
            nativeReply("artefacts", Page(listOf(server, shared, log, client), null, "operation-evidence")) { payload ->
                assertEquals("operation-9", decode<ArtefactQuery>(payload).operationId)
            }
            interact {
                inspection.showResults(
                    run.copy(sdkReview = null),
                    evidence.copy(operationId = "operation-9"),
                    project.service(),
                )
            }
            assertEquals(setOf(log.ref, client.ref), visibleReceipts(window).toSet())
        }

    fun testRoleLogViewShowsSharedEvidenceOnceAfterRecheckingTheCurrentRole() {
        val log = ref("shared-console", "log")
        val external = URI("sarga://provider/shared-console")
        val native = workflow().copy(runResults = evidence.copy(sharedLogs = true))
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        nativeReply("actionContext", runContext(native)) { body ->
            assertEquals(run, decode<IntellijActionSelection>(body).subject.workflow?.run)
        }
        interact {
            inspection.showLogs(
                workflow().copy(artefacts = listOf(log, log), logUris = listOf(log.uri, external, external)),
            )
        }
        val console = consoles.single()
        assertEquals("Sarga logs · client · desktop-packaged", console.displayName)
        val view = console.executionConsole as ConsoleViewImpl
        view.flushDeferredText()
        val lines = checkNotNull(view.editor).document.text.lines()
        assertTrue(lines.contains("Shared run logs · Sarga did not associate these logs with an individual role."))
        assertEquals(1, lines.count { it.endsWith(log.uri.toString()) })
        assertEquals(1, lines.count { it == external.toString() })
    }

    fun testRoleLogViewUsesTheRefreshedRoleLogsAndDiscardsOldCandidateEvidence() {
        val exact = ref("current-client-log", "log")
        val previous = ref("former-client-log", "log")
        val current = workflow().copy(runResults = evidence.copy(logs = listOf(exact), liveLogs = listOf(exact.uri)))
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        nativeReply("actionContext", runContext(current))
        interact { inspection.showLogs(workflow().copy(artefacts = listOf(previous), logUris = listOf(previous.uri))) }
        val view = consoles.single().executionConsole as ConsoleViewImpl
        view.flushDeferredText()
        val lines = checkNotNull(view.editor).document.text.lines()
        assertEquals(1, lines.count { it.endsWith(exact.uri.toString()) })
        assertFalse(lines.any { it.contains(previous.uri.toString()) || it.startsWith("Shared run logs") })
    }

    private fun acceptTrace(
        observation: RuntimeObservation,
        ref: ArtefactRef,
        saved: RuntimeObservation = observation.copy(mode = "recorded"),
    ): RuntimeCapture {
        val capture = RuntimeCapture(run, ref, null, null, "desktop-editor", emptyMap(), "trace", "BeaconCourse")
        nativeReply("capture", capture) { body ->
            val request = decode<WorkflowInput<CaptureRequest>>(body).input
            assertEquals("trace", request.kind)
            assertEquals(observation, request.reviewedObservation)
            assertEquals(observation.sequence, request.query.observedAt)
            assertEquals(target.graphFingerprint, request.grant.selectionFingerprint)
        }
        nativeReply("inspect", saved) { body ->
            val request = decode<InspectionQuery>(body)
            assertEquals(ref.receiptId, request.recordedReceiptId)
            assertEquals(ref.identity, request.recordedReceiptDigest)
            assertEquals(run, request.run)
        }
        return capture
    }

    private fun selectSaved(view: ArtefactView) {
        select("Sarga Runtime Inspection") { options -> options.single() }
        nativeReply("artefacts", Page(listOf(view), null, "saved-runtime-captures"))
        select("Saved Sarga Runtime Receipt") { options -> options.single() }
        nativeReply("artefact", view) { body -> assertEquals(view.ref, decode<ArtefactRef>(body)) }
    }

    private fun captureRow(
        id: String,
        generation: String = "generation-9",
        runId: String = "native-course",
        role: String = "client",
        destination: String = "desktop-packaged",
        digest: String = build.identity,
    ): ArtefactView {
        val binding =
            mapOf(
                "runId" to runId,
                "roleId" to role,
                "destinationId" to destination,
                "buildFingerprint" to digest,
            )
        val observation = mapOf("ownerGeneration" to generation, "binding" to binding)
        return row(
            ref(id, trace.format),
            mapOf("runtimeCapture" to wireJson.toJson(mapOf("observation" to observation))),
        )
    }

    private fun visibleReceipts(window: ToolWindow): List<ArtefactRef> {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root.depthFirstEnumeration().toList().mapNotNull {
            ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
        }
    }

    private fun runContext(selected: IntellijWorkflowChoice) =
        IntellijActionContext(
            IntellijActionScope(workspace, null, null, target.module, target),
            listOf(
                IntellijContextualAction(
                    "run.results",
                    "View Run Results",
                    listOf(
                        IntellijActionCandidate(
                            "client",
                            target,
                            null,
                            null,
                            null,
                            null,
                            "client",
                            false,
                            null,
                            null,
                            null,
                            selected,
                            null,
                        ),
                    ),
                    null,
                ),
            ),
        )

    private fun workflow(
        observation: RuntimeObservation = report,
        option: RuntimeCaptureOption? = null,
    ) = IntellijWorkflowChoice(
        null,
        null,
        null,
        null,
        null,
        null,
        run,
        null,
        null,
        null,
        emptyList(),
        emptyList(),
        observation,
        option,
        null,
        null,
    )

    private fun ref(
        id: String,
        format: String,
    ) = ArtefactRef(workspace.root.resolve("receipts/$id"), format, "$id-digest", target, "course", null, id)

    private fun row(
        ref: ArtefactRef,
        metadata: Map<String, String> = emptyMap(),
        representation: String? = null,
    ) = ArtefactView(ref, metadata, emptyList(), emptyList(), representation, false, emptyList())
}
