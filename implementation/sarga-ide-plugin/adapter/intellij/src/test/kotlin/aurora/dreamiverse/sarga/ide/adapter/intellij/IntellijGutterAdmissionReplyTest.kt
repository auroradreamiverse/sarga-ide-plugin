package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiManager
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijGutterAdmissionReplyTest : IntellijNativeReplyTestCase() {
    private val sourcePath = Path.of("src", "main", "sarga", "example", "Course.sarga")
    private val entries get() = project.service<IntellijEntryGutter>()

    fun testGutterPinsOnlySdkLocationsInTheExactAuthoredDocument() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val text = document.text
            val start = text.indexOf("class ").takeIf { it >= 0 } ?: text.indexOfFirst { !it.isWhitespace() }
            val location = SourceSpan(file.toNioPath().toUri(), 1, Range(start, start + 1), runSourceDigest(text))
            val debugDeclaration =
                SourceRunEntry(
                    ":course-play",
                    "example.Course",
                    location,
                    true,
                    true,
                    true,
                )
            val issue = Diagnostic("RUN_NOT_AVAILABLE", "error", "Publish the playable entry.", null, null, null)
            val run =
                IntellijActionCandidate(
                    "Selected Course",
                    owner,
                    null,
                    null,
                    ":course-play",
                    null,
                    "client",
                    false,
                    null,
                    null,
                    null,
                    null,
                    location,
                )
            val operation =
                run.copy(
                    entryId = ":generate-preview",
                    role = null,
                    nativeEntryLocation = null,
                    sourceEntry = debugDeclaration.copy(selector = ":generate-preview"),
                )
            val debug = run.copy(sourceEntry = debugDeclaration, nativeEntryLocation = null)
            val rejected =
                listOf(
                    run.copy(entryId = null),
                    run.copy(target = null),
                    run.copy(diagnostic = issue),
                    run.copy(nativeEntryLocation = null),
                    run.copy(nativeEntryLocation = location.copy(uri = location.uri.resolve("Other.sarga"))),
                    run.copy(nativeEntryLocation = location.copy(range = Range(text.length, text.length))),
                    run.copy(nativeEntryLocation = location.copy(range = Range(text.length + 2, text.length + 3))),
                    run.copy(
                        nativeEntryLocation = location.copy(uri = location.uri.resolve("Owner.sarga")),
                        sourceEntry = debugDeclaration,
                    ),
                )
            val actions =
                listOf(
                    IntellijContextualAction("game.run", "Run Game", rejected + run, null),
                    IntellijContextualAction("game.debug", "Debug Game", listOf(debug), null),
                    IntellijContextualAction(
                        "source.run-declared-operation",
                        "Run Declared Operation",
                        listOf(operation),
                        null,
                    ),
                    IntellijContextualAction("source.build-run-entry", "Run Plan Entry", listOf(debug), issue),
                    IntellijContextualAction("results.preview", "Preview", listOf(debug), null),
                )
            reply(owner, document, actions, location)
            assertEmpty(entries.entries(file, document))
            val visible = awaitEntries(file, document)
            assertEquals(
                listOf("Run Game" to false, "Debug Game" to true, "Run Declared Operation" to false),
                visible.map { it.title to it.debug },
            )
            assertEquals(listOf(":course-play", ":course-play", ":generate-preview"), visible.map { it.entry.entry })
            val pin = IntellijRunSourcePin.from(location.uri, text, Range(start, start))
            assertTrue(visible.all { it.entry.source == pin && it.entry.root == owner.workspace.root })
            assertEquals(visible, entries.entries(file, document))
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            IntellijRunLineMarkers().collectSlowLineMarkers(listOf(psi), markers)
            assertEquals(start, markers.single().startOffset)
            assertEquals("Run or Debug Sarga Entry", markers.single().lineMarkerTooltip)
        }

    fun testGutterDoesNotTreatAProviderRejectionAsAnEligibleAuthoredRun() =
        withSource { file, document, snapshot ->
            val owner = checkNotNull(snapshot.active)
            val span = SourceSpan(file.toNioPath().toUri(), 1, Range(0, 0), runSourceDigest(document.text))
            val first =
                IntellijActionContext(
                    IntellijActionScope(owner.workspace, span.uri, null, owner.module, owner),
                    emptyList(),
                )
            val replied = kotlinx.coroutines.CompletableDeferred<Unit>()
            nativeReply("actionContext", first) { payload ->
                val selection = decode<IntellijActionSelection>(payload)
                assertEquals(owner.workspace, selection.workspace)
                replied.complete(Unit)
            }
            assertEmpty(entries.entries(file, document))
            interact { withTimeout(12_000) { replied.await() } }
            assertEmpty(entries.entries(file, document))
            val psi = checkNotNull(PsiManager.getInstance(project).findFile(file))
            val markers = mutableListOf<LineMarkerInfo<*>>()
            IntellijRunLineMarkers().collectSlowLineMarkers(listOf(psi), markers)
            assertEmpty(markers)
        }

    private fun reply(
        owner: TargetRef,
        document: Document,
        actions: List<IntellijContextualAction>,
        span: SourceSpan,
    ) {
        val scope = IntellijActionScope(owner.workspace, span.uri, span, owner.module, owner)
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            val selection = decode<IntellijActionSelection>(it)
            assertEquals(owner.workspace, selection.workspace)
            val source = checkNotNull(selection.subject.source)
            assertEquals(span.uri, source.uri)
            assertEquals(Range(0, document.textLength), source.range)
        }
    }

    private fun awaitEntries(
        file: VirtualFile,
        document: Document,
    ): List<IntellijGutterEntry> =
        interact {
            withTimeout(12_000) {
                var offered = emptyList<IntellijGutterEntry>()
                while (offered.isEmpty()) {
                    offered = withContext(Dispatchers.EDT) { entries.entries(file, document) }
                    if (offered.isEmpty()) delay(20)
                }
                offered
            }
        }

    private fun withSource(run: (VirtualFile, Document, ProjectSnapshot) -> Unit) {
        val original = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT").resolve(sourcePath)
        val root = Files.createTempDirectory("sarga-gutter-course-").toRealPath()
        val path = root.resolve("Course.sarga")
        Files.copy(original, path)
        val folder = checkNotNull(VfsUtil.findFile(root, true))
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        val ref = TargetRef(workspace, ":course", "course", "sdk", "graph-r1", SourceDialect.KOTLIN)
        val model =
            TargetModel(
                ref,
                listOf(root.toUri()),
                emptyList(),
                emptyList(),
                emptyList(),
                CapabilitySet(emptySet(), emptyMap(), "registered"),
            )
        val selected = ProjectSnapshot(workspace, ref.dialect, listOf(model), ref, emptyList())
        val adapter = project.service<IntellijAdapter>()
        val editors = FileEditorManager.getInstance(project)
        ModuleRootModificationUtil.addContentRoot(module, folder)
        try {
            adapter.projectChanged(ProjectChange(workspace.root, selected, false))
            UIUtil.dispatchAllInvocationEvents()
            val editor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true))
            run(file, editor.document, selected)
        } finally {
            editors.closeFile(file)
            adapter.projectChanged(ProjectChange(workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
            }
            Files.delete(path)
            Files.delete(root)
        }
    }
}
