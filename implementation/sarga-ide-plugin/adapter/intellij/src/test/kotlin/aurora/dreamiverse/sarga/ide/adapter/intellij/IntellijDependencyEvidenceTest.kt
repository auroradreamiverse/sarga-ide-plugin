package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class IntellijDependencyEvidenceTest : IntellijSdkPlatformTestCase() {
    private val controls get() = project.service<IntellijEvidenceViews>()
    private val editors get() = FileEditorManager.getInstance(project)

    fun testAttachedSourceArchiveExposesOnlyAuthoredFilesAndOpensTheExactSelectedEntry() =
        withFiles { root ->
            val archive = archive(root, "arrival-sources.jar")
            select("Open Attached Source") { files ->
                assertEquals(listOf("course/Arrival.java", "course/Beacon.kt", "course/Course.sarga"), files)
                "course/Beacon.kt"
            }
            interact { controls.openDependencySource(archive.toUri()) }
            val selected = editors.selectedFiles.single()
            assertTrue(selected.path.endsWith("arrival-sources.jar!/course/Beacon.kt"))
            try {
                assertEquals("package course\nclass Beacon\n", VfsUtil.loadText(selected))
            } finally {
                editors.closeFile(selected)
            }
        }

    fun testClosingAttachedSourceSelectionLeavesTheCurrentSourceAndArchiveUntouched() =
        withFiles { root ->
            val direct = Files.writeString(root.resolve("Current.sarga"), "package course\n")
            val archive = archive(root, "arrival-sources.zip")
            interact { controls.openDependencySource(direct.toUri()) }
            val selected = editors.selectedFiles.single()
            try {
                select("Open Attached Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
                interact { controls.openDependencySource(archive.toUri()) }
                assertEquals(selected, editors.selectedFiles.single())
                assertEquals(direct, selected.toNioPath())
                assertEquals("package course\n", Files.readString(direct))
            } finally {
                editors.closeFile(selected)
            }
        }

    fun testMissingOrNonlocalDependencySourceCannotFallBackToARemoteEditor() =
        withFiles { root ->
            val original = editors.selectedFiles.toList()
            val cases =
                listOf(
                    URI("https://course.invalid/beacon-sources.jar") to "The Sarga SDK did not return a local source.",
                    URI("file://remote/course/Beacon.kt") to "The Sarga SDK did not return a local source.",
                    root
                        .resolve(
                            "missing-sources.jar",
                        ).toUri() to "The selected source archive is no longer available.",
                )
            for ((uri, message) in cases) {
                val failure = interact { runCatching { controls.openDependencySource(uri) }.exceptionOrNull() }
                assertEquals(message, failure?.message)
                assertEquals(original, editors.selectedFiles.toList())
            }
        }

    fun testDependencyArchiveWithOnlyBinariesReportsNoSourceSelection() =
        withFiles { root ->
            val file = root.resolve("beacon.zip")
            ZipOutputStream(Files.newOutputStream(file)).use { output -> output.entry("Beacon.class", "binary") }
            val messages = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { message ->
                    messages += message
                    Messages.OK
                }
            try {
                val before = editors.selectedFiles.toList()
                interact { controls.openDependencySource(file.toUri()) }
                assertEquals(listOf("Sarga returned no eligible selections."), messages)
                assertEquals(before, editors.selectedFiles.toList())
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        }

    fun testProducingSourceNavigatesToItsRecordedRangeOnlyForTheMatchingSavedBytes() =
        withFiles { root ->
            val text = "package course\n\nval radius = 7\n"
            val path = Files.writeString(root.resolve("Course.sarga"), text)
            val index = text.indexOf("radius")
            val span = SourceSpan(path.toUri(), 9, Range(index, index + "radius".length), runSourceDigest(text))
            interact { controls.source(path.toUri(), span) }
            val selected = editors.selectedFiles.single()
            try {
                assertEquals(path, selected.toNioPath())
                assertEquals(index, editors.selectedTextEditor?.caretModel?.offset)
                assertEquals(text, Files.readString(path))
            } finally {
                editors.closeFile(selected)
            }
        }

    fun testChangedUnsavedAndForeignSourceAnchorsNeverJumpIntoTheWrongDeclaration() =
        withFiles { root ->
            val authored = "package course\n\nval radius = 7\n"
            val path = Files.writeString(root.resolve("Course.sarga"), authored)
            val file = checkNotNull(VfsUtil.findFile(path, true))
            val offset = authored.indexOf("radius")
            val current = SourceSpan(path.toUri(), 9, Range(offset, offset + 6), runSourceDigest(authored))
            val editor = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true))
            try {
                for (other in listOf(
                    current.copy(contentDigest = "older-source"),
                    current.copy(uri = root.resolve("Beacon.sarga").toUri()),
                    null,
                )) {
                    interact { controls.source(path.toUri(), other) }
                    assertEquals(0, editor.caretModel.offset)
                }
                WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, "// Unsaved\n") }
                editor.caretModel.moveToOffset(0)
                interact { controls.source(path.toUri(), current) }
                assertEquals(0, editor.caretModel.offset)
                assertEquals(authored, Files.readString(path))
                assertTrue(editor.document.text.startsWith("// Unsaved"))
            } finally {
                WriteCommandAction.runWriteCommandAction(project) { editor.document.setText(authored) }
                FileDocumentManager.getInstance().saveDocument(editor.document)
                editors.closeFile(file)
            }
        }

    private fun archive(
        root: Path,
        name: String,
    ): Path {
        val path = root.resolve(name)
        ZipOutputStream(Files.newOutputStream(path)).use { output ->
            output.entry("course/Course.sarga", "package course\n")
            output.entry("course/Beacon.kt", "package course\nclass Beacon\n")
            output.entry("course/Arrival.java", "package course;\nclass Arrival {}\n")
            output.entry("course/Beacon.class", "binary")
            output.entry("README.md", "Release materials.")
        }
        return path
    }

    private fun ZipOutputStream.entry(
        name: String,
        text: String,
    ) {
        putNextEntry(ZipEntry(name))
        write(text.toByteArray(Charsets.UTF_8))
        closeEntry()
    }

    private fun withFiles(exercise: (Path) -> Unit) {
        val temp = Files.createTempDirectory("sarga-dependency-preview-").toRealPath()
        try {
            exercise(temp)
        } finally {
            temp.toFile().deleteRecursively()
        }
    }
}
