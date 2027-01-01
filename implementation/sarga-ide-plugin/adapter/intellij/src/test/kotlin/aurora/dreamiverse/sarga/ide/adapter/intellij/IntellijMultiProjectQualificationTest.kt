package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JComboBox
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijMultiProjectQualificationTest : IntellijSdkPlatformTestCase() {
    fun testOpensTheSharedCodeRootAndKeepsSettingsOnTheSelectedProject() {
        val relativeRoots =
            listOf("sarga-lotus-ring/kotlin", "sarga-beacon-run-game/kotlin", "sarga-tenali-and-the-thieves")
        val supplied = System.getenv("SARGA_VINYASA_WORKSPACE_ROOT")
        val workspace = supplied?.let { Path.of(it).toRealPath() } ?: createCodeFixture(relativeRoots)
        VfsRootAccess.allowRootAccess(testRootDisposable, workspace.toString())
        val inventory = IntellijInventoryTree(project)
        Disposer.register(testRootDisposable, inventory)
        val expected = relativeRoots.map { workspace.resolve(it).toUri() }.toSet()
        val adapter = project.service<IntellijAdapter>()
        adapter.observeProjectRoots()
        try {
            interact {
                requests.client().sendNotification {
                    val folders =
                        WorkspaceFoldersChangeEvent(
                            listOf(WorkspaceFolder(workspace.toUri().toString(), "code")),
                            emptyList(),
                        )
                    it.workspaceService.didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams(folders))
                }
                withTimeout(15_000) {
                    while (!adapter
                            .snapshots()
                            .map { it.workspace.root }
                            .toSet()
                            .containsAll(expected)
                    ) {
                        delay(30)
                    }
                }
            }
            assertEquals(expected, selectProjects(inventory, expected))
        } finally {
            if (supplied == null) workspace.toFile().deleteRecursively()
        }
    }

    private fun createCodeFixture(relativeRoots: List<String>): Path =
        Files.createTempDirectory("sarga-code-qualification-").toRealPath().also { base ->
            relativeRoots.forEach { path ->
                val project = Files.createDirectories(base.resolve(path))
                Files.writeString(
                    project.resolve("sarga.project.json"),
                    """
                    {"schemaVersion":1,"dialect":"kotlin","projects":[{"projectPath":":","directory":""}],"targets":[]}
                    """.trimIndent(),
                )
            }
        }

    private fun selectProjects(
        inventory: IntellijInventoryTree,
        expected: Set<java.net.URI>,
    ): Set<java.net.URI> {
        val picker = checkNotNull(UIUtil.findComponentOfType(inventory.component, JComboBox::class.java))
        val tree = checkNotNull(UIUtil.findComponentOfType(inventory.component, JTree::class.java))
        return (0 until picker.itemCount)
            .mapNotNull { index ->
                picker.selectedIndex = index
                val node = tree.model.root as? DefaultMutableTreeNode
                val selected = (node?.userObject as? IntellijInventoryNode)?.project
                selected?.takeIf { it.workspace.root in expected }?.let {
                    project.service<IntellijSettings>().open(it)
                    interact {
                        withTimeout(12_000) {
                            while (!withContext(Dispatchers.EDT) { hasSettingsTools() }) delay(20)
                        }
                    }
                    it.workspace.root
                }
            }.toSet()
    }

    private fun hasSettingsTools(): Boolean =
        FileEditorManager.getInstance(project).selectedFiles.filterIsInstance<SargaEditorFile>().any { file ->
            file.name == "Sarga Settings" &&
                UIUtil.findComponentsOfType(file.view, javax.swing.JButton::class.java).any { it.text == "Tools" }
        }
}
