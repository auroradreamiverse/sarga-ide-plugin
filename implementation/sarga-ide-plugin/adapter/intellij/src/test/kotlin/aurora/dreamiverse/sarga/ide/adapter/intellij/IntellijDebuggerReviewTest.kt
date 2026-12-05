package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import java.nio.file.Path

internal class IntellijDebuggerReviewTest : IntellijSdkPlatformTestCase() {
    fun testSargaBreakpointTypeIsRegisteredOnlyForSargaSource() {
        val authoring = myFixture.configureByText("Course.sarga", "val course = 7").virtualFile
        val plainText = myFixture.configureByText("notes.txt", "val course = 7").virtualFile
        val type = checkNotNull(XBreakpointType.EXTENSION_POINT_NAME.findExtension(SargaBreakpointType::class.java))
        assertTrue(type.canPutAt(authoring, 0, project))
        assertFalse(type.canPutAt(plainText, 0, project))
        val properties = type.createBreakpointProperties(authoring, 0)
        assertSame(properties, properties.state)
    }

    fun testDebuggerStartupReviewsTheCorrectSdkSelectionAndCancelsBeforeRunning() {
        val (snapshot, target) = imported("SARGA_INTELLIJ_COURSE_PROJECT", "course")
        val root = Path.of(snapshot.workspace.root)
        val file = checkNotNull(VfsUtil.findFile(root, true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val debugger = project.service<IntellijRunDebugViews>()
        val debuggerManager = XDebuggerManager.getInstance(project)
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()

        select("Sarga Debugger Startup", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Stop before game starts", "Attach after startup"), labels)
            labels.first()
        }
        interact { debugger.buildAndRun(file, debug = true) }
        assertNull(debuggerManager.currentSession)

        select("Sarga Debugger Startup") { "Stop before game starts" }
        select("Sarga Build Action", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("unreal-package-course ·") }
        }
        interact { debugger.buildAndRun(file, debug = true) }
        assertNull(debuggerManager.currentSession)

        select("Sarga Debugger Startup") { "Attach after startup" }
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertTrue(labels.none { it.startsWith("local-desktop ·") })
            labels.single { it.startsWith("desktop-packaged ·") }
        }
        interact { debugger.buildAndRun(file, debug = true) }
        assertNull(debuggerManager.currentSession)

        val after = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        assertEquals(before, after)
    }

    fun testAttachStopAndRerunExplainWhenTheEditorHasNoManagedRun() {
        val service = project.service<IntellijRunDebugViews>()
        val notices = mutableListOf<String>()
        val dialogs =
            TestDialogManager.setTestDialog { message ->
                notices.add(message)
                Messages.OK
            }
        try {
            interact { service.attach() }
            interact { service.stop() }
            interact { service.rerun() }
            assertEquals(List(3) { "Sarga returned no eligible selections." }, notices)
            assertNull(XDebuggerManager.getInstance(project).currentSession)
        } finally {
            TestDialogManager.setTestDialog(dialogs)
        }
    }
}
