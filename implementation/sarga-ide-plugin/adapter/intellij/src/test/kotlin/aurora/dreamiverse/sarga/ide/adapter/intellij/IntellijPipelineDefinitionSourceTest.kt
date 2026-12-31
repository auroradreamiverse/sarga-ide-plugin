package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class IntellijPipelineDefinitionSourceTest : BasePlatformTestCase() {
    private val worker = CoroutineScope(Dispatchers.Default)
    private lateinit var root: Path
    private val pipeline =
        """
        pipeline: acting-preview
        steps:
          - id: preview
            component: acting-preview
            outputs:
              frames: {path: build/results/acting-preview}
        """.trimIndent() + "\n"

    override fun setUp() {
        super.setUp()
        root = Files.createTempDirectory("sarga-pipeline-source").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
    }

    override fun tearDown() {
        try {
            worker.cancel()
            if (::root.isInitialized) root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    fun testSavedPipelineActionsPinTheProviderToExactYAMLAndSargaBytes() {
        val yaml = saved("acting-preview.YAML", pipeline)
        val sarga = saved("acting-preview.sarga", "val previewName: String = \"acting-preview\"\n")

        listOf(yaml, sarga).forEach { file ->
            val selected = fixture { IntellijPipelineDefinitions.savedSource(file) }
            val path = file.toNioPath()
            val sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
            assertEquals(path.toUri(), selected.uri)
            assertEquals(HexFormat.of().formatHex(sha), selected.contentDigest)
            assertTrue(IntellijActionAnchor(file, null, null, pipelineDefinition = selected).stillCurrent())
        }
    }

    fun testUnsavedPipelineIsRejectedBeforeInspectionAndCanBeReopenedAfterSave() {
        val yaml = saved("acting-preview.yml", pipeline)
        val docs = FileDocumentManager.getInstance()
        val document = checkNotNull(docs.getDocument(yaml))
        val before = fixture { IntellijPipelineDefinitions.savedSource(yaml) }
        val anchor = IntellijActionAnchor(yaml, null, null, pipelineDefinition = before)
        val changed = pipeline.replace("acting-preview", "acting-review")
        WriteCommandAction.runWriteCommandAction(project) { document.setText(changed) }

        assertFalse(anchor.stillCurrent())
        val rejected = fixture { runCatching { IntellijPipelineDefinitions.savedSource(yaml) }.exceptionOrNull() }
        assertEquals("Save the pipeline definition before opening its actions.", rejected?.message)
        assertEquals(pipeline, Files.readString(yaml.toNioPath()))
        WriteCommandAction.runWriteCommandAction(project) { docs.saveDocument(document) }
        val after = fixture { IntellijPipelineDefinitions.savedSource(yaml) }
        assertEquals(before.uri, after.uri)
        assertFalse(before.contentDigest == after.contentDigest)
        assertEquals(changed, Files.readString(yaml.toNioPath()))
    }

    fun testPipelineSelectionRejectsAnInMemoryBufferDirectoryAndOtherFileTypes() {
        val directory = checkNotNull(VfsUtil.findFile(Files.createDirectory(root.resolve("pipelines.yml")), true))
        val unrelated = saved("sarga.project.json", "{}")
        val transient = LightVirtualFile("acting-preview.yaml", pipeline)

        listOf(directory, unrelated, transient).forEach { file ->
            assertFalse(IntellijPipelineDefinitions.supports(file))
            val error = fixture { runCatching { IntellijPipelineDefinitions.savedSource(file) }.exceptionOrNull() }
            assertEquals("Select a saved Sarga or YAML pipeline definition.", error?.message)
        }
    }

    fun testRemovedSavedDefinitionCannotBeReusedFromAnOldVirtualFile() {
        val yaml = saved("acting-preview.yaml", pipeline)
        val before: PipelineSourceSelection = fixture { IntellijPipelineDefinitions.savedSource(yaml) }
        val action = IntellijActionAnchor(yaml, null, null, pipelineDefinition = before)
        WriteCommandAction.runWriteCommandAction(project) { yaml.delete(this) }
        assertFalse(action.stillCurrent())
        assertFalse(Files.exists(Path.of(before.uri)))
    }

    fun testReopeningASavedYamlGraphReusesTheNativePipelinesContent() {
        val windows = ToolWindowManager.getInstance(project)
        val previous = windows.getToolWindow("Sarga")
        val window = previous ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            val yaml = saved("acting-preview.yaml", pipeline)
            val source = fixture { IntellijPipelineDefinitions.savedSource(yaml) }
            val workspace = WorkspaceRef("acting", root.toUri(), 1)
            val target = TargetRef(workspace, ":", "preview", "sarga", source.contentDigest, SourceDialect.KOTLIN)
            val ref = ArtefactRef(source.uri, "yaml", source.contentDigest, target, null, null)
            val entry =
                PipelineEntry(
                    ":acting-preview",
                    "acting-preview",
                    "",
                    "acting-preview.yaml",
                    true,
                    ref,
                    source.contentDigest,
                )
            val request = PipelineRequest(target, ref, null, emptyList(), null, null, entry, authoredPreview = true)
            fixture { project.service<IntellijPipelinesView>().show(request, pipeline, run = false) }
            val selected = checkNotNull(window.contentManager.selectedContent)
            val legend =
                UIUtil
                    .findComponentsOfType(
                        selected.component,
                        JBLabel::class.java,
                    ).mapNotNull { it.toolTipText }
            assertTrue(
                legend.containsAll(
                    listOf(
                        "Waiting for the stage to start",
                        "Running",
                        "Succeeded",
                        "Reused cached output",
                        "Failed",
                        "Blocked by a dependency",
                        "Cancelled",
                    ),
                ),
            )
            fixture { project.service<IntellijPipelinesView>().show(request, pipeline, run = false) }
            assertSame(selected, window.contentManager.selectedContent)
            assertEquals(1, window.contentManager.contents.count { it.displayName == entry.name })
            val panel = selected.component
            window.contentManager.removeContent(selected, true)
            fixture { project.service<IntellijPipelinesView>().show(request, pipeline, run = false) }
            val reopened = checkNotNull(window.contentManager.selectedContent)
            assertNotSame(selected, reopened)
            assertSame(panel, reopened.component)
            window.contentManager.removeContent(reopened, true)
        } finally {
            if (previous == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun saved(
        name: String,
        text: String,
    ): VirtualFile = checkNotNull(VfsUtil.findFile(Files.writeString(root.resolve(name), text), true))

    private fun <T> fixture(block: suspend () -> T): T =
        PlatformTestUtil.waitForFuture(worker.future { block() }, 15_000)
}
