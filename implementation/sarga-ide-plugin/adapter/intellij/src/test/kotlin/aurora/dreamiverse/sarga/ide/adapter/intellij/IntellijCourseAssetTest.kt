package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

internal class IntellijCourseAssetTest : IntellijSdkPlatformTestCase() {
    fun testBeaconImportAndReimportReviewTheExactSourceProjectAndPriorReceipt() {
        val course = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val asset = environmentPath("SARGA_INTELLIJ_COURSE_ASSET_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-course-asset-").toRealPath()
        try {
            copyAssetProject(course, asset, scratch)
            verifyContextualImport(scratch)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun copyAssetProject(
        course: Path,
        asset: Path,
        scratch: Path,
    ) {
        copyFixtureInputs(course, scratch)
        for (name in listOf(
            "sarga.project.json",
            "sarga.run.json",
            "course-artefacts.yaml",
            "Beacon.blend",
            "blender-package.local.properties",
        )) {
            Files.copy(asset.resolve(name), scratch.resolve(name), REPLACE_EXISTING)
        }
        asset.resolve("src").toFile().copyRecursively(scratch.resolve("src").toFile(), overwrite = true)
        asset.resolve("build/plans").toFile().copyRecursively(scratch.resolve("build/plans").toFile())
    }

    private fun verifyContextualImport(root: Path) {
        val snapshot = importedProject(root, "Course asset")
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val file = checkNotNull(VfsUtil.findFile(root, true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val descriptor = prepareStage(target, "descriptor", "project")
        val source = prepareStage(target, "source", "asset")
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            val before = packageReceipts(target)
            reviewRecipe(file, target, source, "import", Messages.NO, listOf(source, descriptor))
            assertEquals(before, packageReceipts(target))
            reviewRecipe(file, target, source, "import", Messages.YES, listOf(source, descriptor))
            val imported = (packageReceipts(target) - before).single()
            verifyPackage(window, imported, listOf(source, descriptor))

            reviewRecipe(file, target, imported, "reimport", Messages.YES, listOf(source, descriptor, imported))
            val reimported = (packageReceipts(target) - before - imported).single()
            verifyPackage(window, reimported, listOf(source, descriptor, imported))
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun prepareStage(
        target: TargetRef,
        stage: String,
        output: String,
    ): ArtefactRef =
        interact(180_000) {
            val query = PipelineQuery(target, ":course-artefacts", null, grant(target, "pipeline.discover"))
            val entry = requests.query<Page<PipelineEntry>>(query, SargaWorkflowServer::pipelines).items.single()
            val selection =
                PipelineRequest(
                    target,
                    checkNotNull(entry.ref),
                    null,
                    emptyList(),
                    null,
                    grant(target, "pipeline.inspect"),
                    entry,
                )
            val graph = requests.query<PipelineGraph>(selection, SargaWorkflowServer::pipelineGraph)
            val reviewed =
                selection.copy(
                    stageId = stage,
                    graphRevision = graph.revision,
                    grant = grant(target, "pipeline.stage"),
                )
            val run =
                requests.run<PipelineRun>(
                    "Prepare Course $stage",
                    reviewed,
                    send = SargaWorkflowServer::runPipeline,
                )
            run.receiptLineage.single { it.stageId == stage && it.outputId == output }.receipt
        }

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review Course native asset fixture")

    private fun packageReceipts(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target) }
            .filter { it.metadata["workflowOutputId"] == "content" && "nativeAsset" in it.metadata }
            .map { it.ref }
            .toSet()

    private fun reviewRecipe(
        file: VirtualFile,
        target: TargetRef,
        source: ArtefactRef,
        action: String,
        answer: Int,
        inputs: List<ArtefactRef>,
    ) {
        val entry = interact { requests.query<AssetView>(source, SargaWorkflowServer::asset) }
        val recipe = entry.recipes.single { it.action == action && it.prerequisites.isEmpty() }
        val native = checkNotNull(recipe.native)
        val term = entry.metadata.getValue("name")
        val search =
            interact {
                requests.query<Page<AssetView>>(AssetQuery(target, term, null, null, null), SargaWorkflowServer::assets)
            }
        val match = search.items.singleOrNull { it.asset.receiptId == source.receiptId }
        assertNotNull("Search for $term returned ${search.items.map { it.metadata["name"] }}", match)
        val selected = checkNotNull(match).asset
        assertEquals(source.identity, selected.identity)
        val input =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Asset name or path", prompt)
                term
            }
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains("${recipe.id} · ${recipe.revision}"))
                assertTrue(message.contains("Destination · ${native.packagePath}"))
                inputs.forEach { assertTrue(message.contains("${it.receiptId} · ${it.identity}")) }
                asked = true
                answer
            }
        try {
            select("Sarga Asset") { labels -> labels.single { it.endsWith(selected.uri.toString()) } }
            select("SDK Asset Recipe") { labels -> labels.single { it.startsWith(recipe.id + " ·") } }
            interact(240_000) { project.service<IntellijCreativeViews>().asset(file, convert = true) }
            assertTrue("The adapter asked before submitting the selected native recipe.", asked)
        } finally {
            TestDialogManager.setTestInputDialog(input)
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun verifyPackage(
        window: ToolWindow,
        output: ArtefactRef,
        inputs: List<ArtefactRef>,
    ) {
        val panel = checkNotNull(window.contentManager.selectedContent)
        assertEquals("Converted Asset", panel.displayName)
        val view = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
        assertFalse(view.isEditable)
        assertTrue(view.text.contains(output.identity))
        val asset = interact { requests.query<AssetView>(output, SargaWorkflowServer::asset) }
        val metadata = wireJson.fromJson(asset.metadata.getValue("nativeAsset"), Map::class.java)
        assertEquals("/Game/Props/Beacon/StaticMeshes/Beacon", metadata["packagePath"])
        val dependencies = checkNotNull(asset.provenance).dependencies.associate { it.receiptId to it.digest }
        assertEquals(inputs.associate { checkNotNull(it.receiptId) to it.identity }, dependencies)
        assertTrue(Files.size(Path.of(output.uri).resolve("sarga-unreal-content.json")) > 0L)
    }
}
