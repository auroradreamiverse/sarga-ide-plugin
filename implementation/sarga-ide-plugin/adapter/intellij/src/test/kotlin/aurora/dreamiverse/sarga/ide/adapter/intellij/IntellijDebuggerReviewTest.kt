package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType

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
