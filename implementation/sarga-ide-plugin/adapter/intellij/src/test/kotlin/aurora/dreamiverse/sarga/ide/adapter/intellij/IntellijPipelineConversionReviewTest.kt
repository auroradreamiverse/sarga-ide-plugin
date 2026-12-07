package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijPipelineConversionReviewTest : IntellijSdkPlatformTestCase() {
    private val definitions get() = IntellijPipelineDefinitions(requests, project.service())

    fun testCancellingTheConversionLocationDoesNotApproveOrPublishAnOutput() =
        withDefinition { root, source, query, window ->
            val files = paths(root)
            val shown = window.contentManager.selectedContent
            withInput(null) {
                withoutApproval { interact { definitions.convert(query, PipelineSourceFormat.SARGA) } }
            }
            assertEquals(files, paths(root))
            assertSame(shown, window.contentManager.selectedContent)
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
        }

    fun testRelativeConversionPathsNeverReachTheSdkReview() =
        withDefinition { root, source, query, window ->
            val names = listOf("Converted.sarga", "./Converted.sarga", "../Converted.sarga")
            for (name in names) {
                withInput(name) {
                    withoutApproval {
                        expectFailure("Choose an absolute conversion output path.") {
                            definitions.convert(query, PipelineSourceFormat.SARGA)
                        }
                    }
                }
            }
            assertFalse(paths(root).any { it.endsWith("Converted.sarga") })
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
            assertNull(window.contentManager.selectedContent)
        }

    fun testDecliningReplacementKeepsTheOriginalAndExistingConvertedBytes() =
        withDefinition { root, source, query, window ->
            val existing = "pipeline(\"previous-edit\") {}\n"
            val output = Files.writeString(root.resolve("Existing.sarga"), existing)
            val before = paths(root)
            withInput(output.toString()) {
                review(
                    { detail ->
                        assertTrue(detail.startsWith("Replace the saved conversion output?"))
                        assertTrue(detail.contains(query.source.contentDigest))
                        assertTrue(detail.contains(output.toUri().toString()))
                        Messages.NO
                    },
                ) { interact { definitions.convert(query, PipelineSourceFormat.SARGA) } }
            }
            assertEquals(existing, Files.readString(output))
            assertEquals(before, paths(root))
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
            assertNull(window.contentManager.selectedContent)
        }

    fun testReplacingTheOutputDuringApprovalLeavesTheNewerFileUntouched() =
        withDefinition { root, source, query, window ->
            val output = Files.writeString(root.resolve("Existing.sarga"), "// previously reviewed definition\n")
            val revised = "// the user saved a newer definition while approving\n"
            withInput(output.toString()) {
                review(
                    { detail ->
                        assertTrue(detail.startsWith("Replace the saved conversion output?"))
                        Files.writeString(output, revised)
                        Messages.YES
                    },
                ) {
                    expectFailure("The conversion destination changed during review. Select it again.") {
                        definitions.convert(query, PipelineSourceFormat.SARGA)
                    }
                }
            }
            assertEquals(revised, Files.readString(output))
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
            assertNull(window.contentManager.selectedContent)
        }

    fun testOutputCreatedDuringReviewIsNeverOverwrittenByTheOlderApproval() =
        withDefinition { root, source, query, window ->
            val output = root.resolve("CreatedDuringReview.sarga")
            val authored = "// the user created this definition during review\n"
            withInput(output.toString()) {
                review(
                    { detail ->
                        assertTrue(detail.startsWith("Convert this saved pipeline definition?"))
                        Files.writeString(output, authored)
                        Messages.YES
                    },
                ) {
                    expectFailure("The conversion destination changed during review. Select it again.") {
                        definitions.convert(query, PipelineSourceFormat.SARGA)
                    }
                }
            }
            assertEquals(authored, Files.readString(output))
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
            assertNull(window.contentManager.selectedContent)
        }

    fun testRemovedDestinationDuringReviewDoesNotRecreateThePreviouslyReviewedFile() =
        withDefinition { root, _, query, _ ->
            val output = Files.writeString(root.resolve("Removed.sarga"), "// removed during review\n")
            withInput(output.toString()) {
                review(
                    {
                        Files.delete(output)
                        Messages.YES
                    },
                ) {
                    expectFailure("The conversion destination changed during review. Select it again.") {
                        definitions.convert(query, PipelineSourceFormat.SARGA)
                    }
                }
            }
            assertFalse(Files.exists(output))
        }

    fun testConversionRejectsDirectoryAndSymbolicLinkDestinationsBeforeApproval() =
        withDefinition { root, source, query, _ ->
            val destination = Files.createDirectory(root.resolve("Folder.sarga"))
            val link = Files.createSymbolicLink(root.resolve("Link.sarga"), source)
            for (output in listOf(destination, link)) {
                withInput(output.toString()) {
                    withoutApproval {
                        expectFailure("Choose a regular file for the conversion output.") {
                            definitions.convert(query, PipelineSourceFormat.SARGA)
                        }
                    }
                }
            }
            assertTrue(Files.isDirectory(destination))
            assertEquals(source, Files.readSymbolicLink(link))
            assertEquals(query.source.contentDigest, runSourceDigest(Files.readString(source)))
        }

    fun testInvalidDefinitionShowsProviderDiagnosticsBesideTheSavedSource() =
        withDefinition { _, source, query, window ->
            Files.writeString(source, "schema: sarga.pipeline/v1\nid: acting-preview\nstages: [\n")
            val file = checkNotNull(VfsUtil.findFile(source, true))
            val current = interact { IntellijPipelineDefinitions.savedSource(file) }
            withoutApproval { interact { definitions.validate(query.copy(source = current)) } }
            val content = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Pipeline Validation", content.displayName)
            val output = checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java)).text
            assertTrue(output.lines().first() == current.uri.toString())
            assertTrue(output.lines().drop(1).any { it.isNotBlank() })
            assertFalse(output.contains("Definition valid."))
        }

    fun testChangedSavedDefinitionProducesAValidationDiagnosticForTheReviewedSelection() =
        withDefinition { _, source, query, window ->
            val original = Files.readString(source)
            Files.writeString(source, original + "\n# saved after the editor review\n")
            interact { definitions.validate(query) }
            val content = checkNotNull(window.contentManager.selectedContent)
            assertEquals("Sarga Pipeline Validation", content.displayName)
            val output = checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java)).text
            assertTrue(output.contains(query.source.uri.toString()))
            assertFalse(output.contains("Definition valid."))
            assertTrue(output.lines().drop(1).any { it.isNotBlank() })
        }

    private fun withDefinition(use: (Path, Path, IntellijPipelineSourceQuery, ToolWindow) -> Unit) {
        val fixtures = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE").resolve("acting-preview")
        val scratch = Files.createTempDirectory("sarga-intellij-conversion-review-").toRealPath()
        val manager = ToolWindowManager.getInstance(project)
        val window = manager.getToolWindow("Sarga") ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            window.contentManager.removeAllContents(true)
            Files.copy(fixtures.resolve("sarga.build.json"), scratch.resolve("sarga.build.json"))
            val path = Files.copy(fixtures.resolve("preview.yaml"), scratch.resolve("preview.yaml"))
            val file = checkNotNull(VfsUtil.findFile(path, true))
            val selection = interact { IntellijPipelineDefinitions.savedSource(file) }
            val snapshot = interact { requests.read { it.openProject(OpenProject(scratch.toUri())) } }
            use(scratch, path, IntellijPipelineSourceQuery(snapshot.workspace, selection), window)
        } finally {
            manager.unregisterToolWindow("Sarga")
            scratch.toFile().deleteRecursively()
        }
    }

    private fun withInput(
        output: String?,
        act: () -> Unit,
    ) {
        val previous =
            TestDialogManager.setTestInputDialog { detail ->
                assertEquals("Enter an absolute path for the converted definition.", detail)
                output
            }
        try {
            act()
        } finally {
            TestDialogManager.setTestInputDialog(previous)
        }
    }

    private fun review(
        respond: (String) -> Int,
        act: () -> Unit,
    ) {
        var count = 0
        val previous =
            TestDialogManager.setTestDialog { detail ->
                count++
                respond(detail)
            }
        try {
            act()
            assertEquals(1, count)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun withoutApproval(act: () -> Unit) {
        val previous = TestDialogManager.setTestDialog { detail -> error("Unexpected conversion approval: $detail") }
        try {
            act()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun expectFailure(
        message: String,
        act: suspend () -> Unit,
    ) {
        val problem = interact { runCatching { act() }.exceptionOrNull() }
        assertEquals(message, problem?.message)
    }

    private fun paths(root: Path): Set<String> =
        Files.list(root).use { files ->
            files.map { it.fileName.toString() }.toList().toSet()
        }
}
