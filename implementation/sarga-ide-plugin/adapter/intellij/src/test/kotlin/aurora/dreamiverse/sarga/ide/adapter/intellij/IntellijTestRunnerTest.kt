package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.Executor
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.replaceService
import com.intellij.util.ui.UIUtil
import java.nio.file.Path

internal class IntellijTestRunnerTest : IntellijSdkPlatformTestCase() {
    private val presented = mutableListOf<RunContentDescriptor>()

    override fun setUp() {
        super.setUp()
        val manager = RunContentManager.getInstance(project)
        // IntelliJ skips opening Run tabs in platform test mode. Capture the real console at that boundary.
        val capture =
            object : RunContentManager by manager {
                override fun showRunContent(
                    executor: Executor,
                    descriptor: RunContentDescriptor,
                ) {
                    Disposer.register(testRootDisposable, descriptor)
                    presented.add(descriptor)
                }
            }
        project.replaceService(RunContentManager::class.java, capture, testRootDisposable)
    }

    fun testApprovedNativeCellAppearsAsPassedInTheTestRunner() {
        val (target, file, build) = openDistanceFixture()
        val name = "correct-distance"
        val before = matrices(target)
        runReviewedCell(file, build, name, failed = false)
        assertRunnerResult(name, failed = false)
        assertTrue((matrices(target) - before).isNotEmpty())
    }

    fun testApprovedRetryExecutesOnlyTheFailedCellFromTheCurrentSession() {
        val (target, file, build) = openDistanceFixture()
        val name = "incorrect-distance"
        runReviewedCell(file, build, name, failed = true)
        assertRunnerResult(name, failed = true)
        val before = matrices(target)
        select("Retry Sarga Test Cell") { labels ->
            labels.single().also { assertTrue(it.startsWith("$name ·")) }
        }
        approve("Retry this Sarga test cell?", build, name, failed = true) {
            project.service<IntellijTesting>().retry(file)
        }
        assertRunnerResult(name, failed = true)
        assertTrue((matrices(target) - before).isNotEmpty())
    }

    private fun openDistanceFixture(): Triple<TargetRef, VirtualFile, ArtefactRef> {
        val (snapshot, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val file = checkNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val archive = interact { readSavedArtefacts(requests, target, "jvm-class-archive") }.first { it.isAvailable() }
        return Triple(target, file, archive.ref)
    }

    private fun matrices(target: TargetRef): Set<String> =
        interact { readSavedArtefacts(requests, target, "sarga-test-matrix") }
            .filter { it.isAvailable() }
            .mapNotNull { it.ref.receiptId }
            .toSet()

    private fun runReviewedCell(
        file: VirtualFile,
        build: ArtefactRef,
        name: String,
        failed: Boolean,
    ) {
        select("Sarga Test Discovery Source") { labels -> labels.single { it.endsWith(build.uri.toString()) } }
        select("Sarga Test Case") { labels -> labels.single { it.endsWith(" · $name") } }
        select("Review Sarga Test Cell") { labels -> labels.first() }
        approve("Run this Sarga test?", build, name, failed) {
            project.service<IntellijTesting>().run(file)
        }
    }

    private fun approve(
        prefix: String,
        build: ArtefactRef,
        name: String,
        failed: Boolean,
        action: suspend () -> Unit,
    ) {
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith(prefix))
                assertTrue(message.contains(name))
                assertTrue(message.contains(build.identity))
                asked = true
                Messages.YES
            }
        try {
            val result = interact { runCatching { action() } }
            if (failed) {
                val issue = checkNotNull(result.exceptionOrNull())
                assertTrue(issue.message.orEmpty().startsWith("TEST_CELL_FAILED:"))
            } else {
                result.getOrThrow()
            }
            assertTrue("IntelliJ asked before sending the reviewed cell to Sarga.", asked)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun assertRunnerResult(
        name: String,
        failed: Boolean,
    ) {
        val descriptor = presented.single()
        presented.clear()
        assertTrue(descriptor.displayName.startsWith("Sarga Tests ·"))
        try {
            val console = descriptor.executionConsole as SMTRunnerConsoleView
            val root = console.resultsViewer.testsRootNode
            assertFalse(root.isInProgress)
            val test = root.children.single()
            assertTrue(test.name.startsWith("$name ·"))
            assertFalse(test.isInProgress)
            assertFalse(test.isIgnored)
            assertEquals(failed, test.isDefect)
        } finally {
            Disposer.dispose(descriptor)
        }
    }
}
