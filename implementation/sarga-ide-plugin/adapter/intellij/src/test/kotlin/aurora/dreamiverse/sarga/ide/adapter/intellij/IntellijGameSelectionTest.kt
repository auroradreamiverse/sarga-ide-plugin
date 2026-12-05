package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.UiInterceptors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import org.junit.Assume.assumeTrue
import java.awt.GraphicsEnvironment
import java.nio.file.Path
import javax.swing.JList

class IntellijGameSelectionTest : BasePlatformTestCase() {
    fun testPackagedDesktopIsPreselectedAndCancellationKeepsTheCourseUnbuilt() {
        val configured = System.getenv("SARGA_INTELLIJ_COURSE_PROJECT")
        assumeTrue("The native desktop authoring fixture needs a qualified macOS SDK.", configured != null)
        assertTrue(GraphicsEnvironment.isHeadless())
        val course = Path.of(checkNotNull(configured)).toRealPath()
        val requests = project.service<IntellijRequests>()
        val scopes = CoroutineScope(Dispatchers.Default)
        try {
            val target =
                PlatformTestUtil.waitForFuture(
                    scopes.future {
                        val snapshot = requests.read { it.openProject(OpenProject(course.toUri())) }
                        val approval =
                            ActionGrant(snapshot.workspace, "gradle.import", true, "", "Review Course import")
                        requests
                            .run<ProjectSnapshot>("Import Course", approval, send = SargaWorkflowServer::refreshProject)
                            .targets
                            .single { it.ref.target == "course" }
                            .ref
                    },
                    90_000,
                )
            intercept("Sarga Run Destination") { list ->
                assertTrue(list.selectedValue.toString().startsWith("desktop-packaged ·"))
                DialogWrapper.OK_EXIT_CODE
            }
            intercept("Sarga Build Action") { list ->
                assertTrue(
                    (0 until list.model.size).map(list.model::getElementAt).any {
                        it.toString().startsWith("unreal-package-course ·")
                    },
                )
                DialogWrapper.CANCEL_EXIT_CODE
            }
            val choices = IntellijRunSelection(requests)
            assertNull(PlatformTestUtil.waitForFuture(scopes.future { choices.buildAndLaunch(target) }, 90_000))

            val unavailable =
                PlatformTestUtil.waitForFuture(
                    scopes.future {
                        runCatching { choices.destination(target, "retired-desktop-profile") }.exceptionOrNull()
                    },
                    30_000,
                )
            assertEquals("The configured Sarga run destination is unavailable.", unavailable?.message)
        } finally {
            scopes.cancel()
            UiInterceptors.clear()
        }
    }

    private fun intercept(
        title: String,
        selection: (JList<*>) -> Int,
    ) {
        UiInterceptors.register(
            object : UiInterceptors.UiInterceptor<DialogWrapper>(DialogWrapper::class.java) {
                override fun doIntercept(dialog: DialogWrapper) {
                    assertEquals(title, dialog.title)
                    dialog.close(selection(dialog.preferredFocusedComponent as JList<*>))
                }
            },
        )
    }
}
