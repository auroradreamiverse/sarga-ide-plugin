package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import javax.swing.JButton

internal class IntellijEvidenceNavigationTest : IntellijSdkPlatformTestCase() {
    private val views get() = project.service<IntellijEvidenceViews>()
    private val editors get() = FileEditorManager.getInstance(project)

    fun testReceiptSourceNavigatesToItsAttestedOffset() =
        withSource { path, text ->
            val start = text.indexOf("Beacon")
            interact { views.source(path.toUri(), sourceSpan(path, text, start)) }
            val editor = checkNotNull(editors.selectedTextEditor)
            assertEquals(text, editor.document.text)
            assertEquals(start, editor.caretModel.offset)
        }

    fun testChangedSavedSourceOpensWithoutApplyingTheOldOffset() =
        withSource { path, text ->
            val previous = "// Removed since the build\n$text"
            interact { views.source(path.toUri(), sourceSpan(path, previous, previous.indexOf("Beacon"))) }
            val editor = checkNotNull(editors.selectedTextEditor)
            assertEquals(text, editor.document.text)
            assertEquals(0, editor.caretModel.offset)
        }

    fun testUnsavedSourceKeepsItsOwnCaretAndDoesNotSaveTheOverlay() =
        withSource { path, text ->
            val file = checkNotNull(VfsUtil.findFile(path, true))
            val editor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true))
            val overlay = "// changed in editor\n"
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, overlay) }
            editor.caretModel.moveToOffset(2)
            interact { views.source(path.toUri(), sourceSpan(path, text, text.indexOf("Beacon"))) }
            assertSame(editor, editors.selectedTextEditor)
            assertEquals(overlay + text, editor.document.text)
            assertEquals(2, editor.caretModel.offset)
            assertEquals(text, Files.readString(path))
            WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(text) }
        }

    fun testSourceNavigationRejectsNonlocalUrisWithoutChangingTheEditor() {
        val uri = URI("sarga://receipts/course/Beacon.sarga")
        val failure =
            interact { runCatching { views.source(uri, SourceSpan(uri, 10, Range(0, 0), "digest")) }.exceptionOrNull() }
        assertEquals("The Sarga SDK did not return a local source.", failure?.message)
        assertEmpty(editors.openFiles.toList())
    }

    fun testSourceNavigationReportsRemovedFiles() =
        withSource { path, text ->
            val selected = sourceSpan(path, text, text.indexOf("Beacon"))
            Files.delete(path)
            val failure = interact { runCatching { views.source(path.toUri(), selected) }.exceptionOrNull() }
            assertEquals("The producing source is no longer available.", failure?.message)
            assertEmpty(editors.openFiles.toList())
        }

    fun testAttachedSourceArchiveListsOnlySourcesAndOpensTheExactSelectedEntry() =
        withArchive { archive ->
            select("Open Attached Source") { labels ->
                assertEquals(listOf("course/Beacon.sarga", "course/Lighting.kt", "course/Preview.java"), labels)
                labels.single { it.endsWith("Beacon.sarga") }
            }
            interact { views.openDependencySource(archive.toUri()) }
            assertTrue(
                editors.openFiles
                    .single()
                    .path
                    .endsWith("!/course/Beacon.sarga"),
            )
            assertTrue(checkNotNull(editors.selectedTextEditor).document.text.contains("val beacon"))
        }

    fun testCancellingAttachedSourceSelectionLeavesTheEditorUntouched() =
        withArchive { archive ->
            select("Open Attached Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.endsWith("Lighting.kt") }
            }
            interact { views.openDependencySource(archive.toUri()) }
            assertEmpty(editors.openFiles.toList())
        }

    fun testPlainAttachedSourceOpensWithoutAnArchivePicker() =
        withSource { path, text ->
            interact { views.openDependencySource(path.toUri()) }
            assertEquals(text, checkNotNull(editors.selectedTextEditor).document.text)
        }

    fun testStoryboardThumbnailUsesTheReceiptDigestAndPreservesAspectRatio() =
        withImage { path, ref ->
            val thumbnail = checkNotNull(interact { views.storyboardImage(ref) })
            assertEquals(340, thumbnail.iconWidth)
            assertEquals(170, thumbnail.iconHeight)
            val original = checkNotNull(interact { views.storyboardImage(ref, thumbnail = false) })
            assertEquals(800, original.iconWidth)
            assertEquals(400, original.iconHeight)
            assertEquals(path.toString(), original.description)
        }

    fun testStoryboardImageRefusesChangedBytesAndUnrecognizedFormats() =
        withImage { path, ref ->
            assertNull(interact { views.storyboardImage(ref.copy(format = "sarga.unreal.sequence")) })
            ImageIO.write(BufferedImage(5, 5, BufferedImage.TYPE_INT_ARGB), "png", path.toFile())
            assertNull(interact { views.storyboardImage(ref) })
        }

    fun testStoryboardImageRejectsUnavailableLocalAndNetworkResources() =
        withImage { path, ref ->
            Files.delete(path)
            assertNull(interact { views.storyboardImage(ref) })
            assertNull(
                interact { views.storyboardImage(ref.copy(uri = URI("https://example.invalid/course/arrival.png"))) },
            )
            assertNull(interact { views.storyboardImage(ref.copy(uri = URI("file://remote/course/arrival.png"))) })
        }

    fun testStoryboardImageRejectsVerifiedBytesThatCannotBeDecodedAsAnImage() =
        withImage { path, ref ->
            Files.writeString(path, "An SDK image receipt with a corrupt PNG header.")
            val corrupt = ref.copy(identity = storyboardFileDigest(path))
            assertNull(interact { views.storyboardImage(corrupt) })
        }

    fun testEvidenceActionRunsOnlyAfterTheUserClicksTheDisplayedControl() =
        withWindow { window ->
            val selected = CompletableDeferred<String>()
            interact {
                views.show(
                    "Pipeline Evidence",
                    "Cook Beacon · completed",
                    mapOf("View Cook Logs" to { selected.complete("beacon-cook") }),
                )
            }
            val tab = checkNotNull(window.contentManager.selectedContent)
            val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
            val button = checkNotNull(UIUtil.findComponentOfType(tab.component, JButton::class.java))
            assertEquals("Pipeline Evidence", tab.displayName)
            assertEquals("Cook Beacon · completed", text.text)
            assertFalse(text.isEditable)
            assertEquals("View Cook Logs", button.text)
            assertFalse(selected.isCompleted)
            button.doClick()
            assertEquals("beacon-cook", interact(5_000) { selected.await() })
        }

    private fun sourceSpan(
        path: Path,
        content: String,
        start: Int,
    ): SourceSpan = SourceSpan(path.toUri(), 4, Range(start, start + "Beacon".length), runSourceDigest(content))

    private fun withSource(exercise: (Path, String) -> Unit) {
        val directory = Files.createTempDirectory("sarga-intellij-source-evidence-").toRealPath()
        val path = directory.resolve("Beacon.kt")
        val code = "package course\n\ninternal val Beacon = \"Content/Props/Beacon\"\n"
        Files.writeString(path, code)
        val root = checkNotNull(VfsUtil.findFile(directory, true))
        ModuleRootModificationUtil.addContentRoot(module, root)
        try {
            exercise(path, code)
        } finally {
            editors.openFiles.filter { it.path == path.toString() }.forEach(editors::closeFile)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
            }
            directory.toFile().deleteRecursively()
        }
    }

    private fun withArchive(exercise: (Path) -> Unit) {
        val archive = Files.createTempFile("course-attachment-", "-sources.jar").toRealPath()
        try {
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                val entries =
                    mapOf(
                        "course/Preview.java" to "package course; public class Preview {}",
                        "course/Lighting.kt" to "package course\nval sunlight = 1",
                        "course/Beacon.sarga" to "val beacon = \"Content/Props/Beacon\"",
                        "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n",
                        "course/preview.json" to "{}",
                    )
                for ((name, text) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.encodeToByteArray())
                    zip.closeEntry()
                }
            }
            exercise(archive)
        } finally {
            editors.openFiles.filter { it.path.startsWith(archive.toString()) }.forEach(editors::closeFile)
            Files.deleteIfExists(archive)
        }
    }

    private fun withImage(exercise: (Path, ArtefactRef) -> Unit) {
        val path = Files.createTempFile("arrival-preview-", ".png").toRealPath()
        try {
            ImageIO.write(BufferedImage(800, 400, BufferedImage.TYPE_INT_ARGB), "png", path.toFile())
            val ref = ArtefactRef(path.toUri(), "image/png", storyboardFileDigest(path), null, "Arrival", null)
            exercise(path, ref)
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private fun withWindow(exercise: (ToolWindow) -> Unit) {
        val manager = ToolWindowManager.getInstance(project)
        val existing = manager.getToolWindow("Sarga")
        val window = existing ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (existing == null) manager.unregisterToolWindow("Sarga")
        }
    }
}
