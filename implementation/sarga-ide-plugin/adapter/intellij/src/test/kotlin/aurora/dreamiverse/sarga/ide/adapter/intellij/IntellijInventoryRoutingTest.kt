package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import java.net.URI
import java.nio.file.Files

internal class IntellijInventoryRoutingTest : IntellijSdkPlatformTestCase() {
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":game", "course", "sarga-main", "course-graph", SourceDialect.KOTLIN)
    private val snapshot =
        ProjectSnapshot(
            workspace,
            SourceDialect.KOTLIN,
            emptyList(),
            null,
            emptyList(),
            mapOf(":" to workspace.root, ":game" to workspace.root.resolve("game/")),
        )
    private val release = receipt("Course.app", "unreal.game.archive", "desktop-package")
    private val run = RunRef("run-course", release, "desktop-packaged", "editor", "2137")

    fun testProjectAndModuleNodesSendTheirActualResourceUris() {
        val root = request(IntellijInventoryNode("Course", snapshot))
        val module = request(IntellijInventoryNode("Game", snapshot, ":game"))
        assertEquals(IntellijActionSubject(resource = workspace.root), root?.subject)
        assertEquals(IntellijActionSubject(resource = workspace.root.resolve("game/")), module?.subject)
        assertEquals(workspace, module?.workspace)
    }

    fun testRemovedModuleDoesNotFallBackToTheFirstTargetOrRoot() {
        assertNull(request(IntellijInventoryNode("Removed", snapshot, ":retired")))
    }

    fun testTargetNodeUsesItsExactPublishedTargetWithoutAResourceFallback() {
        val chosen = request(IntellijInventoryNode("Course", snapshot, ":game", target))
        assertEquals(IntellijActionSubject(target = target), chosen?.subject)
        assertEquals(workspace, chosen?.workspace)
    }

    fun testPipelineNodePinsRegistrationRevisionAndOwningTarget() {
        val ref = receipt("course-artefacts.yaml", "sarga.pipeline", null)
        val pipeline = PipelineEntry(":course-artefacts", "Course assets", "1", "project", true, ref, "graph-r9")
        val chosen = request(node(IntellijInventorySelection.Pipeline(pipeline)))
        val pin =
            checkNotNull(
                chosen
                    ?.subject
                    ?.workflow
                    ?.pipeline
                    ?.request,
            )
        assertEquals(target, pin.target)
        assertEquals(ref, pin.pipeline)
        assertEquals(pipeline, pin.registration)
        assertNull(pin.stageId)
        assertNull(pin.grant)
    }

    fun testUnregisteredOrUnownedPipelineNodeCannotOpenAMatchingPipelineElsewhere() {
        val ref = receipt("course-artefacts.yaml", "sarga.pipeline", null)
        val registered = PipelineEntry(":course-artefacts", "Course assets", "1", "project", true, ref, "graph-r9")
        val missing = node(IntellijInventorySelection.Pipeline(registered.copy(ref = null)))
        val foreign = node(IntellijInventorySelection.Pipeline(registered)).copy(target = null)
        assertNull(request(missing))
        assertNull(request(foreign))
    }

    fun testStoryboardNodeKeepsItsOwnBoardRatherThanUsingTheGamePackage() {
        val board = receipt("Arrival.sarga", "sdk-storyboard", null)
        val action = request(node(IntellijInventorySelection.Storyboard(board)))
        assertEquals(
            board,
            action
                ?.subject
                ?.evidence
                ?.storyboard
                ?.board,
        )
        assertNull(
            action
                ?.subject
                ?.evidence
                ?.storyboard
                ?.shotId,
        )
    }

    fun testAssetAndResultNodesUseDifferentOperationsOnTheSameExactReceipt() {
        val asset = receipt("Beacon.uasset", "sarga.unreal.content", "beacon")
        val selectedAsset = request(node(IntellijInventorySelection.Asset(asset)))
        val selectedResult = request(node(IntellijInventorySelection.Result(asset)))
        assertEquals(IntellijEvidenceSelection(asset = asset), selectedAsset?.subject?.evidence)
        assertEquals(IntellijEvidenceSelection(result = asset), selectedResult?.subject?.evidence)
        assertEquals(workspace, selectedAsset?.workspace)
        assertEquals(workspace, selectedResult?.workspace)
    }

    fun testCaseAndSuiteRowsKeepTheirExactTestAndActionScope() {
        val test = TestCaseRef("beacon-arrival", "Arrival", target, listOf("editor"), null)
        for (suite in listOf(false, true)) {
            val selection = request(node(IntellijInventorySelection.Test(test, suite)))
            assertEquals(IntellijContextTestSelection(test, suite = suite), selection?.subject?.workflow?.test)
        }
    }

    fun testRunAndOperationRowsKeepDistinctSdkIdentities() {
        val selected = request(node(IntellijInventorySelection.Run(run)))
        val progress = request(node(IntellijInventorySelection.Operation("sdk-build-a9")))
        assertEquals(IntellijWorkflowSelection(run = run), selected?.subject?.workflow)
        assertEquals(IntellijWorkflowSelection(operationId = "sdk-build-a9"), progress?.subject?.workflow)
    }

    fun testProjectViewOfTheOpenFileDoesNotUseAnEditorCaretEvenWhenTheEditorIsActive() =
        withFile("Course.sarga") { file ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            editor.caretModel.moveToOffset(6)
            val picked = IntellijActionAnchor.capture(event(file, ActionPlaces.PROJECT_VIEW_POPUP))
            assertEquals(file, picked?.file)
            assertNull(picked?.source)
            val query = interact { picked?.request(requests) }
            assertEquals(file.toNioPath().toUri(), query?.subject?.resource)
            assertNull(query?.subject?.source)
        }

    fun testEditorPopupPinsItsPublishedSelectionAndRejectsAnEditedBuffer() =
        withFile("Course.sarga") { file ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            editor.selectionModel.setSelection(4, 10)
            val anchor = checkNotNull(IntellijActionAnchor.capture(event(file, ActionPlaces.EDITOR_POPUP)))
            val source = checkNotNull(anchor.source)
            assertSame(editor.document, source.document)
            assertEquals(Range(4, 10), source.range)
            assertTrue(anchor.stillCurrent())
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, "// changed\n") }
            assertFalse(anchor.stillCurrent())
        }

    fun testEditorPopupForAnotherDocumentCannotAccidentallyCaptureTheCurrentCaret() =
        withFile("Course.sarga") { file ->
            val sibling = Files.writeString(file.toNioPath().resolveSibling("Other.sarga"), "val other = 1\n")
            val second = checkNotNull(VfsUtil.findFile(sibling, true))
            val anchor = checkNotNull(IntellijActionAnchor.capture(event(second, ActionPlaces.EDITOR_POPUP)))
            assertEquals(second, anchor.file)
            assertNull(anchor.source)
        }

    fun testEditorPopupForKotlinDoesNotAcquireASargaSourceSpan() =
        withFile("Course.kt") { file ->
            val anchor = checkNotNull(IntellijActionAnchor.capture(event(file, ActionPlaces.EDITOR_POPUP)))
            assertSame(file, anchor.file)
            assertNull(anchor.source)
        }

    fun testExplicitInventorySelectionTakesPrecedenceOverTheUnrelatedOpenEditor() =
        withFile("Course.sarga") { file ->
            val node = node(IntellijInventorySelection.Run(run))
            val anchor = checkNotNull(IntellijActionAnchor.capture(event(file, ActionPlaces.EDITOR_POPUP, node)))
            assertSame(node, anchor.node)
            assertNull(anchor.source)
            assertEquals(run, interact { anchor.request(requests) }?.subject?.workflow?.run)
        }

    fun testNonLocalAndAbsentFilesCannotCreateANativeContext() {
        assertNull(
            IntellijActionAnchor.capture(event(LightVirtualFile("remote.sarga"), ActionPlaces.PROJECT_VIEW_POPUP)),
        )
        assertNull(IntellijActionAnchor.capture(event(null, ActionPlaces.EDITOR_POPUP)))
    }

    fun testAuthoredPipelineActionStaysBoundToTheSavedDefinitionBytes() =
        withFile("course-artefacts.yaml") { file ->
            val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            val source = interact { IntellijPipelineDefinitions.savedSource(file) }
            val anchor = IntellijActionAnchor(file, null, workspace, pipelineDefinition = source)
            assertEquals(source, interact { anchor.request(requests) }?.subject?.workflow?.pipelineSource)
            assertTrue(anchor.stillCurrent())
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, "# editing\n") }
            assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(editor.document))
            assertFalse(anchor.stillCurrent())
        }

    private fun request(node: IntellijInventoryNode): IntellijActionSelection? =
        interact { IntellijActionAnchor(null, node, workspace).request(requests) }

    private fun node(selection: IntellijInventorySelection) =
        IntellijInventoryNode(
            "Course",
            snapshot,
            target = target,
            entry = IntellijInventoryEntry("Course", null, selection),
        )

    private fun receipt(
        name: String,
        format: String,
        id: String?,
    ) = ArtefactRef(workspace.root.resolve(name), format, "digest-$name", target, "Course", null, receiptId = id)

    private fun event(
        file: VirtualFile?,
        place: String,
        node: IntellijInventoryNode? = null,
    ): AnActionEvent {
        val context = SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project)
        if (file != null) context.add(CommonDataKeys.VIRTUAL_FILE, file)
        if (node != null) context.add(inventoryNodeKey, node)
        FileEditorManager.getInstance(project).selectedTextEditor?.let { context.add(CommonDataKeys.EDITOR, it) }
        return AnActionEvent.createFromDataContext(place, null, context.build())
    }

    private fun withFile(
        name: String,
        use: (VirtualFile) -> Unit,
    ) {
        val saved = if (name.endsWith(".yaml")) "pipeline:\n  id: course-artefacts\n" else "val beacon = 1\n"
        val directory = Files.createTempDirectory("sarga-intellij-anchor-").toRealPath()
        val path = Files.writeString(directory.resolve(name), saved)
        val root = checkNotNull(VfsUtil.findFile(directory, true))
        val file = checkNotNull(VfsUtil.findFile(path, true))
        ModuleRootModificationUtil.addContentRoot(module, root)
        val editors = FileEditorManager.getInstance(project)
        val editor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true))
        try {
            use(file)
        } finally {
            WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(saved) }
            editors.closeFile(file)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
            }
            directory.toFile().deleteRecursively()
        }
    }
}
