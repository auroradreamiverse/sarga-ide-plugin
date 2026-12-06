package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijRuntimeResultsTest : IntellijSdkPlatformTestCase() {
    private val root = URI("file:///course/")
    private val target =
        TargetRef(
            WorkspaceRef("course", root, 6),
            ":course",
            "editor",
            "sarga-main",
            "course-graph",
            SourceDialect.KOTLIN,
        )
    private val build = receipt("Course.app", "desktop-packaged")
    private val run = RunRef("run-42", build, "desktop-packaged", "editor", "542", nativeOperationId = "operation-42")

    fun testRunResultsOnlyKeepExactTargetReceiptsAndDoNotFollowAForeignOperation() =
        withResults { window ->
            val trace = receipt("world.trace", "trace-42")
            val log = receipt("Course.log", "log-42")
            val foreign = receipt("server.trace", "server-43").copy(target = target.copy(target = "server"))
            val unavailable = receipt("pending.trace", "pending-42").copy(receiptId = null)
            val evidence =
                IntellijContextRunResults(
                    "operation-43",
                    OperationPhase.CANCELLED,
                    listOf(trace, trace, foreign, unavailable),
                    listOf(log),
                    emptyList(),
                    false,
                )
            present(run, evidence)
            assertEquals("Sarga Run Results · editor", window.contentManager.selectedContent?.displayName)
            assertEquals(setOf(trace, log), displayedReceipts(window).toSet())
            val description = description(window)
            assertTrue(description.contains("Status · cancelled"))
            assertTrue(description.contains("Sarga did not report a separate native operation for this role."))
            assertFalse(description.contains("operation-43"))
            assertFalse(description.contains("Shared logs"))
        }

    fun testRunResultsKeepPartialOutputsAndExplainUnattributedSharedLogs() =
        withResults { window ->
            val trace = receipt("world.trace", "trace-42")
            val lateLog = root.resolve("logs/Course-live.log")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.FAILED,
                    listOf(trace),
                    emptyList(),
                    listOf(lateLog, lateLog),
                    true,
                )
            present(run, evidence)
            val panel = checkNotNull(window.contentManager.selectedContent).component
            assertEquals(listOf(trace), displayedReceipts(window))
            assertTrue(description(window).contains("Status · failed"))
            assertTrue(description(window).contains("Sarga reported shared logs without a link to this role."))
            assertEquals(1, description(window).lineSequence().count { it == "Live log · $lateLog" })
            assertTrue(
                UIUtil
                    .findComponentsOfType(
                        panel,
                        JButton::class.java,
                    ).any { it.text == "View Run Logs" && it.isEnabled },
            )
        }

    fun testNoRetainedRunEvidenceShowsAnExplicitEmptyState() =
        withResults { window ->
            present(run, IntellijContextRunResults(null, null, emptyList(), emptyList(), emptyList(), false))
            assertTrue(displayedReceipts(window).isEmpty())
            assertTrue(description(window).contains("Sarga returned no retained outputs or logs for this role."))
            assertFalse(description(window).contains("Status ·"))
        }

    fun testRunResultsRejectAnUnboundBuildRatherThanOpeningAnotherTarget() =
        withResults { window ->
            val before = window.contentManager.contents.toList()
            val selected = window.contentManager.selectedContent
            val unbound = run.copy(build = build.copy(target = null))
            val failure =
                runCatching {
                    present(
                        unbound,
                        IntellijContextRunResults(null, null, emptyList(), emptyList(), emptyList(), false),
                    )
                }.exceptionOrNull()
            assertTrue(
                generateSequence(failure, Throwable::cause).any {
                    it.message ==
                        "Select the target that owns this run role."
                },
            )
            assertEquals(before, window.contentManager.contents.toList())
            assertSame(selected, window.contentManager.selectedContent)
        }

    fun testRunLogButtonOpensOneConsoleWithOnlyTheSelectedRoleAndUniqueLogs() =
        withResults { window ->
            val log = Files.createTempFile("course-editor-run-", ".log").toRealPath()
            try {
                Files.writeString(log, "Beacon world is ready")
                val local = log.toUri()
                val native = URI("sarga://runtime/course-editor/log")
                val captured = CompletableDeferred<RunContentDescriptor>()
                captureRunConsoles { captured.complete(it) }
                val evidence =
                    IntellijContextRunResults(
                        null,
                        OperationPhase.RUNNING,
                        emptyList(),
                        emptyList(),
                        listOf(local, native, local),
                        false,
                    )
                present(run, evidence)
                val panel = checkNotNull(window.contentManager.selectedContent).component
                val button =
                    UIUtil
                        .findComponentsOfType(
                            panel,
                            JButton::class.java,
                        ).single { it.text == "View Run Logs" }
                button.doClick(0)
                val descriptor = interact(8_000) { captured.await() }
                assertEquals("Sarga run logs · editor", descriptor.displayName)
                val console = descriptor.executionConsole as ConsoleViewImpl
                console.flushDeferredText()
                val text = checkNotNull(console.editor).document.text.trim()
                assertEquals(listOf(local.toString(), native.toString()), text.lines())
                assertEquals("Beacon world is ready", Files.readString(log))
                assertEquals("Sarga Run Results · editor", window.contentManager.selectedContent?.displayName)
            } finally {
                Files.deleteIfExists(log)
            }
        }

    fun testSavedRunReceiptsRemainVisibleWhenThereIsNoLiveLogAction() =
        withResults { window ->
            val partial = receipt("world.trace", "retained-trace")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.COMPLETED,
                    listOf(partial),
                    emptyList(),
                    emptyList(),
                    false,
                )
            present(run, evidence)
            assertEquals(listOf(partial), displayedReceipts(window))
            assertTrue(description(window).contains("Status · completed"))
            val panel = checkNotNull(window.contentManager.selectedContent).component
            assertFalse(UIUtil.findComponentsOfType(panel, JButton::class.java).any { it.text == "View Run Logs" })
        }

    fun testRunReceiptsWithTheSameLocalIdButDifferentDigestsRemainDistinct() =
        withResults { window ->
            val earlier = receipt("world-earlier.trace", "retained-trace")
            val later = earlier.copy(uri = root.resolve("build/world-later.trace"), identity = "new-trace-digest")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.COMPLETED,
                    listOf(earlier, later, earlier),
                    emptyList(),
                    emptyList(),
                    false,
                )
            present(run, evidence)
            assertEquals(listOf(earlier, later), displayedReceipts(window))
        }

    fun testRunResultsExcludeSameNamedTargetsFromADifferentWorkspace() =
        withResults { window ->
            val owned = receipt("world.trace", "retained-trace")
            val other = target.copy(workspace = target.workspace.copy(root = URI("file:///other-course/")))
            val foreign = owned.copy(target = other, identity = "other-workspace-trace")
            val evidence =
                IntellijContextRunResults(
                    null,
                    OperationPhase.FAILED,
                    listOf(owned, foreign),
                    emptyList(),
                    emptyList(),
                    false,
                )
            present(run, evidence)
            assertEquals(listOf(owned), displayedReceipts(window))
            assertFalse(description(window).contains(foreign.identity))
        }

    fun testNativeOperationResultsOpenOnlyTheExactPreviouslyPublishedSdkReceipt() =
        withResults { window ->
            val saved = installedReceipts()
            val descriptor = saved.single { it.metadata["stageId"] == "descriptor" }.ref
            val unrelated = saved.single { it.metadata["stageId"] == "source" }.ref
            val operation = checkNotNull(descriptor.nativeOperationId)
            val selected = run.copy(build = descriptor, nativeOperationId = operation)
            present(
                selected,
                IntellijContextRunResults(
                    operation,
                    OperationPhase.COMPLETED,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    false,
                ),
            )
            assertEquals(listOf(descriptor), displayedReceipts(window))
            assertFalse(displayedReceipts(window).contains(unrelated))
            assertTrue(description(window).contains("SDK operation · $operation"))
        }

    fun testNativeOperationIdentityEnrichesRetainedEvidenceWithoutDuplicatingTheReceipt() =
        withResults { window ->
            val saved = installedReceipts()
            val descriptor = saved.single { it.metadata["stageId"] == "descriptor" }.ref
            val operation = checkNotNull(descriptor.nativeOperationId)
            val selected = run.copy(build = descriptor, nativeOperationId = operation)
            val evidence =
                IntellijContextRunResults(
                    operation,
                    OperationPhase.COMPLETED,
                    listOf(descriptor, descriptor),
                    emptyList(),
                    emptyList(),
                    false,
                )
            present(selected, evidence)
            assertEquals(listOf(descriptor), displayedReceipts(window))
            assertTrue(description(window).contains("SDK operation · $operation"))
        }

    fun testUnpublishedNativeOperationShowsAnEmptyResultWithoutReusingAnotherOperation() =
        withResults { window ->
            val saved = installedReceipts()
            val descriptor = saved.single { it.metadata["stageId"] == "descriptor" }.ref
            val operation = UUID.randomUUID().toString()
            val selected = run.copy(build = descriptor, nativeOperationId = operation)
            present(
                selected,
                IntellijContextRunResults(
                    operation,
                    OperationPhase.FAILED,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    false,
                ),
            )
            assertTrue(displayedReceipts(window).isEmpty())
            assertTrue(description(window).contains("SDK operation · $operation"))
            assertTrue(description(window).contains("Sarga returned no retained outputs or logs for this role."))
        }

    fun testUnverifiedCaptureCannotPromoteUnrelatedSavedOutputIntoTheRunResults() =
        withResults { window ->
            val saved = installedReceipts()
            val descriptor = saved.single { it.metadata["stageId"] == "descriptor" }.ref
            val selected = run.copy(build = descriptor, nativeOperationId = null, nativeRunId = "unknown-run")
            present(selected, IntellijContextRunResults(null, null, emptyList(), emptyList(), emptyList(), false))
            assertTrue(displayedReceipts(window).isEmpty())
            assertTrue(description(window).contains("Sarga returned no retained outputs or logs for this role."))
        }

    private fun installedReceipts(): List<ArtefactView> {
        val evidence = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE")
        val archived =
            JsonParser
                .parseString(
                    Files.readString(evidence.resolve("current/course-project.json")),
                ).asJsonObject
        val root =
            URI(
                archived
                    .getAsJsonObject("value")
                    .getAsJsonObject("workspace")
                    .get("root")
                    .asString,
            )
        return interact {
            val opened = requests.read { it.openProject(OpenProject(root)) }
            readSavedArtefacts(requests, opened.targets.single { it.ref.target == "course" }.ref)
        }
    }

    private fun receipt(
        name: String,
        id: String,
    ): ArtefactRef =
        ArtefactRef(
            root.resolve("build/$name"),
            "sarga.artifact.uri",
            "digest-$id",
            target,
            "Course",
            null,
            receiptId = id,
        )

    private fun present(
        selected: RunRef,
        evidence: IntellijContextRunResults,
    ) {
        val inspection = IntellijRuntimeInspection(project.service(), project.service())
        interact(15_000) { inspection.showResults(selected, evidence, project.service()) }
    }

    private fun displayedReceipts(window: ToolWindow): List<ArtefactRef> {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref }
    }

    private fun description(window: ToolWindow): String =
        checkNotNull(
            UIUtil.findComponentOfType(
                checkNotNull(window.contentManager.selectedContent).component,
                JBTextArea::class.java,
            ),
        ).text

    private fun withResults(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val current = windows.getToolWindow("Sarga")
        val window = current ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (current == null) windows.unregisterToolWindow("Sarga")
        }
    }
}
