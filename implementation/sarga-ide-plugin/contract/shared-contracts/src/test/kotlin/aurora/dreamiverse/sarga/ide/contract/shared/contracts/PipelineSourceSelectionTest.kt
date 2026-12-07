package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class PipelineSourceSelectionTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheSavedPreviewDefinitionAndExactConversionOutput() {
        val source = Files.writeString(root.resolve("lighting preview.yaml"), previewPipeline)
        val output = root.resolve("LightingPreview.sarga")
        val input = sourceSelection(source)
        val workspace = WorkspaceRef("shot-review", root.toUri(), 4)
        val conversion = PipelineConversionSelection(workspace, input, PipelineSourceFormat.SARGA, output.toUri())
        val approval =
            ActionGrant(workspace, "pipeline.convert", true, conversion.approvalFingerprint, "Review conversion")

        assertEquals(source, Path.of(conversion.source.uri))
        assertEquals(output, Path.of(conversion.output))
        assertEquals("sarga", conversion.format.id)
        assertTrue(conversion.copy().isApprovedBy(approval))
        assertFalse(Files.exists(output))
        assertEquals(previewPipeline, Files.readString(source))
    }

    @Test
    fun rejectsApprovalAfterAnyReviewedConversionInputChanges() {
        val source = Files.writeString(root.resolve("preview.yaml"), previewPipeline)
        val input = sourceSelection(source)
        val workspace = WorkspaceRef("shot-review", root.toUri(), 4)
        val conversion =
            PipelineConversionSelection(
                workspace,
                input,
                PipelineSourceFormat.SARGA,
                root.resolve("Preview.sarga").toUri(),
            )
        val approval =
            ActionGrant(workspace, "pipeline.convert", true, conversion.approvalFingerprint, "Review conversion")

        Files.writeString(source, previewPipeline.replace("lighting.preview", "lighting.review"))
        val moved = Files.copy(source, root.resolve("lighting-review.yaml"))
        val revised =
            listOf(
                conversion.copy(source = sourceSelection(source)),
                conversion.copy(source = input.copy(uri = moved.toUri())),
                conversion.copy(output = root.resolve("DifferentPreview.sarga").toUri()),
                conversion.copy(format = PipelineSourceFormat.YAML),
                conversion.copy(workspace = workspace.copy(revision = 5)),
            )
        for (selection in revised) {
            assertFalse(selection.isApprovedBy(approval))
        }
        assertFalse(conversion.isApprovedBy(approval.copy(action = "pipeline.run")))
        assertFalse(conversion.isApprovedBy(approval.copy(trusted = false)))
        assertFalse(conversion.isApprovedBy(approval.copy(confirmation = " ")))
        assertEquals("yaml", PipelineSourceFormat.YAML.id)
    }

    @Test
    fun rejectsAnUnversionedSourceAndAnOutputThatReplacesTheInput() {
        val input = sourceSelection(Files.writeString(root.resolve("preview.yaml"), previewPipeline))
        val workspace = WorkspaceRef("shot-review", root.toUri(), 4)
        assertThrows<IllegalArgumentException> { input.copy(contentDigest = "") }
        assertThrows<IllegalArgumentException> { input.copy(uri = URI.create("preview.yaml")) }
        assertThrows<IllegalArgumentException> {
            PipelineConversionSelection(
                workspace,
                input,
                PipelineSourceFormat.YAML,
                root.resolve("./preview.yaml").toUri(),
            )
        }
        assertThrows<IllegalArgumentException> {
            PipelineConversionSelection(workspace, input, PipelineSourceFormat.SARGA, URI.create("Preview.sarga"))
        }
    }

    @Test
    fun keepsTheExactReviewIdentityAcrossTheEditorWire() {
        val source = Files.writeString(root.resolve("lighting preview.yaml"), previewPipeline)
        val workspace = WorkspaceRef("shot-review", root.toUri(), 4)
        val review =
            PipelineConversionSelection(
                workspace,
                sourceSelection(source),
                PipelineSourceFormat.SARGA,
                root.resolve("Preview.sarga").toUri(),
            )
        val grant =
            ActionGrant(workspace, PipelineConversionSelection.ACTION, true, review.approvalFingerprint, "Review")
        val json = Gson()
        val restored = json.fromJson(json.toJson(review), PipelineConversionSelection::class.java)
        assertEquals(review, restored)
        assertEquals(review.source.contentDigest, restored.source.contentDigest)
        assertTrue(restored.isApprovedBy(grant))
        assertFalse(restored.copy(workspace = workspace.copy(revision = 5)).isApprovedBy(grant))
    }

    private fun sourceSelection(path: Path): PipelineSourceSelection {
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
        return PipelineSourceSelection(path.toUri(), HexFormat.of().formatHex(digest))
    }

    private companion object {
        val previewPipeline =
            """
            schema_version: 1
            pipeline:
              id: lighting.preview
              version: 1
              inputs:
                picture:
                  kind: component
                  contract: {kind: concrete, type: {id: sarga.acting.blender-preview, version: 1}}
                animation:
                  kind: artifact
                  contract:
                    kind: execution
                    contract: {id: sarga.blender.native-asset-bundle, version: 1, shape: DIRECTORY}
                scene:
                  kind: artifact
                  contract:
                    kind: execution
                    contract: {id: sarga.blender.native-asset-bundle, version: 1, shape: DIRECTORY}
              tools:
                renderer: {contract: {id: sarga.blender.render-tool, version: 1}}
              steps:
                preview:
                  uses: {id: sarga.acting.preview-frames, version: 1}
                  bindings:
                    subject: {input: picture}
                    blender: {input: renderer}
                    animation: {input: animation}
                    scene: {input: scene}
              outputs:
                frames: {step: preview, output: frames}
            """.trimIndent()
    }
}
