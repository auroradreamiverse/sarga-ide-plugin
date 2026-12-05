package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

/** Uses the recorded Course descriptor and varies replies that the installed editor cannot deliberately emit. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkAssetEditorHandoffTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var descriptor: Path
    private lateinit var lease: Path
    private lateinit var receipt: ObjectNode
    private lateinit var ref: ArtefactRef
    private lateinit var assets: SdkAssets
    private lateinit var grant: ActionGrant

    @BeforeEach
    fun reviewTheVerifiedCourseProjectReceipt() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        descriptor = copyNativePreview("Course.uproject", project)
        lease = Files.createDirectories(project.resolve(".sarga/editor-handoffs").resolve(OPERATION))
        val current = nativePreviewReply("descriptor-receipt.json")
        current.put("contentUri", descriptor.toUri().toASCIIString())
        receipt = (current.required("receipt") as ObjectNode).put("uri", descriptor.toUri().toASCIIString())
        ref = SdkReceiptRecord(receipt, replay.scope, "current").summary(replay.target, emptyList()).ref
        assertEquals(artefactDigest(descriptor), ref.identity)
        assets = SdkAssets(replay.channel)
        grant =
            ActionGrant(
                replay.target.workspace,
                "asset.open-native",
                true,
                replay.target.graphFingerprint,
                "Review Course",
            )
        replay.respond("receipts.open", current)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @ParameterizedTest
    @CsvSource("direct", "leased")
    fun opensTheReviewedDescriptorOrItsExactNativeLease(location: String) {
        val path = if (location == "direct") descriptor else Files.copy(descriptor, lease.resolve(descriptor.fileName))
        complete(handoff(path))

        val opened = assets.openNative(ref, grant) as Result.Success

        assertEquals(path.toUri(), opened.value)
        val selection = replay.payload(1)
        assertEquals(ref.receiptId, sdkIdeText(selection, "receiptId"))
        assertEquals(ref.identity, sdkIdeText(selection, "expectedDigest"))
        assertEquals(ref.identity, sdkIdeText(selection.required("review"), "planRevision"))
        assertTrue(sdkIdeText(selection.required("review"), "authorizationRef").isNotBlank())
        assertEquals(OPERATION, sdkIdeText(replay.payload(2).required("operation"), "operationId"))
    }

    @ParameterizedTest
    @CsvSource(
        "foreign operation,Sarga opened a different receipt or editor profile.",
        "foreign profile,Sarga opened a different receipt or editor profile.",
        "foreign receipt,Sarga opened a different receipt or editor profile.",
        "changed digest,Sarga opened a different receipt or editor profile.",
        "unrelated path,Sarga returned an unrelated native editor locator.",
        "directory,Sarga returned an unrelated native editor locator.",
        "missing file,Sarga returned an unrelated native editor locator.",
        "alias,Sarga returned an unrelated native editor locator.",
    )
    fun refusesNativeResultsThatDoNotIdentifyTheReviewedDescriptor(
        reason: String,
        message: String,
    ) {
        val copied = Files.copy(descriptor, lease.resolve(descriptor.fileName))
        val path =
            when (reason) {
                "unrelated path" -> Files.copy(descriptor, replay.scope.root.resolve("Unreviewed.uproject"))
                "directory" -> lease
                "missing file" -> lease.resolve("Missing.uproject")
                "alias" -> Files.createSymbolicLink(lease.resolve("Alias.uproject"), copied.fileName)
                else -> copied
            }
        val reply = handoff(path)
        val echoed = reply.required("receipt") as ObjectNode
        when (reason) {
            "foreign operation" -> reply.put("operationId", "unrelated")
            "foreign profile" -> reply.put("toolProfileId", "blender-native")
            "foreign receipt" -> echoed.put("receiptId", "other-course-descriptor")
            "changed digest" -> echoed.put("digest", "0".repeat(64))
        }
        complete(reply)

        val rejected = assets.openNative(ref, grant) as Result.Failure

        assertEquals(message, rejected.diagnostics.single().message)
        assertEquals(3L, replay.requestCount())
    }

    @Test
    fun returnsTheNativeDiagnosticWhenTheReviewedEditorCannotStart() {
        admit()
        val end = terminal().put("status", "failed")
        end
            .putArray("diagnostics")
            .addObject()
            .put("code", "UNREAL_EDITOR_UNAVAILABLE")
            .put("message", "The installed Unreal editor is unavailable.")
        replay.records("operation.observe", listOf(end), 1)
        val declined = assets.openNative(ref, grant) as Result.Failure
        assertEquals("UNREAL_EDITOR_UNAVAILABLE", declined.diagnostics.single().code)
        assertEquals(3L, replay.requestCount())
    }

    private fun handoff(path: Path): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("operationId", OPERATION)
            .put("toolProfileId", "unreal-editor")
            .put("nativeUri", path.toUri().toASCIIString())
            .set<ObjectNode>("receipt", receipt.deepCopy())

    private fun complete(reply: ObjectNode) {
        admit()
        val end = terminal().put("status", "ok").set<ObjectNode>("result", reply)
        replay.records("operation.observe", listOf(end), 0)
    }

    private fun admit() {
        val accepted = sdkIdeJson.createObjectNode().put("status", "accepted").put("operationId", OPERATION)
        accepted
            .putObject("result")
            .put("operationId", OPERATION)
            .put("hostGeneration", "recorded-sdk-host")
            .put("admittedRevision", "course-editor-handoff")
        replay.records("assets.editor.open", listOf(accepted), 0)
    }

    private fun terminal(): ObjectNode =
        sdkIdeJson.createObjectNode().put("type", "terminal").put("operationId", OPERATION)

    private companion object {
        const val OPERATION = "70b29316-31cd-48c8-98fe-b09bcdb5010f"
    }
}
