package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class SdkStoryboardIntegrationTest {
    @Test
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

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
