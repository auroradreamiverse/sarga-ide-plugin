package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import java.net.URI

internal class IntellijRuntimeEvidenceReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijRuntimeInspection(requests, project.service<IntellijEvidenceViews>())
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val owner = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val build = ref("course-package", "unreal.game.archive")
    private val run =
        RunRef("client-run", build, "desktop-packaged", "client", "121", "client", "launch-r9", ":course-play")
    private val report =
        ref("client-world-r9", "runtime-log")
    private val other = ref("server-world-r9", "runtime-log")
    private val preview = URI("file:///course/live/client-preview.log")
    private val issue = Diagnostic("RUN_NOT_RETAINED", "error", "The prior run has been retired.", null, null, null)
    private val scope = IntellijActionScope(workspace, null, null, owner.module, owner)
    private val results =
        IntellijContextRunResults(
            "launch-r9",
            OperationPhase.COMPLETED,
            emptyList(),
            listOf(report),
            listOf(preview),
            false,
        )

    fun testCurrentRoleLogsExcludeTheMenuCacheAndOtherRoles() {
        val retained =
            choice(run, results.copy(logs = listOf(report, report), liveLogs = listOf(report.uri, preview, preview)))
        answer(listOf(route(listOf(choice(run.copy(role = "server"), results), retained))))
        val shown =
            displayed { controls.showLogs(workflow(run, artefacts = listOf(other), locations = listOf(other.uri))) }
        assertEquals(1, count(shown, report.uri))
        assertEquals(1, count(shown, preview))
        assertFalse(shown.contains(other.identity))
        assertFalse(shown.contains("Shared run logs"))
    }

    fun testSharedSdkLogsUseTheMenuPinnedUnionOnceAndDoNotClaimRoleOwnership() {
        val reports = results.copy(sharedLogs = true)
        answer(listOf(route(listOf(choice(run, reports)))))
        val shared = URI("file:///course/live/shared-roles.log")
        val shown =
            displayed {
                controls.showLogs(
                    workflow(run, artefacts = listOf(other, other), locations = listOf(other.uri, shared, shared)),
                )
            }
        assertTrue(shown.contains("Shared run logs · Sarga did not associate these logs with an individual role."))
        assertEquals(1, count(shown, other.uri))
        assertEquals(1, count(shown, shared))
        assertFalse(shown.contains(report.identity))
        assertFalse(shown.contains(preview.toString()))
    }

    fun testDisappearedAmbiguousOrUnavailableRoleResultsCannotExposeCachedLogs() {
        val exact = choice(run, results)
        val candidates =
            listOf(
                emptyList(),
                listOf(choice(run.copy(role = "server"), results)),
                listOf(choice(run.copy(id = "prior-client-run"), results)),
                listOf(choice(run.copy(nativeOperationId = "launch-r8"), results)),
                listOf(choice(run.copy(destinationId = "remote"), results)),
                listOf(choice(run.copy(build = build.copy(identity = "replacement")), results)),
                listOf(exact.copy(diagnostic = issue)),
                listOf(exact, exact.copy(label = "Duplicate owner")),
                listOf(exact.copy(workflow = null)),
                listOf(exact.copy(workflow = workflow(run))),
                listOf(choice(run, results.copy(logs = emptyList(), liveLogs = emptyList()))),
            )
        for (offered in candidates) {
            answer(listOf(route(offered)))
            val shown =
                displayed { controls.showLogs(workflow(run, artefacts = listOf(report), locations = listOf(preview))) }
            assertTrue(offered.toString(), shown.contains("Sarga reported no current logs for the selected run role."))
            assertFalse(shown.contains(report.uri.toString()))
            assertFalse(shown.contains(preview.toString()))
        }
    }

    fun testMissingOrDuplicateResultsActionDoesNotExposeAStaleLogInventory() {
        val exact = route(listOf(choice(run, results)))
        val options = listOf(emptyList(), listOf(exact, exact), listOf(exact.copy(id = "game.results")))
        for (actions in options) {
            answer(actions)
            val shown =
                displayed { controls.showLogs(workflow(run, artefacts = listOf(report), locations = listOf(preview))) }
            assertTrue(shown.contains("Sarga reported no current logs for the selected run role."))
            assertFalse(shown.contains(report.identity))
        }
    }

    fun testRejectedResultsRouteDoesNotExposeItsOldRoleOrSharedLogCandidates() {
        for (shared in listOf(false, true)) {
            val rejected = route(listOf(choice(run, results.copy(sharedLogs = shared)))).copy(diagnostic = issue)
            answer(listOf(rejected))
            val shown =
                displayed { controls.showLogs(workflow(run, artefacts = listOf(other), locations = listOf(preview))) }
            assertTrue(shown.contains("Sarga reported no current logs for the selected run role."))
            assertFalse(shown.contains("Shared run logs"))
            assertFalse(shown.contains(report.uri.toString()))
            assertFalse(shown.contains(other.uri.toString()))
            assertFalse(shown.contains(preview.toString()))
        }
    }

    fun testRuntimeLogLookupRequiresARunWithAnExactOwningTarget() {
        val absent = run.copy(build = build.copy(target = null))
        assertEquals(
            "Select the exact Sarga run role.",
            interact { runCatching { controls.showLogs(workflow(null)) }.exceptionOrNull()?.message },
        )
        assertNotNull(interact { runCatching { controls.showLogs(workflow(absent)) }.exceptionOrNull() })
    }

    fun testRoleResultsWithUnreadableOperationKeepThePinnedReceiptAndDiagnostic() =
        withEvidenceWindow { window ->
            nativeReject("artefacts", issue) { payload ->
                val query = decode<ArtefactQuery>(payload)
                assertEquals(run.nativeOperationId, query.operationId)
                assertEquals(owner, query.target)
            }
            interact { controls.showResults(run, results, project.service<IntellijScopedResults>()) }
            val shown = evidenceText(window, "Sarga Run Results · client")
            assertTrue(shown.contains(run.id))
            assertTrue(shown.contains("Status · completed"))
            assertTrue(shown.contains(issue.description()))
            assertTrue(shown.contains(report.identity))
        }

    fun testRoleLogsKeepCurrentLiveLocationsWhenTheSdkHasNoRetainedLogReceipt() {
        val live = results.copy(logs = emptyList(), liveLogs = listOf(preview, preview))
        answer(listOf(route(listOf(choice(run, live)))))
        val shown =
            displayed { controls.showLogs(workflow(run, artefacts = listOf(report), locations = listOf(other.uri))) }
        assertEquals(1, count(shown, preview))
        assertFalse(shown.contains(report.identity))
        assertFalse(shown.contains(other.uri.toString()))
        assertFalse(shown.contains("Sarga reported no current logs"))
    }

    fun testEmptySharedLogInventoryDoesNotFallBackToTheSdkRoleLog() {
        answer(listOf(route(listOf(choice(run, results.copy(sharedLogs = true))))))
        val shown = displayed { controls.showLogs(workflow(run)) }
        assertTrue(shown.contains("Shared run logs · Sarga did not associate these logs with an individual role."))
        assertTrue(shown.contains("Sarga reported no current logs for the selected run role."))
        assertFalse(shown.contains(report.uri.toString()))
        assertFalse(shown.contains(preview.toString()))
    }

    fun testRunEvidenceDoesNotReadAnotherOperationsLogsWhenTheSdkReturnsAMismatchedId() =
        withEvidenceWindow { window ->
            val stale =
                results.copy(
                    operationId = "launch-r8",
                    phase = null,
                    outputs = listOf(report.copy(receiptId = null), other.copy(target = owner.copy(module = ":other"))),
                    logs = emptyList(),
                    liveLogs = emptyList(),
                )
            interact { controls.showResults(run, stale, project.service<IntellijScopedResults>()) }
            val shown = evidenceText(window, "Sarga Run Results · client")
            assertTrue(shown.contains("Sarga did not report a separate native operation for this role."))
            assertTrue(shown.contains("Sarga returned no retained outputs or logs for this role."))
            assertFalse(shown.contains("launch-r8"))
            assertFalse(shown.contains(other.identity))
        }

    fun testMatchingRunReplyWithNoResultDoesNotReuseMenuCachedLiveLogs() {
        val noPublishedResult = choice(run, results).copy(workflow = workflow(run))
        answer(listOf(route(listOf(noPublishedResult))))
        val shown = displayed { controls.showLogs(workflow(run, results, listOf(report), listOf(preview))) }
        assertTrue(shown.contains("Sarga reported no current logs for the selected run role."))
        assertFalse(shown.contains(preview.toString()))
        assertFalse(shown.contains(report.identity))
    }

    fun testCancelledOperationReceiptReadKeepsThePreviouslySelectedRuntimeTab() =
        withEvidenceWindow { window ->
            val before = window.contentManager.selectedContent
            nativeExchange("artefacts") { body ->
                val query = decode<ArtefactQuery>(body)
                assertEquals(run.nativeOperationId, query.operationId)
                assertEquals(owner, query.target)
                java.util.concurrent.CompletableFuture.completedFuture(
                    reply(null, phase = OperationPhase.CANCELLED),
                )
            }
            val error =
                interact {
                    runCatching {
                        controls.showResults(
                            run,
                            results,
                            project.service<IntellijScopedResults>(),
                        )
                    }.exceptionOrNull()
                }
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testCurrentRunLogHyperlinkOpensOnlyTheRecordedLocalFileAndLeavesRemoteUrisAsText() {
        val scratch =
            java.nio.file.Files
                .createTempDirectory("sarga-run-console-log-")
                .toRealPath()
        val path =
            java.nio.file.Files.writeString(
                scratch.resolve("client.log"),
                "The reviewed Course client started.\n",
            )
        val remote = URI("sarga://retained/runtime/another.log")
        val actual = results.copy(logs = emptyList(), liveLogs = listOf(path.toUri(), remote))
        val descriptors = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { descriptors += it }
        answer(listOf(route(listOf(choice(run, actual)))))
        val manager =
            com.intellij.openapi.fileEditor.FileEditorManager
                .getInstance(project)
        try {
            interact { controls.showLogs(workflow(run)) }
            val console = descriptors.single().executionConsole as ConsoleViewImpl
            console.flushDeferredText()
            val editor = checkNotNull(console.editor)
            val document = editor.document
            val links = checkNotNull(EditorHyperlinkSupport.get(editor))
            val remoteOffset = document.text.indexOf(remote.toString())
            assertTrue(remoteOffset >= 0)
            assertNull(links.getHyperlinkAt(remoteOffset + 1))
            val localOffset = document.text.indexOf(path.toUri().toString())
            assertTrue(localOffset >= 0)
            val link = checkNotNull(links.getHyperlinkAt(localOffset + 1))
            link.navigate(project)
            assertTrue(manager.openFiles.any { it.path == path.toString() })
        } finally {
            manager.openFiles.filter { it.path == path.toString() }.forEach(manager::closeFile)
            java.nio.file.Files
                .delete(path)
            java.nio.file.Files
                .delete(scratch)
        }
    }

    fun testSdkLogLinkForADirectoryKeepsTheEditorClear() {
        val scratch =
            java.nio.file.Files
                .createTempDirectory("sarga-run-console-directory-")
                .toRealPath()
        val descriptors = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { descriptors += it }
        val real = results.copy(logs = emptyList(), liveLogs = listOf(scratch.toUri()))
        answer(listOf(route(listOf(choice(run, real)))))
        val manager =
            com.intellij.openapi.fileEditor.FileEditorManager
                .getInstance(project)
        try {
            val before = manager.openFiles.toList()
            interact { controls.showLogs(workflow(run)) }
            val console = descriptors.single().executionConsole as ConsoleViewImpl
            console.flushDeferredText()
            val editor = checkNotNull(console.editor)
            val offset = editor.document.text.indexOf(scratch.toUri().toString())
            assertTrue(offset >= 0)
            val links = checkNotNull(EditorHyperlinkSupport.get(editor))
            checkNotNull(links.getHyperlinkAt(offset + 1)).navigate(project)
            assertEquals(before, manager.openFiles.toList())
        } finally {
            java.nio.file.Files
                .delete(scratch)
        }
    }

    private fun answer(actions: List<IntellijContextualAction>) {
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            val selection =
                IntellijActionSelection(
                    IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run)),
                    workspace,
                )
            assertEquals(selection, decode<IntellijActionSelection>(it))
        }
    }

    private fun displayed(action: suspend () -> Unit): String {
        val tabs = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { tabs += it }
        interact { action() }
        val descriptor = tabs.single()
        assertEquals("Sarga logs · client · desktop-packaged", descriptor.displayName)
        val console = descriptor.executionConsole as ConsoleViewImpl
        console.flushDeferredText()
        return checkNotNull(console.editor).document.text
    }

    private fun count(
        text: String,
        uri: URI,
    ): Int = Regex(Regex.escape(uri.toString())).findAll(text).count()

    private fun route(choices: List<IntellijActionCandidate>) =
        IntellijContextualAction("run.results", "Run Results", choices, null)

    private fun choice(
        run: RunRef,
        result: IntellijContextRunResults,
    ) = IntellijActionCandidate(
        "Course run",
        owner,
        null,
        null,
        null,
        null,
        run.role,
        false,
        null,
        null,
        null,
        workflow(run, result),
        null,
    )

    private fun workflow(
        run: RunRef?,
        result: IntellijContextRunResults? = null,
        artefacts: List<ArtefactRef> = emptyList(),
        locations: List<URI> = emptyList(),
    ) = IntellijWorkflowChoice(
        null,
        null,
        null,
        null,
        null,
        null,
        run,
        result,
        null,
        null,
        artefacts,
        locations,
        null,
        null,
        null,
        null,
    )

    private fun ref(
        id: String,
        format: String,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve("products/$id"), format, "digest-$id", owner, null, null, id)
}
