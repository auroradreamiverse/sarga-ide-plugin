package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SdkNativeBuildReportTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun keepsOnlyPackageOutputsOwnedByTheirReportedRoots() {
        val workspace = Files.createDirectory(temporary.toRealPath().resolve("Course"))
        val staged = Files.createDirectories(workspace.resolve("Staged/Mac/Course.app"))
        val outputRoot = checkNotNull(checkNotNull(staged.parent).parent)
        val cooked = Files.createDirectories(staged.resolve("Contents/UE/Course/Content/Paks"))
        val pak = Files.createFile(cooked.resolve("pakchunk2-Course-Mac.pak"))
        val table = Files.createFile(cooked.resolve("pakchunk2-Course-Mac.utoc"))
        val ioStore = Files.createFile(cooked.resolve("pakchunk2-Course-Mac.ucas"))
        val symbols = Files.createDirectories(workspace.resolve("Binaries/Mac/Course.dSYM"))
        val unrelated = Files.createFile(temporary.resolve("OtherCourse-Mac.pak"))
        val report = metadata()
        report.put("outputRoot", outputRoot.toUri().toString())
        report.put("project", Files.createFile(workspace.resolve("Course.uproject")).toUri().toString())
        report.putArray("appleApplications").add(staged.toUri().toString()).add(workspace.toUri().toString())
        report.putArray("symbols").add(symbols.toUri().toString()).add(staged.toUri().toString())
        val rows = report.putArray("cookedFiles")
        for ((file, type) in listOf(pak to "pak", table to "ioStoreTable", ioStore to "ioStoreContainer")) {
            rows
                .addObject()
                .put("uri", file.toUri().toString())
                .put("container", type)
                .put("chunkId", "2")
        }
        rows.add(rows.first().deepCopy<com.fasterxml.jackson.databind.JsonNode>())
        rows.addObject().put("uri", unrelated.toUri().toString()).put("container", "pak")
        rows.addObject().put("uri", "https://example.invalid/course.pak").put("container", "pak")
        rows.addObject().put("uri", outputRoot.toUri().toString()).put("container", "pak")

        val file = write(report)
        val result = checkNotNull(SdkNativeBuildReport(workspace, ENGINE).read(file, artefactDigest(file)))
        assertEquals(outputRoot.toUri(), result.outputRoot)
        assertEquals("DEVELOPMENT", result.packagingChannel)
        assertEquals(listOf(pak.toUri(), table.toUri(), ioStore.toUri()), result.files.map { it.uri })
        assertEquals(listOf("pak", "ioStoreTable", "ioStoreContainer"), result.files.map { it.container })
        assertTrue(result.files.all { it.chunkId == "2" })
        assertEquals(listOf(symbols.toUri()), result.symbols)
        assertEquals(listOf(staged.toUri()), result.appleApplications)
    }

    @Test
    fun rejectsReportsWithAnUnverifiedDigestOrUnsupportedSchema() {
        val root = temporary.toRealPath()
        val reader = SdkNativeBuildReport(root, ENGINE)
        val report = metadata()
        val file = write(report)
        val digest = artefactDigest(file)
        assertEquals(report.path("buildDigest").textValue(), reader.read(file, digest)?.buildDigest)
        assertNull(SdkNativeBuildReport(root, "another-engine").read(file, digest))
        assertNull(reader.read(Files.createFile(root.resolve("empty-report.json")), digest))
        assertNull(reader.read(Files.createFile(root.resolve("Course-Mac.pak")), digest))

        val invalid =
            listOf(
                report.deepCopy().put("schemaVersion", FRACTIONAL_VERSION),
                report.deepCopy().put("schemaVersion", WRAPPED_VERSION),
                report.deepCopy().put("schemaVersion", "1"),
                report.deepCopy().put("buildDigest", "missing"),
            )
        for (different in invalid) {
            write(different)
            assertNull(reader.read(file, artefactDigest(file)))
        }
        assertThrows(IllegalArgumentException::class.java) { reader.read(file, digest) }
        Files.writeString(file, "{")
        assertNull(reader.read(file, artefactDigest(file)))
    }

    private fun metadata(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("schemaVersion", 1)
            .put("engine", ENGINE)
            .put("packagingChannel", "DEVELOPMENT")
            .put("buildDigest", "e395432681be00375d3e1bd4d827bf1667035b543eaea72316bda992cc25255e")

    private fun write(report: ObjectNode): Path =
        temporary.resolve("Course-package.json").also {
            sdkIdeJson.writeValue(it.toFile(), report)
        }

    private companion object {
        const val ENGINE = "unreal-5.8.4-58902052"
        const val FRACTIONAL_VERSION = 1.5
        const val WRAPPED_VERSION = 4294967297L
    }
}
