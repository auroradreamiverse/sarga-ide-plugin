package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.filters.HyperlinkInfo
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.openapi.application.EDT
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI

internal class IntellijRunResultLinkReplyTest : IntellijNativeReplyTestCase() {
    private val controls by lazy { IntellijRunDebugViews(project) }
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val ref =
        ArtefactRef(
            workspace.root.resolve("products/Course.app"),
            "unreal.game.archive",
            "course-build",
            target,
            null,
            null,
            "course-r9",
        )
    private val client =
        RunRef("client-run", ref, "desktop-packaged", "client", "41", "role-client", null, ":course-play")
    private val capture =
        ref.copy(
            uri = workspace.root.resolve("world.log"),
            format = "sarga-unreal-log",
            identity = "world-r9",
            receiptId = "client-world",
        )
    private val diagnostic = Diagnostic("RUN_RESULTS_CHANGED", "error", "Reopen the selected run.", null, null, null)
    private val scope = IntellijActionScope(workspace, null, null, target.module, target)
    private val output =
        IntellijContextRunResults(null, OperationPhase.COMPLETED, listOf(capture), emptyList(), emptyList(), false)

    fun testConsoleResultsLinkRequeriesTheExactRunRoleAndDisplaysItsRetainedOutputs() =
        withEvidenceWindow { window ->
            withLink(client) { link ->
                val valid = candidate(client, output)
                val server = candidate(client.copy(id = "server-run", role = "server"), output)
                answer(listOf(route(listOf(server, valid))))
                link.navigate(project)
                interact(15_000) {
                    withTimeout(12_000) {
                        while (withContext(Dispatchers.EDT) {
                                window.contentManager.selectedContent?.displayName
                            } != "Sarga Run Results · client"
                        ) {
                            delay(20)
                        }
                    }
                }
                val report = evidenceText(window, "Sarga Run Results · client")
                assertTrue(report.contains("Run · client-run · client · desktop-packaged"))
                assertTrue(report.contains(capture.receiptId.orEmpty()))
                assertTrue(report.contains(capture.identity))
                assertFalse(report.contains("server-run"))
            }
        }

    fun testConsoleResultsLinkRequiresOneExactCurrentAction() =
        withLink(client) { link ->
            val route = route(listOf(candidate(client, output)))
            for (offered in listOf(emptyList(), listOf(route, route), listOf(route.copy(id = "operation.logs")))) {
                answer(offered)
                assertEquals("Sarga no longer offers Results for this run role.", errorFrom(link))
            }
        }

    fun testConsoleResultsLinkDoesNotUseResultsFromAnotherRoleBuildOrRuntime() =
        withLink(client) { link ->
            val variants =
                listOf(
                    emptyList(),
                    listOf(candidate(client.copy(role = "server"), output)),
                    listOf(candidate(client.copy(id = "prior-client"), output)),
                    listOf(candidate(client.copy(nativeRunId = "new-native-run"), output)),
                    listOf(candidate(client.copy(destinationId = "tablet"), output)),
                    listOf(candidate(client.copy(build = ref.copy(identity = "previous-build")), output)),
                    listOf(candidate(client, output), candidate(client, output)),
                )
            for (offered in variants) {
                answer(listOf(route(offered)))
                assertEquals("Sarga returned a different run selection.", errorFrom(link))
            }
        }

    fun testConsoleResultsLinkShowsEachExactActionAndRoleDiagnostic() =
        withLink(client) { link ->
            val invalid = diagnostic.copy(code = "ROLE_RETIRED", message = "Start a new Course run.")
            val exact = candidate(client, output)
            val replies =
                listOf(
                    route(listOf(exact.copy(diagnostic = invalid))).copy(diagnostic = diagnostic) to diagnostic,
                    route(listOf(exact.copy(diagnostic = invalid))) to invalid,
                    route(listOf(exact)).copy(diagnostic = diagnostic) to diagnostic,
                )
            for ((action, issue) in replies) {
                answer(listOf(action))
                assertEquals(issue.description(), errorFrom(link))
            }
        }

    fun testLinkCannotInferAnOwnerOrInventMissingRunResults() {
        val missing = client.copy(build = ref.copy(target = null))
        withLink(missing) { link ->
            assertEquals("The run does not identify a Sarga target.", errorFrom(link))
        }
        withLink(client) { link ->
            answer(listOf(route(listOf(candidate(client, null)))))
            assertEquals("Sarga did not report Results for this run role.", errorFrom(link))
        }
    }

    private fun answer(actions: List<IntellijContextualAction>) {
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            val selection =
                IntellijActionSelection(
                    IntellijActionSubject(workflow = IntellijWorkflowSelection(run = client)),
                    workspace,
                )
            assertEquals(selection, decode<IntellijActionSelection>(it))
        }
    }

    private fun route(choices: List<IntellijActionCandidate>) =
        IntellijContextualAction("run.results", "Run Results", choices, null)

    private fun candidate(
        run: RunRef,
        retained: IntellijContextRunResults?,
    ): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course results",
            target,
            null,
            null,
            null,
            null,
            run.role,
            false,
            null,
            null,
            null,
            IntellijWorkflowChoice(
                null,
                null,
                null,
                null,
                null,
                null,
                run,
                retained,
                null,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                null,
                null,
            ),
            null,
        )

    private fun errorFrom(link: HyperlinkInfo): String {
        val message = CompletableDeferred<String>()
        return withReview({ note ->
            message.complete(note)
            Messages.OK
        }) {
            link.navigate(project)
            interact { withTimeout(12_000) { message.await() } }
        }
    }

    private fun withLink(
        run: RunRef,
        verify: (HyperlinkInfo) -> Unit,
    ) {
        val launch =
            LaunchRequest(
                target,
                ref,
                run.destinationId,
                "development",
                run.entryId,
                null,
                emptyList(),
                listOf(run.role),
                false,
                ActionGrant(workspace, "run", true, target.graphFingerprint, "launch-r9"),
            )
        val destination =
            RunDestination(
                run.destinationId,
                "macos",
                "desktop",
                "15.0",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )
        val session =
            RunSession(
                "session-9",
                LaunchPlan(launch, destination, ref, emptyList()),
                listOf(run),
                OperationPhase.COMPLETED,
                emptyList(),
            )
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console as ConsoleViewImpl
        try {
            // Console initialization materializes its editor and the exact hyperlink.
            assertNotNull(console.component)
            controls.recordSession(console, session)
            val caption = "View Run Results · ${run.role}"
            val link =
                interact(15_000) {
                    withTimeout(12_000) {
                        var found: HyperlinkInfo? = null
                        while (found == null) {
                            found =
                                withContext(Dispatchers.EDT) {
                                    console.flushDeferredText()
                                    val editor = checkNotNull(console.editor)
                                    val offset = editor.document.text.indexOf(caption)
                                    if (offset >=
                                        0
                                    ) {
                                        EditorHyperlinkSupport.get(editor)?.getHyperlinkAt(offset + 1)
                                    } else {
                                        null
                                    }
                                }
                            if (found == null) delay(20)
                        }
                        found
                    }
                }
            verify(link)
        } finally {
            Disposer.dispose(console)
        }
    }
}
