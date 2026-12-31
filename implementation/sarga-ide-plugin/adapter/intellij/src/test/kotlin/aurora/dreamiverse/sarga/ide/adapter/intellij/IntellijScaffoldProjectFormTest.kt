package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldLayoutOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectType
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.testFramework.TestActionEvent
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton

internal class IntellijScaffoldProjectFormTest : IntellijSdkPlatformTestCase() {
    fun testNewProjectActionRendersTheBundledTypesAndChangesLayoutOptions() {
        val action = NewSargaProjectFormAction()
        val data = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).build()
        action.actionPerformed(TestActionEvent.createTestEvent(action, data))
        val manager = FileEditorManager.getInstance(project)
        val file =
            interact {
                withTimeout(15_000) {
                    var current = withContext(Dispatchers.EDT) { activeForm(manager) }
                    while (current == null) {
                        delay(25)
                        current = withContext(Dispatchers.EDT) { activeForm(manager) }
                    }
                    checkNotNull(current)
                }
            }
        val projectLocation = Files.createTempDirectory("sarga-intellij-creation-")
        try {
            val combos = UIUtil.findComponentsOfType(file.view, ComboBox::class.java)
            val types = combos.single { it.accessibleContext.accessibleName == "Project type" }
            val layouts = combos.single { it.accessibleContext.accessibleName == "Layout" }
            assertEquals(
                listOf("Animation", "Game"),
                (0 until types.itemCount).map {
                    (types.getItemAt(it) as ScaffoldProjectType).label
                },
            )
            assertEquals(
                listOf("Film production", "Product animation"),
                (0 until layouts.itemCount).map { (layouts.getItemAt(it) as ScaffoldLayoutOption).label },
            )
            types.selectedIndex = 1
            assertEquals("game", (layouts.selectedItem as ScaffoldLayoutOption).id)
            assertFalse(layouts.parent.isVisible)
            val fields = UIUtil.findComponentsOfType(file.view, JBTextField::class.java)
            val location = fields.single { it.accessibleContext.accessibleName == "Location" }
            location.text = projectLocation.toRealPath().toString()
            fields.single { it.accessibleContext.accessibleName == "Name" }.text = "Beacon Course"
            fields.single { it.accessibleContext.accessibleName == "Assemblies folder" }.text = "levels"
            val tabs = checkNotNull(UIUtil.findComponentOfType(file.view, JBTabbedPane::class.java))
            UIUtil.findComponentsOfType(file.view, JButton::class.java).single { it.text == "Review Files" }.doClick()
            interact {
                withTimeout(12_000) {
                    while (withContext(Dispatchers.EDT) { tabs.selectedIndex != 1 }) delay(25)
                }
            }
            val table = checkNotNull(UIUtil.findComponentOfType(file.view, JBTable::class.java))
            assertTrue((0 until table.rowCount).any { table.getValueAt(it, 1) == ":levels:course:main" })
            tabs.selectedIndex = 0
            types.selectedIndex = 0
            types.selectedIndex = 1
            val updated = UIUtil.findComponentsOfType(file.view, JBTextField::class.java)
            assertEquals("levels", updated.single { it.accessibleContext.accessibleName == "Assemblies folder" }.text)
            assertFalse(tabs.isEnabledAt(1))
            createReviewedProject(file, tabs)
        } finally {
            manager.closeFile(file)
            projectLocation.toFile().deleteRecursively()
        }
    }

    private fun createReviewedProject(
        file: SargaEditorFile,
        tabs: JBTabbedPane,
    ) {
        UIUtil.findComponentsOfType(file.view, JButton::class.java).single { it.text == "Review Files" }.doClick()
        interact {
            withTimeout(12_000) {
                while (withContext(Dispatchers.EDT) { tabs.selectedIndex != 1 }) delay(25)
            }
        }
        UIUtil.findComponentsOfType(file.view, JButton::class.java).single { it.text == "Create Project" }.doClick()
        val fields = UIUtil.findComponentsOfType(file.view, JBTextField::class.java)
        val location = fields.single { it.accessibleContext.accessibleName == "Location" }.text
        val destination = Path.of(location).resolve("Beacon Course")
        interact {
            withTimeout(12_000) {
                while (Files.notExists(destination.resolve("sarga.project.json"))) delay(25)
            }
        }
        assertTrue(Files.isDirectory(destination.resolve("levels/course/unreal")))
        assertTrue(Files.readString(destination.resolve("sarga.ide.yaml")).contains("projectType: game"))
        assertTrue(Files.isRegularFile(destination.resolve("gradle/wrapper/gradle-wrapper.jar")))
        assertFalse(Files.exists(destination.resolve(".gradle")))
    }

    private fun activeForm(manager: FileEditorManager): SargaEditorFile? =
        manager.selectedFiles.filterIsInstance<SargaEditorFile>().singleOrNull {
            it.view is IntellijScaffoldProjectForm
        }
}
