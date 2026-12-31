package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijContextMenuTest : IntellijSdkPlatformTestCase() {
    fun testOnlyTheDirectSidebarMenuIsRegistered() {
        val actions = ActionManager.getInstance()
        assertNull(actions.getAction("Sarga.ProjectActions"))
        assertNull(actions.getAction("Sarga.Workflows"))
        assertTrue(actions.getAction("Sarga.SidebarActions") is SargaSidebarMenu)
        val obsolete =
            listOf(
                "Tests",
                "RetryTest",
                "InspectRuntime",
                "CaptureRuntime",
                "Asset",
                "ConvertAsset",
                "RunStoryboard",
                "Media",
                "Render",
                "OpenNative",
                "Delivery",
                "DeliveryStatus",
            )
        obsolete.forEach { id -> assertNull(actions.getAction("Sarga.$id")) }
    }

    fun testPipelineConversionRejectsRelativeOutputBeforeAnyApproval() =
        withDefinition { file, original ->
            withConversionPath("preview-converted.sarga") {
                val failure = conversionFailure(file)
                assertEquals("Choose an absolute conversion output path.", failure)
            }
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testPipelineConversionRejectsADirectoryAsItsOutput() =
        withDefinition { file, original ->
            val folder = Files.createDirectory(file.toNioPath().resolveSibling("existing.sarga"))
            withConversionPath(folder.toString()) {
                assertEquals("Choose a regular file for the conversion output.", conversionFailure(file))
            }
            assertTrue(Files.isDirectory(folder))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testPipelineConversionRejectsASymbolicLinkWithoutChangingItsDestination() =
        withDefinition { file, original ->
            val existing =
                Files.writeString(
                    file.toNioPath().resolveSibling("original.sarga"),
                    "// previous saved conversion",
                )
            val link = Files.createSymbolicLink(existing.resolveSibling("linked.sarga"), existing)
            withConversionPath(link.toString()) {
                assertEquals("Choose a regular file for the conversion output.", conversionFailure(file))
            }
            assertTrue(Files.isSymbolicLink(link))
            assertEquals("// previous saved conversion", Files.readString(existing))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testDeclinedConversionReplacementShowsTheExistingOutputAndPreservesIt() =
        withDefinition { file, original ->
            val output =
                Files.writeString(
                    file.toNioPath().resolveSibling("preview-converted.sarga"),
                    "// existing Sarga conversion",
                )
            val prompts = mutableListOf<String>()
            withConversionPath(output.toString(), review = { prompt ->
                prompts += prompt
                Messages.NO
            }) {
                assertNull(conversionFailure(file))
            }
            val lines = prompts.single().lines()
            assertEquals("Replace the saved conversion output?", lines.first())
            assertTrue(lines.contains("Output · ${output.toUri()}"))
            assertTrue(lines.contains("Source SHA-256 · ${runSourceDigest(original)}"))
            assertEquals("// existing Sarga conversion", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testOutputChangeDuringConversionApprovalIsRejectedBeforeTheSdkCanOverwriteIt() =
        withDefinition { file, original ->
            val output =
                Files.writeString(
                    file.toNioPath().resolveSibling("preview-converted.sarga"),
                    "// prior conversion",
                )
            withConversionPath(output.toString(), review = { prompt ->
                assertTrue(prompt.startsWith("Replace the saved conversion output?"))
                Files.writeString(output, "// edited while the confirmation was visible")
                Messages.YES
            }) {
                assertEquals(
                    "The conversion destination changed during review. Select it again.",
                    conversionFailure(file),
                )
            }
            assertEquals("// edited while the confirmation was visible", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testCreatingTheOutputDuringApprovalDoesNotSilentlyTurnConversionIntoReplacement() =
        withDefinition { file, original ->
            val output = file.toNioPath().resolveSibling("preview-converted.sarga")
            withConversionPath(output.toString(), review = { prompt ->
                assertTrue(prompt.startsWith("Convert this saved pipeline definition?"))
                Files.writeString(output, "// another editor saved here first")
                Messages.YES
            }) {
                assertEquals(
                    "The conversion destination changed during review. Select it again.",
                    conversionFailure(file),
                )
            }
            assertEquals("// another editor saved here first", Files.readString(output))
            assertEquals(original, Files.readString(file.toNioPath()))
        }

    fun testDefinitionInspectionCannotReuseASavedDigestAfterTheSourceChanges() =
        withDefinition { file, original ->
            val query = definitionQuery(file)
            val path = file.toNioPath()
            val changed = original + "\n# newer definition\n"
            Files.writeString(path, changed)
            try {
                val observed =
                    interact {
                        runCatching {
                            IntellijPipelineDefinitions(
                                requests,
                                project.service(),
                            ).inspect(query)
                        }.exceptionOrNull()
                    }
                val problem = checkNotNull(observed?.message)
                assertTrue(
                    problem,
                    problem.contains("digest", ignoreCase = true) || problem.contains("changed", ignoreCase = true),
                )
                assertEquals(changed, Files.readString(path))
            } finally {
                Files.writeString(path, original)
            }
        }

    private fun definitionQuery(file: VirtualFile): IntellijPipelineSourceQuery =
        interact {
            val root = file.toNioPath().parent.toUri()
            val workspace = requests.read { it.openProject(OpenProject(root)) }.workspace
            IntellijPipelineSourceQuery(workspace, IntellijPipelineDefinitions.savedSource(file))
        }

    private fun conversionFailure(file: VirtualFile): String? {
        val query = definitionQuery(file)
        return interact {
            runCatching {
                IntellijPipelineDefinitions(requests, project.service()).convert(query, PipelineSourceFormat.SARGA)
            }.exceptionOrNull()?.message
        }
    }

    private fun withConversionPath(
        output: String,
        review: (String) -> Int = { error("Unavailable output requested approval: $it") },
        exercise: () -> Unit,
    ) {
        val input = TestDialogManager.setTestInputDialog { output }
        val approve = TestDialogManager.setTestDialog(review)
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(approve)
            TestDialogManager.setTestInputDialog(input)
        }
    }

    private fun withDefinition(exercise: (VirtualFile, String) -> Unit) {
        val source = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE").resolve("acting-preview")
        val scratch = Files.createTempDirectory("sarga-intellij-native-definition-").toRealPath()
        try {
            Files.copy(source.resolve("sarga.build.json"), scratch.resolve("sarga.build.json"))
            val yaml = Files.copy(source.resolve("preview.yaml"), scratch.resolve("preview.yaml"))
            exercise(checkNotNull(VfsUtil.findFile(yaml, true)), Files.readString(yaml))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
