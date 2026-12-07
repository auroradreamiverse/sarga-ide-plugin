package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.net.URI
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijRetainedRuntimeReviewReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijRuntimeInspection(requests, project.service<IntellijEvidenceViews>())
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val build = ref("course-package", "unreal.game.archive")
    private val review =
        SdkRunReview("intellij-host", "host-generation-9", "sdk", "graph-r9", "course-native", "course-9", "build-def")
    private val binding = SdkRuntimeBinding("runtime-binding", "desktop-packaged", "client", "CourseWorld")
    private val run =
        RunRef(
            "client-run",
            build,
            "desktop-packaged",
            "client",
            "45",
            "role-client",
            "operation-9",
            ":course-play",
            review,
            binding,
        )
    private val evidence =
        IntellijContextRunResults(null, OperationPhase.COMPLETED, emptyList(), emptyList(), emptyList(), false)
    private val trace = ref("captured-trace", "sarga-unreal-insights")

    fun testReopenedCaptureRequiresMatchingOwnerGenerationRoleRunDestinationAndNativeFingerprint() =
        withEvidenceWindow { window ->
            val known = row(ref("current"), attributes = attribution())
            val cases =
                listOf(
                    row(ref("stale-generation"), attributes = attribution(generation = "previous-host")),
                    row(ref("previous-role"), attributes = attribution(role = "server")),
                    row(ref("prior-run"), attributes = attribution(nativeRun = "different-run")),
                    row(ref("other-destination"), attributes = attribution(destination = "emulator")),
                    row(ref("old-build"), attributes = attribution(fingerprint = "build-def")),
                    row(ref("unreported")),
                    row(ref("misformed"), attributes = "{invalid"),
                    row(ref("no-observation"), attributes = "{}"),
                    row(ref("no-binding"), attributes = """{"observation":{"ownerGeneration":"host-generation-9"}}"""),
                    row(ref("unretained").copy(receiptId = null), attributes = attribution()),
                    row(ref("wrong-format", "text/plain"), attributes = attribution()),
                    row(
                        ref("wrong-owner").copy(target = target.copy(module = ":inactive")),
                        attributes = attribution(),
                    ),
                )
            inventory(cases + known)
            interact { controls.showResults(run, evidence, project.service<IntellijScopedResults>()) }
            assertEquals(listOf(known.ref), displayed(window))
            assertTrue(evidenceText(window, "Sarga Run Results · client").contains("Status · completed"))
        }

    fun testReviewFingerprintIsUsedOnlyWhenTheSdkDidNotPublishANativeBinding() =
        withEvidenceWindow { window ->
            val fallback = row(ref("reviewed"), attributes = attribution(fingerprint = "build-def"))
            val foreign = row(ref("other"), attributes = attribution())
            inventory(listOf(foreign, fallback))
            interact {
                controls.showResults(
                    run.copy(nativeBinding = null),
                    evidence,
                    project.service<IntellijScopedResults>(),
                )
            }
            assertEquals(listOf(fallback.ref), displayed(window))
        }

    fun testOperationLookupRejectsForeignOperationRoleAndReceiptlessOutputs() =
        withEvidenceWindow { window ->
            val expected = row(ref("client-log").copy(nativeOperationId = "operation-9"), role = "client")
            val shared = row(ref("shared-log").copy(nativeOperationId = "operation-9"))
            val foreign =
                listOf(
                    row(ref("server-log").copy(nativeOperationId = "operation-9"), role = "server"),
                    row(ref("other-operation").copy(nativeOperationId = "operation-8"), role = "client"),
                    row(ref("unowned").copy(nativeOperationId = null), role = "client"),
                    row(ref("unrecorded").copy(nativeOperationId = "operation-9", receiptId = null), role = "client"),
                    row(
                        ref(
                            "other-workspace",
                        ).copy(nativeOperationId = "operation-9", target = target.copy(target = "other")),
                        role = "client",
                    ),
                )
            inventory(listOf(expected, shared) + foreign, "operation-9")
            inventory(emptyList())
            interact {
                controls.showResults(
                    run,
                    evidence.copy(operationId = "operation-9"),
                    project.service<IntellijScopedResults>(),
                )
            }
            assertEquals(setOf(expected.ref, shared.ref), displayed(window).toSet())
            assertTrue(evidenceText(window, "Sarga Run Results · client").contains("SDK operation · operation-9"))
        }

    fun testSavedCapturePickerUsesOnlyVerifiedSavedSdkFormatsAndCurrentReceipts() =
        withEvidenceWindow { window ->
            val current = row(trace)
            val others =
                listOf(
                    row(trace.copy(receiptId = null, identity = "unretained")),
                    row(ref("invalid", "text/plain")),
                    row(ref("stale")).copy(metadata = mapOf("availability" to "stale")),
                )
            inventory(others + current)
            chooseEvidence(trace)
            reopen(trace, current.copy(representation = "Course Worlds · render trace"))
            select("Saved Insights Trace") { options ->
                assertEquals(listOf("Open in Unreal Insights", "View receipt"), options)
                "View receipt"
            }
            interact { controls.show(null, target, capture = false) }
            assertEquals("Course Worlds · render trace", evidenceText(window, "Sarga runtime evidence"))
        }

    fun testDecliningSavedInsightsHandoffLeavesTheVerifiedTraceUnchanged() =
        withEvidenceWindow { window ->
            val current = row(trace)
            inventory(listOf(current))
            chooseEvidence(trace)
            reopen(trace, current)
            select("Saved Insights Trace") { it.first() }
            val old = window.contentManager.selectedContent
            val prompts = mutableListOf<String>()
            withReview({ note ->
                prompts += note
                Messages.NO
            }) {
                interact { controls.show(null, target, capture = false) }
            }
            assertSame(old, window.contentManager.selectedContent)
            assertEquals(listOf("Open captured-trace in Unreal Insights?\n${trace.identity}"), prompts)
        }

    fun testSavedTraceCancellationAndMissingOwnerCannotFallBackToAnotherApplicationOrResult() =
        withEvidenceWindow { window ->
            val original = window.contentManager.selectedContent
            inventory(listOf(row(trace)))
            chooseEvidence(trace)
            reopen(trace, row(trace))
            select("Saved Insights Trace", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
            interact { controls.show(null, target, capture = false) }
            assertSame(original, window.contentManager.selectedContent)
            val orphan = trace.copy(target = null)
            inventory(listOf(row(orphan)))
            chooseEvidence(orphan)
            reopen(orphan, row(orphan))
            select("Saved Insights Trace") { it.first() }
            val failure = interact { runCatching { controls.show(null, target, capture = false) }.exceptionOrNull() }
            assertEquals("The trace receipt does not identify a Sarga target.", failure?.message)
        }

    fun testCaptureMetadataWithoutAnOwnerGenerationCannotBeClaimedByTheCurrentRun() =
        rejectsMissingAttribution("ownerGeneration", observationField = true)

    fun testCaptureMetadataWithoutTheNativeRunIdCannotBeClaimedByItsMatchingRole() = rejectsMissingAttribution("runId")

    fun testCaptureMetadataWithoutTheRoleCannotAppearInASiblingRun() = rejectsMissingAttribution("roleId")

    fun testCaptureMetadataWithoutTheExactDestinationCannotBeReusedOnTheCurrentHost() =
        rejectsMissingAttribution("destinationId")

    fun testCaptureMetadataWithoutTheBuildFingerprintCannotBeReusedAfterARebuild() =
        rejectsMissingAttribution("buildFingerprint")

    fun testCancellingTheSavedCapturePickerPreservesTheCurrentEvidenceTab() =
        withEvidenceWindow { window ->
            inventory(listOf(row(trace)))
            val previous = window.contentManager.selectedContent
            select("Sarga Runtime Inspection") { it.single() }
            select("Saved Sarga Runtime Receipt", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("sarga-unreal-insights · captured-trace"), labels)
                labels.single()
            }
            interact { controls.show(null, target, capture = false) }
            assertSame(previous, window.contentManager.selectedContent)
        }

    private fun rejectsMissingAttribution(
        field: String,
        observationField: Boolean = false,
    ) = withEvidenceWindow { window ->
        val verified = row(ref("verified-current"), attributes = attribution())
        val beforeUpgrade =
            com.google.gson.JsonParser
                .parseString(attribution())
                .asJsonObject
        val observation = beforeUpgrade.getAsJsonObject("observation")
        val scope = if (observationField) observation else observation.getAsJsonObject("binding")
        scope.remove(field)
        val incomplete = row(ref("unscoped-retained"), attributes = beforeUpgrade.toString())
        inventory(listOf(incomplete, verified))
        interact { controls.showResults(run, evidence, project.service<IntellijScopedResults>()) }
        assertEquals(listOf(verified.ref), displayed(window))
    }

    private fun chooseEvidence(selected: ArtefactRef) {
        select("Sarga Runtime Inspection") { labels ->
            assertEquals(listOf("Saved evidence"), labels)
            labels.single()
        }
        select("Saved Sarga Runtime Receipt") { labels ->
            assertEquals(listOf("${selected.format} · ${selected.receiptId}"), labels)
            labels.single()
        }
    }

    private fun inventory(
        items: List<ArtefactView>,
        operation: String? = null,
    ) {
        nativeReply("artefacts", Page(items, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null, operationId = operation), decode<ArtefactQuery>(it))
        }
    }

    private fun reopen(
        expected: ArtefactRef,
        current: ArtefactView,
    ) {
        nativeReply("artefact", current) { assertEquals(expected, decode<ArtefactRef>(it)) }
    }

    private fun ref(
        id: String,
        format: String = "sarga-unreal-log",
    ): ArtefactRef = ArtefactRef(workspace.root.resolve("products/$id"), format, "digest-$id", target, null, null, id)

    private fun row(
        ref: ArtefactRef,
        attributes: String? = null,
        role: String? = null,
    ): ArtefactView =
        ArtefactView(
            ref,
            mapOf("availability" to "current") +
                listOfNotNull(attributes?.let { "runtimeCapture" to it }, role?.let { "roleId" to it }).toMap(),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )

    private fun attribution(
        generation: String = review.hostGeneration,
        nativeRun: String? = run.nativeRunId,
        role: String = run.role,
        destination: String = run.destinationId,
        fingerprint: String = binding.buildFingerprint,
    ): String =
        wireJson.toJson(
            mapOf(
                "observation" to
                    mapOf(
                        "ownerGeneration" to generation,
                        "binding" to
                            mapOf(
                                "runId" to nativeRun,
                                "roleId" to role,
                                "destinationId" to destination,
                                "buildFingerprint" to fingerprint,
                            ),
                    ),
            ),
        )

    private fun displayed(window: ToolWindow): List<ArtefactRef> {
        val content = checkNotNull(window.contentManager.selectedContent)
        val tree = checkNotNull(UIUtil.findComponentOfType(content.component, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root.depthFirstEnumeration().toList().mapNotNull { node ->
            ((node as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
        }
    }
}
