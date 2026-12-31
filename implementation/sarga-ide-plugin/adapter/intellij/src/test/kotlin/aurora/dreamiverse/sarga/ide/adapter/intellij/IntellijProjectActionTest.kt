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
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijProjectActionTest : IntellijSdkPlatformTestCase() {
    fun testNewModuleWritesOnlyTheFilesAcceptedInTheSdkReview() {
        val source = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val root = Files.createTempDirectory("sarga-intellij-module-").toRealPath()
        try {
            copyFixtureInputs(source, root)
            val snapshot = importedProject(root, "smoke")
            val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
            project.service<IntellijAdapter>().projectChanged(
                ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
            )
            UIUtil.dispatchAllInvocationEvents()
            reviewModuleCreation(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun reviewModuleCreation(root: Path) {
        val folder = checkNotNull(VfsUtil.findFile(root, true))
        val name = "lighting"
        val module = root.resolve(name)
        val settings = root.resolve("settings.gradle.kts")
        val original = Files.readString(settings)
        val reviews = mutableListOf<String>()
        var answer = Messages.NO
        val input =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Directory name", prompt)
                name
            }
        val previous =
            TestDialogManager.setTestDialog { message ->
                reviews += message
                assertFalse(Files.exists(module))
                assertEquals(original, Files.readString(settings))
                answer
            }
        try {
            val actions = project.service<IntellijProjectActions>()
            select("Sarga Starter") { "Empty module" }
            interact { actions.create("module", folder) }
            assertFalse(Files.exists(module))
            assertEquals(original, Files.readString(settings))

            answer = Messages.YES
            select("Sarga Starter") { "Empty module" }
            interact { actions.create("module", folder) }
            assertEquals(2, reviews.size)
            assertEquals(reviews.first(), reviews.last())
            assertTrue(reviews.last().contains("Create ${module.resolve("build.gradle.kts")}"))
            assertTrue(reviews.last().contains("Update $settings"))
            assertTrue(Files.isRegularFile(module.resolve("build.gradle.kts")))
            assertTrue(Files.readString(settings).contains("include(\":$name\")"))
        } finally {
            TestDialogManager.setTestInputDialog(input)
            TestDialogManager.setTestDialog(previous)
        }
    }

    fun testObsoleteProjectActionsAreAbsentFromTheEditorRegistry() {
        val actions = ActionManager.getInstance()
        assertNull(actions.getAction("Sarga.ImportProject"))
        assertNull(actions.getAction("Sarga.Refresh"))
    }
}
