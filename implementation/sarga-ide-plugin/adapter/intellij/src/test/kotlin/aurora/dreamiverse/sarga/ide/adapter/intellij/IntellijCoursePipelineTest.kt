package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijCoursePipelineTest : IntellijSdkPlatformTestCase() {
    fun testReopensTheGeneratedDescriptorAndReviewsItAsThePackageInput() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-course-pipeline-").toRealPath()
        try {
            copyCourseFixtureWithPlans(source, scratch)
            reviewPipelineInputs(scratch)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun reviewPipelineInputs(scratch: Path) {
        val snapshot = importedProject(scratch, "course")
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val workspace = snapshot.workspace
        val root = checkNotNull(VfsUtil.findFile(Path.of(workspace.root), true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()

        val pipeline = registeredPipeline(target)
        val graph = readGraph(target, pipeline)
        val descriptorStage = graph.nodes.single { it.id == "descriptor" }.label
        val packageStage = graph.nodes.single { it.id == "package" }.label
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        val creative = project.service<IntellijCreativeViews>()
        var packageReview: String? = null
        val previous =
            TestDialogManager.setTestDialog { message ->
                when {
                    message.startsWith("Discover the SDK pipelines") -> {
                        Messages.YES
                    }

                    message.startsWith("Open ${pipeline.name} at") -> {
                        Messages.YES
                    }

                    message.startsWith("Run $descriptorStage at") -> {
                        Messages.YES
                    }

                    message.startsWith("Run $packageStage at") -> {
                        packageReview = message
                        Messages.NO
                    }

                    else -> {
                        error("Unexpected Course pipeline prompt: $message")
                    }
                }
            }
        try {
            val descriptor = generateAndOpenDescriptor(creative, root, pipeline, descriptorStage, target, window)
            val stage = checkNotNull(descriptor.metadata["stageId"])
            val revision = checkNotNull(descriptor.metadata["workflowGraphRevision"])
            val selected =
                PipelineRequest(
                    target,
                    checkNotNull(pipeline.ref),
                    stage,
                    emptyList(),
                    null,
                    null,
                    pipeline,
                    graphRevision = revision,
                )
            interact { creative.pipelineResults(selected) }
            val results = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Results for $stage", results.displayName)
            val tree = checkNotNull(UIUtil.findComponentOfType(results.component, Tree::class.java))
            val nodes = tree.model.root as DefaultMutableTreeNode
            val visible =
                nodes.depthFirstEnumeration().toList().mapNotNull {
                    (it as DefaultMutableTreeNode).userObject as? IntellijResultRow
                }
            assertEquals(listOf(descriptor.ref.receiptId), visible.map { it.artefact.ref.receiptId })
            assertEquals(
                descriptor.ref.identity,
                visible
                    .single()
                    .artefact.ref.identity,
            )
            assertEquals(revision, visible.single().artefact.metadata["workflowGraphRevision"])
            val before = interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet()
            selectStage(pipeline, packageStage)
            select("Saved input for project") { labels ->
                labels.single { it.contains(descriptor.ref.identity) && it.endsWith(descriptor.ref.uri.toString()) }
            }
            interact(180_000) { creative.pipeline(root, run = true) }

            val pinnedInput = "project · ${descriptor.ref.receiptId} · ${descriptor.ref.identity}"
            assertTrue(checkNotNull(packageReview).contains(pinnedInput))
            val after = interact { readSavedArtefacts(requests, target) }.map { it.ref.receiptId }.toSet()
            assertEquals(before, after)
        } finally {
            TestDialogManager.setTestDialog(previous)
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun registeredPipeline(target: TargetRef): PipelineEntry =
        interact {
            val grant = graphApproval(target, "pipeline.discover")
            val query = PipelineQuery(target, ":course-artefacts", null, grant)
            requests.query<Page<PipelineEntry>>(query, SargaWorkflowServer::pipelines).items.single()
        }

    private fun readGraph(
        target: TargetRef,
        pipeline: PipelineEntry,
    ): PipelineGraph =
        interact(180_000) {
            val grant = graphApproval(target, "pipeline.inspect")
            val selection =
                PipelineRequest(target, checkNotNull(pipeline.ref), null, emptyList(), null, grant, pipeline)
            requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph)
        }

    private fun graphApproval(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review Course pipeline")

    private fun generateAndOpenDescriptor(
        creative: IntellijCreativeViews,
        root: VirtualFile,
        pipeline: PipelineEntry,
        stage: String,
        target: TargetRef,
        window: ToolWindow,
    ): ArtefactView {
        selectStage(pipeline, stage)
        var opened = ""
        select("Open Pipeline Stage Receipt") { labels ->
            labels.single { it.startsWith("descriptor · project ·") }.also { opened = it }
        }
        interact(240_000) { creative.pipeline(root, run = true) }

        val receiptId = opened.split(" · ")[2]
        val descriptor = interact { readSavedArtefacts(requests, target) }.single { it.ref.receiptId == receiptId }
        val path = Path.of(descriptor.ref.uri)
        assertEquals("Course.uproject", path.fileName.toString())
        assertTrue(Files.isRegularFile(path))
        assertTrue(descriptor.isAvailable())
        assertTrue(opened.endsWith(descriptor.ref.identity))
        val receipt = checkNotNull(window.contentManager.selectedContent)
        assertEquals("project", receipt.displayName)
        val text = checkNotNull(UIUtil.findComponentOfType(receipt.component, JBTextArea::class.java))
        assertTrue(text.text.contains(descriptor.ref.identity))
        assertFalse(text.isEditable)
        return descriptor
    }

    private fun selectStage(
        pipeline: PipelineEntry,
        stage: String,
    ) {
        select("Sarga Pipeline") { labels -> labels.single { it.startsWith(pipeline.name + " ·") } }
        select("Pipeline Execution Scope") { stage }
    }
}
