package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.swing.ImageIcon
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

    fun testNetworkFileAuthorityCannotActAsLocalSourceOrDependency() {
        val uri = URI("file://remote/course/Beacon.sarga")
        val span = SourceSpan(uri, 10, Range(0, 0), runSourceDigest("val beacon = 7"))
        val source = interact { runCatching { views.source(uri, span) }.exceptionOrNull() }
        val dependency = interact { runCatching { views.openDependencySource(uri) }.exceptionOrNull() }
        assertEquals("The Sarga SDK did not return a local source.", source?.message)
        assertEquals("The Sarga SDK did not return a local source.", dependency?.message)
        assertEmpty(editors.openFiles.toList())
    }

    fun testReceiptPositionDoesNotNavigateToTheSameOffsetInAnotherSource() =
        withSource { path, text ->
            val start = text.indexOf("Beacon")
            val span = sourceSpan(path.resolveSibling("Lighting.sarga"), text, start)
            interact { views.source(path.toUri(), span) }
            val editor = checkNotNull(editors.selectedTextEditor)
            assertEquals(path, editors.openFiles.single().toNioPath())
            assertEquals(text, editor.document.text)
            assertEquals(0, editor.caretModel.offset)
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

    fun testStoryboardThumbnailDoesNotEnlargeAVerifiedSmallPanel() =
        withImage { path, original ->
            ImageIO.write(BufferedImage(128, 64, BufferedImage.TYPE_INT_ARGB), "png", path.toFile())
            val current = original.copy(identity = storyboardFileDigest(path))
            val visible = checkNotNull(interact { views.storyboardImage(current) })
            assertEquals(128, visible.iconWidth)
            assertEquals(64, visible.iconHeight)
            assertEquals(path.toString(), visible.description)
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

    fun testReopenLocalEvidenceUsesTheExactFileWithoutTreatingItsParentAsAFile() =
        withSource { path, text ->
            interact { views.open(path.parent.toUri()) }
            assertEmpty(editors.openFiles.toList())
            interact { views.open(path.toUri()) }
            assertEquals(path, editors.openFiles.single().toNioPath())
            assertEquals(text, checkNotNull(editors.selectedTextEditor).document.text)
        }

    fun testMissingOrRemoteOutputsNeverOpenTheNativeDesktopOrAnUnrelatedFile() =
        withSource { path, _ ->
            val missing = path.resolveSibling("Removed.sarga")
            val missingError = interact { runCatching { views.open(missing.toUri()) }.exceptionOrNull() }
            assertEquals("The selected Sarga output is no longer available.", missingError?.message)
            val revealError = interact { runCatching { views.reveal(missing.toUri()) }.exceptionOrNull() }
            assertEquals("The selected Sarga output is no longer available.", revealError?.message)
            for (resource in listOf(
                URI("sarga://results/beacon"),
                URI("https://example.invalid/course/Beacon.sarga"),
                URI("file://remote/course/Beacon.sarga"),
            )) {
                val error = interact { runCatching { views.reveal(resource) }.exceptionOrNull() }
                assertEquals("The Sarga SDK did not return a local file.", error?.message)
            }
            assertEmpty(editors.openFiles.toList())
        }

    fun testDeletedAttachedArchiveKeepsTheEditorClearAndReportsTheUnavailableAttachment() =
        withArchive { archive ->
            Files.delete(archive)
            val error = interact { runCatching { views.openDependencySource(archive.toUri()) }.exceptionOrNull() }
            assertEquals("The selected source archive is no longer available.", error?.message)
            assertEmpty(editors.openFiles.toList())
        }

    fun testArchiveWithOnlyManifestAndDataFilesShowsNoEligibleSource() {
        val archive = Files.createTempFile("course-attachment-", ".zip").toRealPath()
        try {
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                for (entry in listOf("META-INF/MANIFEST.MF", "course/Preview.json", "course/Beacon.class")) {
                    zip.putNextEntry(ZipEntry(entry))
                    zip.write("payload".encodeToByteArray())
                    zip.closeEntry()
                }
            }
            val notice = mutableListOf<String>()
            val prior =
                TestDialogManager.setTestDialog { detail ->
                    notice += detail
                    Messages.OK
                }
            try {
                interact { views.openDependencySource(archive.toUri()) }
            } finally {
                TestDialogManager.setTestDialog(prior)
            }
            assertEquals(listOf("Sarga returned no eligible selections."), notice)
            assertEmpty(editors.openFiles.toList())
        } finally {
            Files.deleteIfExists(archive)
        }
    }

    fun testSavedImagePresentationUsesTheExactSdkPreviewMemberAndReadOnlyFacts() =
        withImage { path, ref ->
            withWindow { window ->
                for ((kind, preview) in listOf("image/png" to null, "projected-preview" to ref.copy(format = "png"))) {
                    val view = media(ref, path.toUri(), kind).copy(preview = preview)
                    interact { views.media("Beacon reference frame", view) }
                    val panel = checkNotNull(window.contentManager.selectedContent)
                    assertEquals("Beacon reference frame", panel.displayName)
                    val icon =
                        UIUtil
                            .findComponentsOfType(panel.component, JBLabel::class.java)
                            .mapNotNull { it.icon as? ImageIcon }
                            .single()
                    assertEquals(path, Path.of(icon.description))
                    val detail = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
                    assertTrue(detail.text.contains(ref.identity))
                    assertTrue(detail.text.contains("profile"))
                    assertTrue(detail.text.contains("colour"))
                    assertFalse(detail.isEditable)
                }
            }
        }

    fun testCorruptOrUnavailableMediaKeepsItsProviderDetailsWithoutOfferingPlayback() =
        withImage { path, ref ->
            Files.writeString(path, "The retained preview does not decode as a PNG.")
            val notice =
                Diagnostic(
                    "MEDIA_PREVIEW_INVALID",
                    "warning",
                    "Saved preview bytes cannot be decoded.",
                    null,
                    null,
                    null,
                )
            withWindow { window ->
                for (uri in listOf(
                    path.toUri(),
                    path.resolveSibling("removed.png").toUri(),
                    URI("https://example.invalid/preview.png"),
                    null,
                )) {
                    val view = media(ref, uri, "image/png").copy(diagnostics = listOf(notice))
                    interact { views.media("Unavailable frame", view) }
                    val tab = checkNotNull(window.contentManager.selectedContent)
                    val detail = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
                    assertTrue(detail.text.contains("MEDIA_PREVIEW_INVALID"))
                    assertTrue(detail.text.contains(ref.identity))
                    assertTrue(
                        UIUtil.findComponentsOfType(tab.component, JBLabel::class.java).none { it.icon is ImageIcon },
                    )
                    assertTrue(
                        UIUtil.findComponentsOfType(tab.component, JButton::class.java).none {
                            it.text ==
                                "Play saved media"
                        },
                    )
                }
            }
        }

    fun testRemovedSavedVideoRetainsReceiptDetailsWithoutOfferingPlayback() =
        withSource { path, _ ->
            val recording = path.resolveSibling("arrival-review.mov")
            val receipt = ArtefactRef(recording.toUri(), "mov", "arrival-review", null, null, null)
            val notice = Diagnostic("MEDIA_MISSING", "warning", "Saved review video is missing.", null, null, null)
            val view = media(receipt, recording.toUri(), "video/quicktime").copy(diagnostics = listOf(notice))
            withWindow { window ->
                interact { views.media("Arrival review", view) }
                val panel = checkNotNull(window.contentManager.selectedContent)
                val details = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
                assertEquals("Arrival review", panel.displayName)
                assertTrue(details.text.contains(receipt.identity))
                assertTrue(details.text.contains(notice.message))
                assertEmpty(UIUtil.findComponentsOfType(panel.component, JButton::class.java))
            }
        }

    fun testStoryboardStreamExposesNativeHandoffOnlyForItsReviewedOutput() {
        val clip = Files.createTempFile("arrival-recorded-", ".wav").toRealPath()
        val format = AudioFormat(8000f, 16, 1, true, false)
        val frames = 800
        val selected = CompletableDeferred<Path>()
        try {
            AudioInputStream(ByteArrayInputStream(ByteArray(frames * format.frameSize)), format, frames.toLong()).use {
                AudioSystem.write(it, AudioFileFormat.Type.WAVE, clip.toFile())
            }
            withWindow { window ->
                val note = "Arrival narration · saved audio · frame 8"
                interact { views.storyboardStream("Narration without a native tool", clip, note, null) }
                val unqualified = checkNotNull(window.contentManager.selectedContent)
                assertEquals(note, UIUtil.findComponentOfType(unqualified.component, JBTextArea::class.java)?.text)
                assertTrue(UIUtil.findComponentsOfType(unqualified.component, JButton::class.java).isEmpty())

                interact {
                    views.storyboardStream(
                        "Narration with a reviewed native tool",
                        clip,
                        note,
                    ) { selected.complete(clip) }
                }
                val qualified = checkNotNull(window.contentManager.selectedContent)
                assertEquals("Narration with a reviewed native tool", qualified.displayName)
                assertEquals(note, UIUtil.findComponentOfType(qualified.component, JBTextArea::class.java)?.text)
                val open =
                    UIUtil.findComponentsOfType(qualified.component, JButton::class.java).single {
                        it.text == "Open in Native Tool"
                    }
                assertFalse(selected.isCompleted)
                open.doClick()
                assertEquals(clip, interact { selected.await() })
            }
        } finally {
            Files.delete(clip)
        }
    }

    fun testHeadlessSavedAudioViewUsesItsLocalSourceAndPreservesTheEvidence() {
        val path = Files.createTempFile("arrival-recorded-", ".wav").toRealPath()
        try {
            val format = AudioFormat(8000f, 16, 1, true, false)
            val frames = 800
            AudioInputStream(ByteArrayInputStream(ByteArray(frames * format.frameSize)), format, frames.toLong()).use {
                AudioSystem.write(it, AudioFileFormat.Type.WAVE, path.toFile())
            }
            val ref = ArtefactRef(path.toUri(), "audio/wav", storyboardFileDigest(path), null, "Arrival", null)
            withWindow { window ->
                interact { views.media("Arrival cue", media(ref, path.toUri(), "audio/wav")) }
                val panel = checkNotNull(window.contentManager.selectedContent)
                assertEquals("Arrival cue", panel.displayName)
                val details = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
                assertTrue(details.text.contains(ref.identity))
                assertTrue(details.text.contains(ref.uri.toString()))
                if (!com.intellij.ui.jcef.JBCefApp
                        .isSupported()
                ) {
                    assertEquals(
                        "Play saved media",
                        UIUtil.findComponentsOfType(panel.component, JButton::class.java).single().text,
                    )
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    private fun media(
        ref: ArtefactRef,
        resource: URI?,
        kind: String,
    ): MediaView =
        MediaView(
            ref,
            resource,
            kind,
            CapabilitySet(emptySet(), emptyMap(), "arrival-review"),
            null,
            null,
            emptyList(),
            emptyList(),
            metadata = mapOf("profile" to "preview"),
            settings = mapOf("colour" to "linear"),
        )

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
