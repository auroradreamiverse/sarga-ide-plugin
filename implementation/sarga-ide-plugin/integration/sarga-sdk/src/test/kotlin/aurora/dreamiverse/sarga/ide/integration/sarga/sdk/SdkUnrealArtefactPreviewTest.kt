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
import java.nio.file.StandardOpenOption.APPEND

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
    @ValueSource(
        strings = [
            "1", "1.5", "2", "\"1\"", "foreign engine", "invalid digest", "missing launch",
            "wrong content type", "missing symbols",
        ],
    )
    fun publishesThePackagedBuildManifestOnlyForSupportedUnrealOutput(schema: String) {
        val saved = copyNativePreview("course-package.json", root)
        val manifest = sdkIdeJson.readTree(saved.toFile()) as ObjectNode
        when (schema) {
            "foreign engine" -> manifest.put("engine", "other-engine")
            "invalid digest" -> manifest.put("buildDigest", "invalid")
            "missing launch" -> manifest.remove("launch")
            "wrong content type" -> manifest.put("content", "global.utoc")
            "missing symbols" -> manifest.remove("symbols")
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
    fun listsTheVerifiedUnrealProjectBundleFromAWorkflowReceipt() {
        val project = Files.createDirectory(root.resolve("Course.unreal-project"))
        copyNativePreview("Course.uproject", project)
        Files.createDirectory(project.resolve("Content"))
        val descriptor = view("descriptor-receipt.json", project)
        val receipt = descriptor.copy(metadata = descriptor.metadata + ("directory" to "true"))

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(receipt.ref, preview.ref)
        assertEquals("Unreal project bundle", preview.metadata["nativeKind"])
        assertEquals("1", preview.metadata["inspectionSchema"])
        assertEquals(listOf("Content", "Course.uproject"), preview.representation?.lines())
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

    @ParameterizedTest
    @ValueSource(strings = ["malformed", "array", "too large", "new receipt version"])
    fun keepsVerifiedByteMetadataForAnUnreadableOrUnsupportedDescriptor(kind: String) {
        val saved = copyNativePreview("Course.uproject", root)
        when (kind) {
            "malformed" -> Files.writeString(saved, "{")
            "array" -> Files.writeString(saved, "[]")
            "too large" -> Files.writeString(saved, " ".repeat(DESCRIPTOR_LIMIT_BYTES), APPEND)
        }
        val original = view("descriptor-receipt.json", saved, localDigest = true)
        val receipt =
            if (kind == "new receipt version") {
                original.copy(metadata = original.metadata + ("formatVersion" to "2"))
            } else {
                original
            }

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(receipt.ref, preview.ref)
        assertEquals(Files.size(saved).toString(), preview.metadata["bytes"])
        assertNull(preview.metadata["nativeKind"])
        assertNull(preview.representation)
    }

    @Test
    fun keepsMetadataWithoutAnUnrealMapLabelWhenThePackageHeaderIsInvalid() {
        val saved = copyNativePreview("ReceiptCourse.umap", root)
        Files.write(saved, ByteArray(PACKAGE_TAG_BYTES))
        val receipt = view("map-receipt.json", saved, localDigest = true)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(receipt.ref, preview.ref)
        assertEquals(Files.size(saved).toString(), preview.metadata["bytes"])
        assertNull(preview.metadata["nativeKind"])
        assertNull(preview.representation)
    }

    @ParameterizedTest
    @CsvSource(
        "unreal-cooked-file,Unreal cooked file",
        "unreal-symbols,Native debug symbols",
        "sarga.unreal.content-bundle,",
        "unmappedFormat,",
    )
    fun usesTheRetainedReceiptFormatWhenTheSavedSuffixHasNoKnownPreview(
        format: String,
        kind: String?,
    ) {
        val saved = Files.move(copyNativePreview("global.utoc", root), root.resolve("course-output"))
        val original = view("cooked-index-receipt.json", saved)
        val receipt = original.copy(ref = original.ref.copy(format = format))

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals(kind, preview.metadata["nativeKind"])
        assertEquals(receipt.ref, preview.ref)
        assertNull(preview.representation)
    }

    @Test
    fun limitsTheDirectoryPreviewWithoutOpeningThePackagedSymbols() {
        val directory = Files.createDirectory(root.resolve("CourseSymbols"))
        copyNativePreview("Info.plist", directory)
        val memberCount = DIRECTORY_PREVIEW_LIMIT + 1
        repeat(memberCount) { index -> Files.createFile(directory.resolve("Course-symbols-$index")) }
        val receipt = view("symbols-receipt.json", directory)

        val preview = (SdkArtefactPreview.receipt(receipt) as Result.Success).value

        assertEquals("Unreal output directory", preview.metadata["nativeKind"])
        val lines = checkNotNull(preview.representation).lines()
        assertEquals(DIRECTORY_PREVIEW_LIMIT + 1, lines.size)
        assertEquals("More entries are available in the saved directory.", lines.last())
    }

    @Test
    fun rejectsADescriptorReplacedAfterItsOuterReceiptWasVerified() {
        val saved = copyNativePreview("Course.uproject", root)
        val admitted = view("descriptor-receipt.json", saved, localDigest = true)
        val changed = sdkIdeJson.readTree(saved.toFile()) as ObjectNode
        changed.put("Description", "Course descriptor changed during inspection")
        sdkIdeJson.writeValue(saved.toFile(), changed)

        val result = SdkUnrealArtefactPreview.open(saved, admitted) as Result.Failure

        assertEquals("artefact.modified", result.diagnostics.single().code)
        assertNull(admitted.representation)
    }

    @Test
    fun keepsAnUnrealCookedDirectoryWithoutAKnownPackageSuffixAsReceiptMetadata() {
        val directory = Files.createDirectory(root.resolve("CourseCookedContent"))
        copyNativePreview("global.utoc", directory)
        val candidate = view("cooked-index-receipt.json", directory)
        val cooked = candidate.copy(metadata = candidate.metadata + ("directory" to "true"))

        val result = SdkUnrealArtefactPreview.open(directory, cooked)

        assertNull(result)
        assertEquals("unreal-cooked-file", cooked.ref.format)
        assertNull(cooked.representation)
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

    private companion object {
        const val PACKAGE_TAG_BYTES = 4
        const val DESCRIPTOR_LIMIT_BYTES = 1_048_576
        const val DIRECTORY_PREVIEW_LIMIT = 200
    }
}
