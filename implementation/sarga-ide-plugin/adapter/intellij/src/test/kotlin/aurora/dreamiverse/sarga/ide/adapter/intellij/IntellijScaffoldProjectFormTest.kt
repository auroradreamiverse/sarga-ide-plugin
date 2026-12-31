package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldLayoutOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldProjectType
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.testFramework.TestActionEvent
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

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
        try {
            val (types, layouts) = UIUtil.findComponentsOfType(file.view, ComboBox::class.java).toList()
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
        } finally {
            manager.closeFile(file)
        }
    }

    private fun activeForm(manager: FileEditorManager): SargaEditorFile? =
        manager.selectedFiles.filterIsInstance<SargaEditorFile>().singleOrNull {
            it.view is IntellijScaffoldProjectForm
        }
}
