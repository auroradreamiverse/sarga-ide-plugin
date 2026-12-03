package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
class StoryboardServiceIntegrationTest {
    @Test
    fun `selects the exact LotusRing production entry and its registered image`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val service = StoryboardService(success(sdk.bind(target)).storyboards)
            val page = success(service.boards(target, null))
            val entry = page.items.single()
            val view = success(service.open(entry.board))
            assertTrue(page.revision.isNotBlank())
            assertEquals("sdk-storyboard", entry.board.format)
            assertEquals(view.board.identity, view.sdkIdentity?.sourceDigest)
            assertNull(page.next)
            assertEquals("Lotus Diamond Ring Production", view.title)
            assertEquals(14, view.shots.size)
            val parent = view.groups.single { it.id == "product-010-hero" }
            assertEquals("product-hero", parent.parent)
            assertEquals(listOf("entry-c9a05"), parent.entries)
            val shot = success(service.shot(view.board, parent.entries.single()))
            assertEquals(view.shots.first(), shot)
            assertEquals("Lotus diamond ring product hero", shot.title)
            assertEquals(Duration.ofMillis(42), shot.length)
            assertNull(shot.start)
            val media = shot.media.single()
            val image = Path.of(media.uri)
            assertEquals("product_hero_key.png", image.fileName.toString())
            assertEquals(digest(image), media.identity)
            assertEquals(view, success(service.open(view.board)))
        }
    }

    @Test
    fun `reports the actual CLI limits and rejects a different saved revision`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            assertTrue("typed storyboard catalogue" in success(providers.project.capabilities(target)).available)
            val service = StoryboardService(providers.storyboards)
            val view = success(service.boards(target, null)).items.single()
            val alteredRef =
                view.board.copy(
                    identity = digest(Path.of(target.workspace.root).resolve("sarga.project.json")),
                )
            assertEquals(
                "STORYBOARD_REVISION_CHANGED",
                (service.open(alteredRef) as Result.Failure).diagnostics.single().code,
            )
            assertTrue(success(service.actions(StoryboardActionQuery(view.board))).isEmpty())
            assertEquals(
                "storyboard.timeline-unavailable",
                (service.shotAt(view.board, Duration.ZERO) as Result.Failure).diagnostics.single().code,
            )
            val approved = ActionGrant(target.workspace, "storyboard.run", true, target.graphFingerprint, "approved")
            val missing =
                service
                    .run(
                        view.board,
                        approved,
                    ).events()
                    .use { it.toList().last().terminal } as Result.Failure
            assertEquals("storyboard.action-required", missing.diagnostics.single().code)
            val declined =
                service.run(view.board, approved.copy(trusted = false)).events().use {
                    it.toList().single().terminal
                } as Result.Failure
            assertEquals("storyboard.unapproved", declined.diagnostics.single().code)
        }
    }

    private fun target(): TargetRef {
        val root = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath()
        val sdk = System.getenv("SARGA_SDK_EXECUTABLE")
        return TargetRef(WorkspaceRef("lotusring", root.toUri(), 1), ":lotus-ring-production", "storyboards",
            sdk, "production", SourceDialect.KOTLIN)
    }

    private fun digest(file: Path): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
