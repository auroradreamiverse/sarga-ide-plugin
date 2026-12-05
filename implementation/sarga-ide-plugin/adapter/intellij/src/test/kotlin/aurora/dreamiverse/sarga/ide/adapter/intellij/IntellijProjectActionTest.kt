package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijProjectActionTest : IntellijSdkPlatformTestCase() {
    fun testRefreshActionUsesTheSelectedRootAndRequiresApproval() {
        val (snapshot, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val file = checkNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        val adapter = project.service<IntellijAdapter>()
        val original = ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), true)
        adapter.projectChanged(original)
        UIUtil.dispatchAllInvocationEvents()
        val action = checkNotNull(ActionManager.getInstance().getAction("Sarga.Refresh"))
        val context =
            SimpleDataContext
                .builder()
                .add(CommonDataKeys.PROJECT, project)
                .add(CommonDataKeys.VIRTUAL_FILE, file)
                .build()
        val event = TestActionEvent.createTestEvent(action, context)
        var answer = Messages.NO
        var reviewed = CompletableFuture<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                reviewed.complete(message)
                answer
            }
        try {
            action.update(event)
            assertTrue(event.presentation.isEnabled)
            action.actionPerformed(event)
            val expected = "Evaluate the Gradle graph for ${snapshot.workspace.root}?"
            assertEquals(expected, PlatformTestUtil.waitForFuture(reviewed, 30_000))
            assertEquals(original, adapter.projectFor(file))

            reviewed = CompletableFuture()
            answer = Messages.YES
            action.actionPerformed(event)
            assertEquals(expected, PlatformTestUtil.waitForFuture(reviewed, 30_000))
            val refreshed =
                interact(90_000) {
                    var change = withContext(Dispatchers.EDT) { adapter.projectFor(file) }
                    while (change == null || change.needsImport) {
                        delay(25)
                        change = withContext(Dispatchers.EDT) { adapter.projectFor(file) }
                    }
                    checkNotNull(change.project)
                }
            assertEquals(snapshot.workspace.root, refreshed.workspace.root)
            assertEquals(snapshot.workspace.revision + 1, refreshed.workspace.revision)
            assertTrue(refreshed.targets.any { it.ref.target == target.target })
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }
}
