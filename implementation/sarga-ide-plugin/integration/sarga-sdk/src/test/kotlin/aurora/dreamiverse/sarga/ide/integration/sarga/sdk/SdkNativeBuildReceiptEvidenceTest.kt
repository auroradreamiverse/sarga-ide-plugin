package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Verifies the package report and symbol receipts emitted by the authored Unreal Course build. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkNativeBuildReceiptEvidenceTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var manifest: ObjectNode
    private lateinit var symbols: ObjectNode
    private lateinit var observed: SdkBuildReceipts

    @BeforeEach
    fun bindTheOriginalCoursePackageReceipts() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-course-build")
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        manifest = nativePreviewReply("unreal-build-receipt.json")
        symbols = nativePreviewReply("symbols-receipt.json")
        val report = copyNativePreview("course-package.json", project)
        val debugSymbols = Files.createDirectory(project.resolve("Course.dSYM"))
        copyNativePreview("Info.plist", debugSymbols)
        relocate(manifest, report)
        relocate(symbols, debugSymbols)
        val record = manifest.required("receipt") as ObjectNode
        // The retained package fixture has portable paths. Keep the receipt and launch pin on those exact bytes.
        val digest = artefactDigest(report)
        record.put("digest", digest)
        (record.required("launch") as ObjectNode).put("digest", digest)
        val request = buildRequest(record)
        observed =
            SdkBuildReceipts(replay.channel, request, replay.scope, "course-package", sdkIdeText(record, "operationId"))
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun publishesTheLaunchablePackageWithItsVerifiedBuildReport() {
        val record = manifest.required("receipt")

        val ref = observed.record(event(record)).single()

        val evidence = checkNotNull(ref.buildEvidence)
        assertFalse(evidence.directory)
        assertEquals(1, evidence.formatVersion)
        assertEquals("unreal", evidence.toolchain)
        assertEquals("package", evidence.stageId)
        assertEquals(record.strings("sourceRefs"), evidence.sources.map { it.toASCIIString() })
        assertEquals(sdkIdeText(record, "digest"), artefactDigest(Path.of(ref.uri)))
        val report = checkNotNull(evidence.report)
        assertEquals(ref.launch?.buildFingerprint, report.buildDigest)
        assertEquals("DEVELOPMENT", report.packagingChannel)
        assertTrue(report.files.isEmpty())
        assertEquals(listOf(ref), observed.outputs)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "1.5", "2147483648"])
    fun refusesTheVerifiedPackageBytesWhenTheirBuildEvidenceVersionIsInvalid(version: String) {
        val invalid = manifest.required("receipt") as ObjectNode
        invalid.set<JsonNode>("formatVersion", sdkIdeJson.readTree(version))

        val failure = assertThrows(IllegalArgumentException::class.java) { observed.record(event(invalid)) }

        assertEquals("Sarga returned an invalid build output version.", failure.message)
        assertTrue(observed.outputs.isEmpty())
    }

    @ParameterizedTest
    @CsvSource(
        "different toolchain,Sarga returned a different build toolchain.",
        "invalid digest,Sarga returned an invalid build receipt digest.",
        "wrong production state,Sarga returned an invalid build receipt production state.",
        "directory as text,Sarga returned an invalid build output directory flag.",
        "file as directory,The build receipt must identify an output in its Sarga project.",
    )
    fun refusesBuildEvidenceThatDoesNotMatchTheReviewedLocalPackage(
        reason: String,
        expected: String,
    ) {
        val invalid = manifest.required("receipt") as ObjectNode
        when (reason) {
            "different toolchain" -> invalid.put("toolchainId", "unreal-incompatible")
            "invalid digest" -> invalid.put("digest", "unknown")
            "wrong production state" -> invalid.put("producedOrReused", "pending")
            "directory as text" -> invalid.put("directory", "true")
            else -> invalid.put("directory", true)
        }

        val failure = assertThrows(IllegalArgumentException::class.java) { observed.record(event(invalid)) }

        assertEquals(expected, failure.message)
        assertTrue(observed.outputs.isEmpty())
    }

    @Test
    fun preservesTheSymbolsDirectoryOnlyAfterTheSdkReopensItsExactReceipt() {
        val original = symbols.required("receipt")
        replay.respond("receipts.open", symbols)

        val ref = observed.record(event(original)).single()

        val evidence = checkNotNull(ref.buildEvidence)
        assertTrue(evidence.directory)
        assertNull(evidence.report)
        assertEquals("unreal-symbols", ref.format)
        assertEquals(ref.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(ref.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun avoidsPublishingAnyDirectoryWhenItsSdkReceiptIsNoLongerCurrent() {
        val original = symbols.required("receipt")
        symbols.put("availability", "replaced").remove("contentUri")
        replay.respond("receipts.open", symbols)

        val failure = assertThrows(IllegalArgumentException::class.java) { observed.record(event(original)) }

        assertEquals("The SDK could not verify the native build directory receipt.", failure.message)
        assertTrue(observed.outputs.isEmpty())
        assertEquals(1L, replay.requestCount())
    }

    private fun buildRequest(record: JsonNode): BuildRequest {
        val captured =
            checkNotNull(javaClass.getResourceAsStream("/sdk-build-catalogues/course-pages.json"))
                .use { sdkIdeJson.readTree(it) }
        val pages = ArrayDeque(captured.items("development").toList())
        val catalogue =
            SdkBuildCatalogue().list(
                { _, _ -> Result.success(pages.removeFirst()) },
                replay.target,
                replay.scope.root,
            )
        val offered = (catalogue as Result.Success<List<BuildAction>>).value.single { it.id == "unreal-package-course" }
        val client = record.required("launch").strings("roleIds").single()
        val selection = offered.copy(profile = sdkIdeText(record, "profileId"), roles = listOf(client))
        val grant =
            ActionGrant(
                replay.target.workspace,
                selection.id,
                true,
                selection.selectionFingerprint,
                "Review Course package",
            )
        return BuildRequest(
            replay.target,
            selection.variant,
            client,
            selection.platform,
            selection.architecture,
            selection.profile,
            selection.id,
            grant,
            selection,
        )
    }

    private fun relocate(
        response: ObjectNode,
        file: Path,
    ) {
        val uri = file.toUri().toASCIIString()
        response.put("contentUri", uri)
        (response.required("receipt") as ObjectNode).put("uri", uri)
    }

    private fun event(receipt: JsonNode): JsonNode =
        sdkIdeJson.createObjectNode().apply {
            putArray("receipts").add(receipt)
        }
}
