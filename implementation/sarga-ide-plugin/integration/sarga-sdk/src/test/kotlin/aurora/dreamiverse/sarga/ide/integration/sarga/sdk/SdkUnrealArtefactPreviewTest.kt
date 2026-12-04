package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkUnrealArtefactPreviewTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun inspectsTheRetainedProjectDescriptorAndRejectsChangedBytes() {
        val descriptor = copyNativePreview("Course.uproject", root)
        val receipt = view("descriptor-receipt.json", descriptor)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals("Unreal project descriptor", preview.metadata["nativeKind"])
        assertEquals("1", preview.metadata["inspectionSchema"])
        val document = sdkIdeJson.readTree(preview.representation)
        assertEquals("5.8", sdkIdeText(document, "EngineAssociation"))
        assertEquals("Course", sdkIdeText(document.items("Modules").single(), "Name"))
        Files.writeString(descriptor, "{}")
        val replaced = SdkArtefactPreview.receipt(receipt) as Result.Failure
        assertEquals("artefact.modified", replaced.diagnostics.single().code)
    }

    @ParameterizedTest
    @CsvSource(
        "ReceiptCourse.umap,map-receipt.json,Unreal map",
        "global.utoc,cooked-index-receipt.json,Unreal IoStore index",
    )
    fun identifiesTheRetainedUnrealMapAndCookedContainer(
        file: String,
        reply: String,
        kind: String,
    ) {
        val saved = copyNativePreview(file, root)
        val receipt = view(reply, saved)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(kind, preview.metadata["nativeKind"])
        assertEquals(receipt.ref, preview.ref)
        assertEquals(Files.size(saved).toString(), preview.metadata["bytes"])
        assertNull(preview.representation)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "-1", "3.5", "2147483648", "\"3\""])
    fun keepsVerifiedMetadataWhenTheNativeDescriptorVersionIsNotSupported(version: String) {
        val saved = copyNativePreview("Course.uproject", root)
        val descriptor = sdkIdeJson.readTree(saved.toFile()) as ObjectNode
        descriptor.set<ObjectNode>("FileVersion", sdkIdeJson.readTree(version))
        sdkIdeJson.writeValue(saved.toFile(), descriptor)
        val receipt = view("descriptor-receipt.json", saved, localDigest = true)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(Files.size(saved).toString(), preview.metadata["bytes"])
        assertNull(preview.metadata["nativeKind"])
        assertNull(preview.representation)
    }

    @ParameterizedTest
    @ValueSource(strings = ["1", "1.5", "2", "\"1\"", "foreign engine", "invalid digest"])
    fun publishesThePackagedBuildManifestOnlyForSupportedUnrealOutput(schema: String) {
        val saved = copyNativePreview("course-package.json", root)
        val manifest = sdkIdeJson.readTree(saved.toFile()) as ObjectNode
        when (schema) {
            "foreign engine" -> manifest.put("engine", "other-engine")
            "invalid digest" -> manifest.put("buildDigest", "invalid")
            else -> manifest.set<ObjectNode>("schemaVersion", sdkIdeJson.readTree(schema))
        }
        sdkIdeJson.writeValue(saved.toFile(), manifest)
        val receipt = view("unreal-build-receipt.json", saved, localDigest = true)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(receipt.ref, preview.ref)
        if (schema == "1") {
            assertEquals("Unreal build receipt", preview.metadata["nativeKind"])
            val document = sdkIdeJson.readTree(preview.representation)
            assertEquals(sdkIdeText(manifest, "buildDigest"), sdkIdeText(document, "buildDigest"))
            assertTrue(document.items("content").size() > 0)
            assertTrue(document.items("symbols").size() > 0)
        } else {
            assertNull(preview.metadata["nativeKind"])
            assertNull(preview.representation)
        }
    }

    @Test
    fun listsTheRetainedSymbolsBundleWithoutOpeningNativeBinaries() {
        val symbols = root.resolve("Course.dSYM")
        val contents = Files.createDirectories(symbols.resolve("Contents"))
        copyNativePreview("Info.plist", contents)
        Files.createDirectories(contents.resolve("Resources/DWARF"))
        val receipt = view("symbols-receipt.json", symbols)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals("Native debug symbols", preview.metadata["nativeKind"])
        assertEquals("1", preview.metadata["inspectionSchema"])
        assertEquals(
            listOf("Contents", "Contents/Info.plist", "Contents/Resources", "Contents/Resources/DWARF"),
            preview.representation?.lines()?.map { it.replace('\\', '/') },
        )
    }

    private fun view(
        name: String,
        path: Path,
        localDigest: Boolean = false,
    ): ArtefactView {
        val workspace = WorkspaceRef("recorded-course", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "course", "recorded-sdk", "recorded-course-graph", SourceDialect.KOTLIN)
        val reply = nativePreviewReply(name)
        val receipt = (reply.required("receipt") as ObjectNode).put("uri", path.toUri().toASCIIString())
        if (localDigest) {
            val digest = artefactDigest(path)
            receipt.put("digest", digest)
            (receipt.get("launch") as? ObjectNode)?.put("digest", digest)
        }
        return SdkReceiptRecord(receipt, SdkBuildScope(root, target), "current").summary(target, emptyList())
    }
}
