package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijBuildHierarchyViewTest : IntellijSdkPlatformTestCase() {
    fun testOpensBeaconCourseAndFollowsItsDeclaredProducerAndPipeline() {
        val root = Files.createTempDirectory("sarga-intellij-beacon-hierarchy-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        val inventory = IntellijInventoryTree(project)
        val editor = FileEditorManager.getInstance(project)
        try {
            writeBeaconProject(root)
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            adapter.projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
            val tree = checkNotNull(UIUtil.findComponentOfType(inventory.component, Tree::class.java))
            val pipeline = openBranch(tree, "Pipelines")
            val packageNode = openBranch(tree, "beacon-package", pipeline)
            val assembly = openBranch(tree, "beacon-course", packageNode)
            await { findNode(tree, "beacon-prop", assembly) != null }
            val bounds = checkNotNull(tree.getPathBounds(TreePath(assembly.path)))
            tree.dispatchEvent(
                MouseEvent(
                    tree,
                    MouseEvent.MOUSE_CLICKED,
                    0,
                    0,
                    bounds.x + 5,
                    bounds.y + 3,
                    1,
                    false,
                    MouseEvent.BUTTON1,
                ),
            )
            val file = editor.selectedFiles.filterIsInstance<SargaEditorFile>().single()
            val view = file.view as IntellijBuildHierarchyView
            assertTrue(labels(view).contains(":assemblies:beacon-course:main"))
            navigate(view, "beacon-prop")
            assertTrue(labels(view).contains(":components:beacon:main"))
            navigate(view, "beacon-content")
            navigate(view, "beacon-package")
            assertTrue(labels(view).contains(":beacon-package"))
        } finally {
            editor.openFiles
                .filterIsInstance<SargaEditorFile>()
                .filter { it.view is IntellijBuildHierarchyView }
                .forEach(editor::closeFile)
            Disposer.dispose(inventory)
            adapter.projectChanged(ProjectChange(root.toUri(), null, false))
            UIUtil.dispatchAllInvocationEvents()
            root.toFile().deleteRecursively()
        }
    }

    private fun openBranch(
        tree: Tree,
        title: String,
        parent: DefaultMutableTreeNode? = null,
    ): DefaultMutableTreeNode {
        await { findNode(tree, title, parent) != null }
        val node = checkNotNull(findNode(tree, title, parent))
        tree.expandPath(TreePath(node.path))
        return node
    }

    private fun findNode(
        tree: Tree,
        title: String,
        parent: DefaultMutableTreeNode?,
    ): DefaultMutableTreeNode? =
        (parent ?: tree.model.root as DefaultMutableTreeNode)
            .children()
            .toList()
            .filterIsInstance<DefaultMutableTreeNode>()
            .firstOrNull { it.toString() == title }

    private fun navigate(
        view: IntellijBuildHierarchyView,
        label: String,
    ) {
        UIUtil.findComponentsOfType(view, ActionLink::class.java).single { it.text == label }.doClick()
    }

    private fun labels(view: IntellijBuildHierarchyView) =
        UIUtil.findComponentsOfType(view, JBLabel::class.java).map {
            it.text
        }

    private fun await(condition: () -> Boolean) =
        interact {
            withTimeout(12_000) {
                while (!withContext(Dispatchers.EDT) { condition() }) delay(25)
            }
        }

    private fun writeBeaconProject(root: Path) {
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"Beacon Course\"\n")
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{"schemaVersion":1,"dialect":"kotlin","projects":[{"projectPath":":","directory":""}],"targets":[]}""",
        )
        Files.writeString(
            root.resolve("sarga.run.json"),
            """
            {
              "pipelines":[{"id":":beacon-package","source":"beacon-package.yaml"}],
              "operations":[
                {"role":"component","declaration":{"task":":beacon-prop","modelTarget":":components:beacon:main"}},
                {"role":"assembly","declaration":{
                  "task":":beacon-content","modelTarget":":assemblies:beacon-course:main",
                  "inputs":[{"source":{"kind":"executionArtifact","ref":{"producer":":beacon-prop"}}}]
                }}
              ]
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("beacon-package.yaml"),
            "pipeline: beacon-package\nsteps: [{id: beacon-course, assembly: beacon-content}]\n",
        )
    }
}
