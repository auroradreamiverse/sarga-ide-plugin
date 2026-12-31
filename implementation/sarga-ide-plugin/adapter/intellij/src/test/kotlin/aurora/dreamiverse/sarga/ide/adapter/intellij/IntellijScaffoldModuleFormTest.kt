package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleOption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleParent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBLabel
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
import javax.swing.JComponent

internal class IntellijScaffoldModuleFormTest : IntellijSdkPlatformTestCase() {
    fun testOpensNewModuleForTheSelectedGameAndOffersItsTargetlessParent() {
        val scratch = Files.createTempDirectory("sarga-intellij-module-choices-").toRealPath()
        val legacy = writeProject(scratch.resolve("Animation Legacy"))
        val chosen = writeProject(scratch.resolve("Beacon Java Game"))
        Files.writeString(
            chosen.resolve("sarga.ide.yaml"),
            "schemaVersion: 1\nprojectType: game\nlayout: game\nlayoutRevision: 1\n",
        )
        val adapter = project.service<IntellijAdapter>()
        val inventory = IntellijInventoryTree(project)
        val manager = FileEditorManager.getInstance(project)
        try {
            val alternative = interact { requests.read { it.openProject(OpenProject(legacy.toUri())) } }
            val game = interact { requests.read { it.openProject(OpenProject(chosen.toUri())) } }
            adapter.projectChanged(ProjectChange(alternative.workspace.root, alternative, false))
            adapter.projectChanged(ProjectChange(game.workspace.root, game, false))
            val picker = checkNotNull(UIUtil.findComponentOfType(inventory.component, ComboBox::class.java))
            val addModule = button(inventory.component, "New Module")
            await { (0 until picker.itemCount).any { picker.getItemAt(it).toString() == "Beacon Java Game" } }
            picker.selectedIndex =
                (0 until picker.itemCount).single { picker.getItemAt(it).toString() == "Beacon Java Game" }
            assertTrue(addModule.isEnabled)
            addModule.doClick()

            await { manager.selectedFiles.any { it is SargaEditorFile && it.view is IntellijScaffoldModuleForm } }
            val file =
                manager.selectedFiles.filterIsInstance<SargaEditorFile>().single {
                    it.view is IntellijScaffoldModuleForm
                }
            val form = file.view as IntellijScaffoldModuleForm
            assertEquals(game.workspace, form.workspace)
            assertEquals(SourceDialect.JAVA, game.dialect)
            checkModuleFields(form)
            reviewModuleFiles(form)
            button(form, "Cancel").doClick()
            await { file !in manager.openFiles }
            assertFalse(Files.exists(chosen.resolve("worlds/course/gameplay")))
        } finally {
            manager.openFiles
                .filterIsInstance<SargaEditorFile>()
                .filter {
                    it.view is IntellijScaffoldModuleForm
                }.forEach(manager::closeFile)
            Disposer.dispose(inventory)
            for (root in listOf(legacy, chosen)) adapter.projectChanged(ProjectChange(root.toUri(), null, false))
            UIUtil.dispatchAllInvocationEvents()
            scratch.toFile().deleteRecursively()
        }
    }

    private fun checkModuleFields(form: IntellijScaffoldModuleForm) {
        val combos = UIUtil.findComponentsOfType(form, ComboBox::class.java)
        val parents = combos.single { it.accessibleContext.accessibleName == "Parent" }
        val starters = combos.single { it.accessibleContext.accessibleName == "Starter" }
        assertEquals(
            listOf(":", ":worlds:course"),
            (0 until parents.itemCount).map {
                (parents.getItemAt(it) as ScaffoldModuleParent).id
            },
        )
        assertTrue(
            (0 until starters.itemCount).any {
                (starters.getItemAt(it) as ScaffoldModuleOption).id ==
                    "content-assembly"
            },
        )
        val name = checkNotNull(UIUtil.findComponentOfType(form, JBTextField::class.java))
        val labels = UIUtil.findComponentsOfType(form, JBLabel::class.java)
        assertTrue(labels.any { it.text == "Java · inherited from project" })
        parents.selectedIndex = 1
        name.text = "gameplay"
        assertTrue(labels.any { it.text == "worlds/course/gameplay" })
    }

    private fun reviewModuleFiles(form: IntellijScaffoldModuleForm) {
        val actions = UIUtil.findComponentsOfType(form, JButton::class.java)
        val review = actions.single { it.text == "Review Files" }
        assertTrue(review.isEnabled)
        review.doClick()
        val path = "worlds/course/gameplay/build.gradle.kts"
        val table = checkNotNull(UIUtil.findComponentOfType(form, JBTable::class.java))
        await { (0 until table.rowCount).any { table.getValueAt(it, 1) == path } }
        assertTrue((0 until table.rowCount).any { table.getValueAt(it, 1) == "sarga.project.json" })
        assertTrue(UIUtil.findComponentsOfType(form, JBLabel::class.java).any { it.text == ":worlds:course:gameplay" })
        button(form, "Back").doClick()
    }

    private fun writeProject(root: Path): Path {
        Files.createDirectories(root.resolve("worlds/course"))
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        Files.writeString(
            root.resolve("settings.gradle.kts"),
            "rootProject.name = \"Fixture\"\ninclude(\":worlds:course\")\n",
        )
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "java",
              "projects": [{"projectPath": ":", "directory": ""}, {"projectPath": ":worlds:course", "directory": "worlds/course"}],
              "targets": []
            }
            """.trimIndent(),
        )
        return root
    }

    private fun button(
        container: JComponent,
        title: String,
    ): JButton =
        UIUtil.findComponentsOfType(container, JButton::class.java).single {
            it.accessibleContext.accessibleName ==
                title
        }

    private fun await(condition: () -> Boolean) =
        interact {
            withTimeout(12_000) {
                while (!withContext(Dispatchers.EDT) { condition() }) delay(25)
            }
        }
}
