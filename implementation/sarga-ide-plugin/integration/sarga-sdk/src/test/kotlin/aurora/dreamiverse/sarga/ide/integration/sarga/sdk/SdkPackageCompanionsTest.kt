package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkPackageCompanionsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var companions: SdkPackageCompanions
    private lateinit var parent: ArtefactView
    private lateinit var pages: List<ObjectNode>

    @BeforeEach
    fun loadTheNativeInventoryFromTheCoursePackage() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-sdk-host")
        Files.writeString(replay.scope.root.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        companions = SdkPackageCompanions(SdkSavedReceipts(replay.channel))
        val fixture =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-package-companions.json"))
                .use { sdkIdeJson.readTree(it) }
        val native = fixture.required("parent")
        val view =
            SdkReceiptRecord(native.required("receipt"), replay.scope, sdkIdeText(native, "availability"))
                .summary(replay.target, emptyList())
        parent = view.copy(metadata = view.metadata + ("nativeKind" to "Unreal build receipt"))
        pages = fixture.items("pages").map { it as ObjectNode }
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun includesOnlyCurrentRelatedPackageChildrenFromAllPages() {
        val replaced = pages[0].items("items").first() as ObjectNode
        replaced.put("availability", "replaced")
        val unrelated = pages[1].items("items").first() as ObjectNode
        unrelated.putArray("dependencyReceiptIds").add("another-package")
        pages.forEach { replay.respond("receipts.list", it) }
        val view = (companions.include(replay.scope, parent) as Result.Success).value
        assertEquals(parent.ref, view.ref)
        assertEquals(
            mapOf("unreal-cooked-file" to 8, "unreal-build-log" to 5, "unreal-symbols" to 1),
            view.entries.groupingBy { it.format }.eachCount(),
        )
        val next = replay.payload(1)
        assertEquals(parent.ref.nativeOperationId, sdkIdeText(next, "operationId"))
        assertEquals(parent.metadata["stageId"], sdkIdeText(next, "stageId"))
        assertEquals(sdkIdeText(pages[0], "nextCursor"), sdkIdeText(next, "cursor"))
    }

    @ParameterizedTest
    @CsvSource(
        "cursor,The SDK repeated its package inventory cursor.",
        "revision,Sarga changed the package inventory during discovery.",
    )
    fun refusesToMergeAnInconsistentInventory(
        scenario: String,
        message: String,
    ) {
        // Use the real pages with one altered field to simulate a continuation the SDK cannot emit on demand.
        replay.respond("receipts.list", pages[0])
        val second = pages[1]
        if (scenario == "cursor") {
            second.put("nextCursor", sdkIdeText(pages[0], "nextCursor"))
        } else {
            second.put("revision", "unrelated-inventory")
        }
        replay.respond("receipts.list", second)
        val error = assertThrows(IllegalArgumentException::class.java) { companions.include(replay.scope, parent) }
        assertEquals(message, error.message)
        assertEquals(2L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("ordinary file", "unrecorded operation", "missing stage")
    fun doesNotGuessCompanionsWhenAnOutputHasNoUnrealPackageScope(reason: String) {
        val standalone =
            when (reason) {
                "ordinary file" -> parent.copy(metadata = parent.metadata - "nativeKind")
                "unrecorded operation" -> parent.copy(ref = parent.ref.copy(nativeOperationId = null))
                else -> parent.copy(metadata = parent.metadata - "stageId")
            }

        val view = (companions.include(replay.scope, standalone) as Result.Success).value

        assertEquals(standalone, view)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @CsvSource("operationId", "stageId")
    fun keepsAnUnrealBuildLogOutOfAnotherPackagesCompanions(field: String) {
        val rows = pages.flatMap { it.items("items").toList() }
        val foreign = rows.first { it.path("format").textValue() == "unreal-build-log" } as ObjectNode
        foreign.put(field, "different-build")
        pages.forEach { replay.respond("receipts.list", it) }

        val view = (companions.include(replay.scope, parent) as Result.Success).value

        assertEquals(parent.ref, view.ref)
        assertNull(view.entries.firstOrNull { it.receiptId == sdkIdeText(foreign, "receiptId") })
        assertEquals(
            rows.count { it.path("format").textValue() == "unreal-build-log" } - 1,
            view.entries.count { it.format == "unreal-build-log" },
        )
    }

    @Test
    fun reportsAFailedContinuationWithoutReturningAPartialInventory() {
        replay.respond("receipts.list", pages[0])
        replay.fail("receipts.list", "RECEIPT_CURSOR_INVALID")
        val failure = companions.include(replay.scope, parent) as Result.Failure
        assertEquals("RECEIPT_CURSOR_INVALID", failure.diagnostics.single().code)
    }
}
