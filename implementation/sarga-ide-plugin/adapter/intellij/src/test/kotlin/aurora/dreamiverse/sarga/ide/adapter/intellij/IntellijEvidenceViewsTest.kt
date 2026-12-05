package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DiagnosticLocation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import com.intellij.openapi.components.service
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JButton

class IntellijEvidenceViewsTest : BasePlatformTestCase() {
    fun testSavedBeaconPreviewShowsImageAndKeepsMissingMediaReadOnly() {
        val source = Files.createTempFile("arrival-beacon-", ".png")
        val scope = CoroutineScope(Dispatchers.Default)
        val windows = ToolWindowManager.getInstance(project)
        val existing = windows.getToolWindow("Sarga")
        val window = existing ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            ImageIO.write(BufferedImage(13, 9, BufferedImage.TYPE_INT_ARGB), "png", source.toFile())
            val views = project.service<IntellijEvidenceViews>()
            val preview = media(source)
            PlatformTestUtil.waitForFuture(scope.future { views.media("Arrival Beacon", preview) }, 15_000)
            val manager = window.contentManager
            val panel = checkNotNull(manager.selectedContent).component
            val image = checkNotNull(UIUtil.findComponentOfType(panel, JBLabel::class.java))
            val text = checkNotNull(UIUtil.findComponentOfType(panel, JBTextArea::class.java))
            assertEquals("Arrival Beacon", image.accessibleContext.accessibleName)
            assertEquals(13, image.icon.iconWidth)
            assertEquals(9, image.icon.iconHeight)
            assertFalse(text.isEditable)
            assertTrue(text.text.contains("product  main"))
            assertTrue(text.text.contains("plane  beauty"))
            assertTrue(text.text.contains(preview.source.uri.toString()))

            Files.delete(source)
            PlatformTestUtil.waitForFuture(scope.future { views.media("Unavailable Beacon", preview) }, 15_000)
            val fallback = checkNotNull(manager.selectedContent).component
            assertNull(UIUtil.findComponentOfType(fallback, JBLabel::class.java))
            assertNull(UIUtil.findComponentOfType(fallback, JButton::class.java))
            assertTrue(
                checkNotNull(
                    UIUtil.findComponentOfType(fallback, JBTextArea::class.java),
                ).text.contains("arrival-frame-8"),
            )
        } finally {
            scope.cancel()
            if (existing == null) windows.unregisterToolWindow("Sarga")
            Files.deleteIfExists(source)
        }
    }

    fun testReceiptDescriptionPreservesTheNativeLogAndAuthoredTextureLocation() {
        val asset = Path.of("/course/Content/Props/Beacon/StaticMeshes/Beacon.uasset")
        val source = receipt(asset)
        val native = receipt(Path.of("/course/build/receipts/beacon-import.log"))
        val diagnostic =
            Diagnostic(
                "UNREAL_TEXTURE_MISSING",
                "error",
                "The Beacon material references a missing texture.",
                null,
                null,
                native,
                sourceLocation = DiagnosticLocation("src/main/sarga/props/Beacon.sarga", 23, 8),
                logReferences = listOf(native.uri.toString()),
            )
        val summary =
            IntellijEvidenceViews.describe(
                source,
                mapOf("package" to "/Game/Props/Beacon"),
                listOf(diagnostic),
                listOf(native),
            )
        assertTrue(summary.contains("package  /Game/Props/Beacon"))
        assertTrue(summary.contains("At src/main/sarga/props/Beacon.sarga:23:8"))
        assertTrue(summary.contains("Native log · ${native.uri}"))
        assertTrue(
            summary.contains("error · UNREAL_TEXTURE_MISSING · The Beacon material references a missing texture."),
        )
    }

    private fun media(source: Path): MediaView =
        MediaView(
            receipt(source),
            source.toUri(),
            "image/png",
            CapabilitySet(emptySet(), emptyMap(), "arrival-preview"),
            null,
            null,
            emptyList(),
            emptyList(),
            metadata = mapOf("product" to "main"),
            settings = mapOf("plane" to "beauty"),
        )

    private fun receipt(path: Path): ArtefactRef =
        ArtefactRef(
            path.toUri(),
            path.fileName.toString().substringAfterLast('.'),
            "arrival-frame-8",
            null,
            "course",
            null,
        )
}
