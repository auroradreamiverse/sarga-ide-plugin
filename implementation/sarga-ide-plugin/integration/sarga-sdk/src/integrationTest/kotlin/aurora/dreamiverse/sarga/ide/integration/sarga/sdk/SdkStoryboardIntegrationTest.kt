package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path
import javax.imageio.ImageIO

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SdkStoryboardIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun reopensTheSelectedLotusBoardAndVerifiesTheHeroStillAgainstItsFile() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LOTUSRING_PROJECT"))).toRealPath()
        val projectDigest = sdkFixtureDigest(root.resolve("sarga.project.json"))
        val target =
            TargetRef(
                WorkspaceRef("lotus-editorial", root.toUri(), 1L),
                ":lotus-ring-production",
                "storyboards",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                projectDigest,
                SourceDialect.KOTLIN,
            )
        val selection =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                val page = value(boards.boards(target, null))
                assertTrue(page.revision.isNotBlank())
                page.items.single { it.title == "Lotus Diamond Ring Production" }.board
            }

        SargaSdkAdapter().use { reopened ->
            val boards = value(reopened.bind(target)).storyboards
            val view = value(boards.openBoard(selection))
            assertEquals(selection, view.board)
            assertEquals(selection.identity, checkNotNull(view.sdkIdentity).sourceDigest)
            val heroGroup = view.groups.single { it.id == "product-010-hero" }
            assertEquals("product-hero", heroGroup.parent)
            val hero = view.shots.single { it.id == heroGroup.entries.single() }
            val still = hero.media.single()
            val image = Path.of(still.uri)
            assertEquals("product_hero_key.png", image.fileName.toString())
            assertTrue(image.toRealPath().startsWith(root))
            assertEquals(still.identity, sdkFixtureDigest(image))

            val changed = boards.openBoard(selection.copy(identity = projectDigest)) as Result.Failure
            assertEquals("STORYBOARD_REVISION_CHANGED", changed.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PROJECT", matches = ".+")
    fun reopensDistinctUnrealCutsceneAndAnimaticFramesFromTheAuthoredShot() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_STORYBOARD_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("arrival-storyboard", root.toUri(), 1L),
                ":",
                "boards",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        val selection =
            SargaSdkAdapter().use { adapter ->
                val boards = value(adapter.bind(target)).storyboards
                value(boards.boards(target, null)).items.single { it.title == "Arrival" }.board
            }

        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val storyboard = value(providers.storyboards.openBoard(selection))
            val arrival = storyboard.shots.single { it.id == "arrival" }
            val receipts = arrival.media.filter { it.format == "unreal.storyboard.media" }
            assertEquals(2, receipts.map { checkNotNull(it.receiptId) }.toSet().size)
            val requestedFrame = 8L
            val kinds =
                receipts.map { receipt ->
                    val request = MediaRequest(target, receipt, "main", requestedFrame, requestedFrame, null, null)
                    val view = value(providers.media.preview(request))
                    assertEquals(receipt, view.source)
                    assertEquals(listOf(MediaRange("frames", requestedFrame, requestedFrame + 1)), view.availableRanges)
                    val preview = checkNotNull(view.preview)
                    val file = Path.of(preview.uri)
                    val png = checkNotNull(ImageIO.read(file.toFile()))
                    assertTrue(file.toRealPath().startsWith(root))
                    assertEquals(sdkFixtureDigest(file), preview.identity)
                    assertTrue(png.width > 0 && png.height > 0)
                    val earlier = request.copy(firstFrame = requestedFrame - 1, lastFrame = requestedFrame - 1)
                    val unavailable = value(providers.media.preview(earlier))
                    assertNull(unavailable.preview)
                    assertTrue(unavailable.diagnostics.any { it.code == "media.preview-unavailable" })
                    view.settings.getValue("kind")
                }
            assertEquals(setOf("cutscene", "animatic"), kinds.toSet())
        }
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
