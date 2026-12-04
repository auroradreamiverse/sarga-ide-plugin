package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedFrameSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReceiptProjectionValue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

/** Opens receipts from a reviewed Course pipeline that generated a map and imported a real Blender mesh. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ARTEFACT_PROJECT", matches = ".+")
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealArtefactIntegrationTest {
    @Test
    fun opensTheRetainedProjectMapAndBlenderImportAcrossReceiptPages() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_ARTEFACT_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("course-artefacts", root.toUri(), 1),
                ":",
                "course",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { sdk ->
            val provider = courseValue(sdk.bind(target)).artefacts
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null, limit = 1)
            val first = courseValue(provider.browse(query))
            val outputs = mutableListOf<ArtefactView>()
            var page = first
            while (true) {
                assertEquals(first.revision, page.revision)
                outputs.addAll(page.items)
                val cursor = page.next ?: break
                page = courseValue(provider.browse(query.copy(cursor = cursor)))
            }
            val stages =
                outputs.filter { it.metadata["pipelineRef"] == ":course-artefacts" }.groupBy { it.metadata["stageId"] }
            val nativeKinds =
                mapOf(
                    "descriptor" to "Unreal project descriptor",
                    "map" to "Unreal map",
                    "blender-import" to "Unreal asset",
                )
            for ((stage, kind) in nativeKinds) {
                val receipt = checkNotNull(stages[stage]).first()
                val opened = courseValue(provider.open(receipt.ref))
                assertEquals(receipt.ref, opened.ref)
                assertEquals(kind, opened.metadata["nativeKind"])
                assertEquals(receipt.ref.identity, sdkFixtureDigest(Path.of(opened.ref.uri)))
                if (stage == "descriptor") {
                    assertTrue(opened.representation.orEmpty().contains("PythonScriptPlugin"))
                }
                val projection = courseValue(provider.project(receipt.ref,
                    ReceiptProjectionSelection(ReceiptProjectionKind.NATIVE_INVENTORY, limit = 1)))
                val member = projection.items.single() as ReceiptProjectionValue.NativeEntry
                assertEquals(receipt.ref.identity, member.digest)
                assertEquals(Path.of(receipt.ref.uri).fileName.toString(), member.relativeLocator)
                val unknownDigest = "0".repeat(receipt.ref.identity.length)
                assertTrue(provider.open(receipt.ref.copy(identity = unknownDigest)) is Result.Failure)
            }
        }
    }
}

/** Reads both outputs from the authored arrival entry after a neutral board qualification run. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_TEST_UNREAL_BOARD_PROJECT", matches = ".+")
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealStoryboardMediaIntegrationTest {
    @Test
    fun reopensTheCutsceneAndAnimaticFrameFromTheirExactBoardEntry() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_TEST_UNREAL_BOARD_PROJECT"))).toRealPath()
        val target = TargetRef(WorkspaceRef("unreal-board", root.toUri(), 1), ":", "boards",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")), sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN)
        SargaSdkAdapter().use { sdk ->
            val provider = courseValue(sdk.bind(target))
            val board = courseValue(provider.storyboards.boards(target, null)).items.single()
            val opened = courseValue(provider.storyboards.openBoard(board.board))
            val outputs = opened.shots.single { it.id == "arrival" }.savedPreviews
                .filter { it.effectiveSettings["stageKind"] in setOf("sarga.unreal.cutscene@1", "sarga.unreal.animatic@1") }
            assertEquals(2, outputs.size)
            assertEquals(2, outputs.map { it.content.receiptId }.toSet().size)
            assertEquals(1, outputs.map { it.effectiveSettings.getValue("sequenceRevision") }.toSet().size)
            for (output in outputs) {
                val frame = courseValue(provider.media.savedFrame(SavedMediaSelection(output.content,
                    SavedFrameSelection("main", output.profileId, 0, "main"))))
                assertEquals(8L, frame.sourceFrame)
                assertEquals("png", frame.format)
            }
        }
    }
}
