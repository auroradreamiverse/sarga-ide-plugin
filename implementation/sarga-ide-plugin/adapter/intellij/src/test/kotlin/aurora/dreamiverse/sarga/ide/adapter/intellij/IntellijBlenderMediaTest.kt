package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.ImageIcon

internal class IntellijBlenderMediaTest : IntellijSdkPlatformTestCase() {
    fun testSavedBlenderFrameOpensAnExactReadOnlyPreviewAndRequiresNativeApproval() =
        withMedia(
            "SARGA_BLENDER_RENDER_OUTPUT_RECEIPT",
            "sarga.blender.rendered-frame-files",
        ) { request, media, window ->
            withInput({ frameInput(it, "-1") }) {
                val error = interact { runCatching { media.preview(request) }.exceptionOrNull() }
                assertEquals("Enter a nonnegative frame ordinal.", error?.message)
            }
            withInput({ frameInput(it, "0") }) {
                interact { media.preview(request) }
                val panel = checkNotNull(window.contentManager.selectedContent)
                assertEquals("Sarga Media", panel.displayName)
                val image = checkNotNull(UIUtil.findComponentOfType(panel.component, JBLabel::class.java))
                assertTrue(image.icon.iconWidth > 0 && image.icon.iconHeight > 0)
                val frame = Path.of((image.icon as ImageIcon).description)
                assertTrue(frame.startsWith(Path.of(request.source.uri)) && Files.isRegularFile(frame))
                val preview = selectedText(window)
                assertTrue(preview.text.contains(request.source.identity))
                assertFalse(preview.isEditable)

                val grant =
                    TestDialogManager.setTestDialog { message ->
                        assertTrue(message.contains(request.source.uri.toString()))
                        assertTrue(message.contains("frame ordinal 0 from main"))
                        assertTrue(message.contains("png", ignoreCase = true))
                        Messages.NO
                    }
                try {
                    interact { media.openNative(request) }
                    assertSame(panel, window.contentManager.selectedContent)
                } finally {
                    TestDialogManager.setTestDialog(grant)
                }
            }
        }

    private fun withMedia(
        variable: String,
        format: String,
        work: (MediaRequest, IntellijMediaViews, ToolWindow) -> Unit,
    ) {
        val expected = System.getenv(variable)
        assumeTrue("Set $variable to the exact receipt ID published by the installed SDK.", expected != null)
        val (_, target) = imported("SARGA_BLENDER_RENDER_PROJECT", "main")
        val trace = interact { readSavedArtefacts(requests, target, format) }
        val selected = trace.single { it.ref.receiptId == expected }
        assertTrue("The installed SDK must report the fixture receipt as current.", selected.isAvailable())
        val request = MediaRequest(target, selected.ref, null, null, null, null, null)
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            work(request, IntellijMediaViews(requests, project.service()), window)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun withInput(
        answer: (String) -> String?,
        work: () -> Unit,
    ) {
        val old = TestDialogManager.setTestInputDialog { prompt -> answer(prompt) }
        try {
            work()
        } finally {
            TestDialogManager.setTestInputDialog(old)
        }
    }

    private fun frameInput(
        prompt: String,
        ordinal: String,
    ): String =
        when {
            "declared product ID" in prompt -> "main"
            "frame ordinal" in prompt -> ordinal
            else -> error("Unexpected frame query: $prompt")
        }

    private fun selectedText(window: ToolWindow): JBTextArea {
        val content = checkNotNull(window.contentManager.selectedContent)
        return checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java))
    }
}
