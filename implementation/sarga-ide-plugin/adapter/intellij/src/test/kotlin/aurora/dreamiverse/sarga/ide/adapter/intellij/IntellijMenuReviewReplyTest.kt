package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import java.net.URI

internal class IntellijMenuReviewReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijMenuContext>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val tablet = target.copy(target = "tablet")
    private val scope = IntellijActionScope(workspace, workspace.root.resolve("products/"), null, target.module, target)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val model =
        ProjectSnapshot(
            workspace,
            target.dialect,
            (listOf(target, tablet)).map {
                TargetModel(it, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
            },
            target,
            emptyList(),
        )
    private val node = IntellijInventoryNode("Course", model, target = target)
    private val anchor = IntellijActionAnchor(null, node, workspace)
    private val exact = candidate(target)
    private val other = candidate(tablet)
    private val action = IntellijContextualAction("results.project", "Sarga Results", listOf(exact, other), null)
    private val pending = Diagnostic("NOT_READY", "error", "Publish the sdk result first.", null, null, null)
    private val replaced = Diagnostic("TARGET_REPLACED", "error", "Select the existing target.", null, null, null)

    fun testMultiTargetMenuReresolvesAndDispatchesTheChosenExactCandidateOnly() =
        withEvidenceWindow { window ->
            answer(scope, listOf(action))
            answer(scope, listOf(action.copy(candidates = listOf(other, exact))))
            nativeReply("artefacts", Page<ArtefactView>(emptyList(), null, "results-r9")) {
                assertEquals(ArtefactQuery(tablet, null, null, null), decode<ArtefactQuery>(it))
            }
            pick(other)
            interact { controls.invoke(anchor, action.id) }
            assertTrue(
                evidenceText(
                    window,
                    "Results for :course · tablet",
                ).contains("Sarga returned no results for this selection."),
            )
        }

    fun testMenuCancellationAndSelectedBlockedCandidateNeverRequeryOrDispatch() {
        answer(scope, listOf(action))
        select(action.label, DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(action.candidates.map(IntellijActionCandidate::menuLabel), labels)
            labels.last()
        }
        interact { controls.invoke(anchor, action.id) }
        val blocked = other.copy(diagnostic = pending)
        val offered = action.copy(candidates = listOf(exact, blocked))
        answer(scope, listOf(offered))
        pick(blocked, offered)
        assertEquals(pending.description(), failure())
    }

    fun testUnavailableMenuCombinesDistinctCandidateReasonsAndPrioritizesItsOwnSdkDiagnostic() {
        val whole =
            action.copy(
                diagnostic = replaced,
                candidates = listOf(exact.copy(diagnostic = pending), other.copy(diagnostic = pending)),
            )
        answer(scope, listOf(whole))
        assertEquals(replaced.description(), failure())
        val choices =
            whole.copy(
                diagnostic = null,
                candidates =
                    listOf(
                        exact.copy(diagnostic = pending),
                        other.copy(diagnostic = replaced),
                        exact.copy(diagnostic = pending),
                    ),
            )
        answer(scope, listOf(choices))
        assertEquals("${pending.description()}\n${replaced.description()}", failure())
    }

    fun testMenuRecheckRejectsRemovedOrDuplicatedActionsBeforeUsingAnOldChoice() {
        val states =
            listOf(
                emptyList(),
                listOf(action, action),
                listOf(action.copy(id = "storyboard.gallery")),
            )
        for (offered in states) {
            answer(scope, listOf(action))
            answer(scope, offered)
            pick(exact)
            assertEquals("The selected Sarga action is no longer available.", failure())
        }
        for (offered in states) {
            answer(scope, offered)
            assertEquals("The selected Sarga action is no longer available.", failure())
        }
    }

    fun testMenuRecheckRejectsChangedScopeOrCandidateBeforeDispatch() {
        val differentScopes =
            listOf(
                scope.copy(workspace = workspace.copy(revision = 10)),
                scope.copy(resource = workspace.root.resolve("another/assets/")),
                scope.copy(module = ":other"),
                scope.copy(preferredTarget = tablet),
            )
        for (changed in differentScopes) {
            answer(scope, listOf(action))
            answer(changed, listOf(action))
            pick(exact)
            assertEquals("The Sarga selection changed. Open the menu again.", failure())
        }
        for (candidates in listOf(
            emptyList(),
            listOf(other),
            listOf(exact, exact),
            listOf(exact.copy(label = "Changed label"), other),
            listOf(exact.copy(target = target.copy(graphFingerprint = "graph-r10")), other),
        )) {
            answer(scope, listOf(action))
            answer(scope, listOf(action.copy(candidates = candidates)))
            pick(exact)
            assertEquals("The Sarga selection changed. Open the menu again.", failure())
        }
    }

    fun testFreshMenuReportsTheCurrentWholeActionAndExactCandidateDiagnostics() {
        val diagnosticCases =
            listOf(
                action.copy(diagnostic = replaced),
                action.copy(candidates = listOf(exact.copy(diagnostic = replaced), other)),
                action.copy(candidates = listOf(exact.copy(diagnostic = replaced), other.copy(diagnostic = replaced))),
            )
        for (fresh in diagnosticCases) {
            answer(scope, listOf(action))
            answer(scope, listOf(fresh))
            pick(exact)
            assertEquals(replaced.description(), failure())
        }
    }

    fun testExplicitTargetAtWorkspaceRootDoesNotUseTheWholeProjectResultsShortcut() {
        val root = scope.copy(resource = workspace.root)
        answer(root, listOf(action.copy(candidates = listOf(exact), diagnostic = pending)))
        assertEquals(pending.description(), failure())
    }

    fun testUnboundAnchorDoesNotReadTheSdkOrInferTheCurrentProject() {
        val missing = IntellijActionAnchor(null, null, workspace)
        assertEquals(
            "The Sarga selection changed. Open the menu again.",
            interact { runCatching { controls.invoke(missing, action.id) }.exceptionOrNull()?.message },
        )
    }

    fun testAdapterRoutesOnlyImplementedContextActionsAndRequiresTheirEvidence() {
        val targetRequired = listOf("build.target", "game.run", "run.stop", "operation.cancel")
        val evidenceRequired =
            listOf(
                "pipeline.open-definition" to "Select the current Sarga workflow.",
                "asset.reimport" to "Select the current Sarga workflow.",
                "pipeline.results" to "Select the registered Sarga pipeline.",
                "run.results" to "Select the exact Sarga run role.",
                "run.inspect" to "Select the exact Sarga runtime action.",
                "run.capture" to "Select the exact Sarga runtime action.",
                "test.run-suite" to "Select the exact Sarga test action.",
                "storyboard.open" to "Select the exact SDK storyboard or shot.",
                "results.inspect" to "Select the exact Sarga result.",
            )
        for ((id, note) in targetRequired.map {
            it to "Choose the current Sarga execution action."
        } + evidenceRequired) {
            assertTrue(id, SargaWorkflowAction.supportsContextual(id))
            val failure =
                interact {
                    runCatching {
                        SargaWorkflowAction.dispatchContextual(
                            project,
                            anchor,
                            id,
                            scope,
                            null,
                        )
                    }.exceptionOrNull()?.message
                }
            assertEquals(id, note, failure)
        }
        for (unknown in listOf("", "game.preview-platform", "project.release", "test.deploy", "sarga.run.raw")) {
            assertFalse(unknown, SargaWorkflowAction.supportsContextual(unknown))
        }
    }

    private fun answer(
        scope: IntellijActionScope,
        actions: List<IntellijContextualAction>,
    ) {
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(target = target), workspace),
                decode<IntellijActionSelection>(it),
            )
        }
    }

    private fun candidate(owner: TargetRef) =
        IntellijActionCandidate(owner.target, owner, null, null, null, null, null, false, null, null, null, null, null)

    private fun pick(
        selected: IntellijActionCandidate,
        offered: IntellijContextualAction = action,
    ) = select(offered.label) { labels ->
        assertEquals(offered.candidates.map(IntellijActionCandidate::menuLabel), labels)
        selected.menuLabel()
    }

    private fun failure(): String? =
        interact {
            runCatching { controls.invoke(anchor, action.id) }.exceptionOrNull()?.message
        }
}
