package aurora.dreamiverse.sarga.ide.service.delivery.distribution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class DeliveryPackageFilesTest {
    @TempDir
    lateinit var root: Path

    @TempDir
    lateinit var outside: Path

    private val verifier = DeliveryPackageFiles()

    @Test
    fun verifiesAnExportDirectoryAndRejectsPackageChangesAndNestedLinks() {
        val directory = Files.createDirectory(root.resolve("distribution"))
        val contents = Files.createDirectory(directory.resolve("assets"))
        val manifest = """{"asset":"harbour-preview","release":"1.0.0"}"""
        val file = Files.writeString(contents.resolve("manifest.json"), manifest)
        val payloadDigest = hash(manifest.encodeToByteArray())
        val index = listOf("", "", "assets", "", "assets/manifest.json", payloadDigest, "").joinToString("\u0000")
        val receipt = ref(directory, "directory", hash(index.encodeToByteArray()))
        assertEquals(Result.Success(Unit), verifier.verify(receipt))
        assertEquals("delivery.package-format", code(verifier.verify(receipt.copy(format = "jar"))))
        Files.writeString(file, manifest.replace("1.0.0", "1.1.0"))
        assertEquals("delivery.package-changed", code(verifier.verify(receipt)))
        Files.writeString(file, manifest)
        Files.createSymbolicLink(contents.resolve("current.json"), file)
        assertEquals("delivery.package-location", code(verifier.verify(receipt)))
    }

    @Test
    fun rejectsMissingNonlocalMislabelledAndLinkedStorage() {
        val file = Files.writeString(root.resolve("package.manifest"), "course archive metadata")
        val receipt = ref(file, "manifest", hash(Files.readAllBytes(file)))
        val target = checkNotNull(receipt.target)
        val remote = target.copy(workspace = target.workspace.copy(root = URI("https://example.invalid/course")))
        val external = Files.writeString(outside.resolve("package.manifest"), "course archive metadata")
        val link = Files.createSymbolicLink(root.resolve("linked.manifest"), file)
        assertEquals("delivery.package-location", code(verifier.verify(receipt.copy(target = remote))))
        assertEquals(
            "delivery.package-location",
            code(verifier.verify(receipt.copy(uri = URI("https://example.invalid/archive")))),
        )
        assertEquals("delivery.package-location", code(verifier.verify(receipt.copy(uri = external.toUri()))))
        assertEquals("delivery.package-location", code(verifier.verify(receipt.copy(uri = link.toUri()))))
        assertEquals("delivery.package-format", code(verifier.verify(receipt.copy(format = "directory"))))
        Files.delete(file)
        assertEquals("delivery.package-read", code(verifier.verify(receipt)))
    }

    private fun ref(
        path: Path,
        format: String,
        digest: String,
    ): ArtefactRef {
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "visuals", "sarga", "graph", SourceDialect.KOTLIN)
        return ArtefactRef(path.toUri(), format, digest, target, "export", null)
    }

    private fun hash(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun code(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
