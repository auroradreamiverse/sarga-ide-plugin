package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import aurora.dreamiverse.sarga.ide.adapter.languageserver.SargaClientComposition
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SdkBindings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class BoundClientsIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun keepsEditorClientCallsScopedToTheSelectedLotusRingTarget() {
        val root = Path.of(System.getenv("SARGA_LOTUSRING_PROJECT")).toRealPath()
        val moduleRoot = root.resolve("storyboards/lotus-ring-production")
        val target = target(root, ":lotus-ring-production", "storyboards").copy(moduleRoot = moduleRoot.toUri())
        val document = moduleRoot.resolve("src/main/sarga/artwork/lotus/storyboards/LotusProductionStoryboard.sarga")
        val saved = Files.readString(document)
        val source = SourceSnapshot(target, document.toUri(), 1L, "$saved\nfun unfinishedPreview(")
        SargaClientComposition().use { composition ->
            val clients = value(composition.bindClients(target))
            assertEquals("project.stale", failure(clients.project.current(target.workspace)))
            assertUnsavedAnalysis(clients.authoring, source, saved)
            assertEquals("local", value(clients.execution.destinations(target)).single().id)
            assertBoardPreview(clients.creative, target)

            val grant = ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "check-preview")
            clients.verification.run(TestRunRequest(emptyList(), null, emptyList(), grant)).events().use { events ->
                assertEquals("testing.selection", failure(checkNotNull(events.toList().last().terminal)))
            }
            val local = value(clients.delivery.channels(target)).single { it.id == "local-package-review" }
            assertEquals(target, local.target)
        }
    }

    @Test
    fun retainsTheSdkConnectionUntilTheOwningWorkspaceIsClosed() {
        val sessions = SdkBindings()
        val target = target(sandbox, ":", "main")
        SargaSdkAdapter(sessions).use { adapter ->
            val bound = value(adapter.bind(target)).project
            val capabilities = value(bound.capabilities(target))

            bound.close(target.workspace)

            assertEquals(capabilities, value(bound.capabilities(target)))
            assertEquals(setOf(target.workspace to target.sdk), sessions.pinnedSdk.keys)
            adapter.close(target.workspace)
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    fun createsOnlyTheFilesAndRegistrationsInTheReviewedSdkStarter() {
        val root = sandbox.toRealPath()
        val target = target(root, ":", "main")
        SargaClientComposition().use { composition ->
            val project = value(composition.bindClients(target)).project
            val opened = value(project.open(root.toUri()))
            val query =
                ScaffoldStarterQuery(
                    opened.workspace,
                    root.toUri(),
                    "project",
                    target.sdk,
                    opened.dialect,
                    listOf(":main"),
                )
            val starter = value(project.starters(query)).single { it.id == "model-test" }
            assertEquals(query.targetIds, starter.targetFilter)
            val catalogueRevision = checkNotNull(starter.catalogueRevision)
            val staleStarter = starter.copy(catalogueRevision = "stale-$catalogueRevision")
            val stale = project.preview(starterRequest(query, staleStarter))
            assertEquals("sdk.starter-stale", assertInstanceOf<Result.Failure>(stale).diagnostics.single().code)
            assertRestoredUnfilteredStarter(project, query)
            val request = starterRequest(query, starter)
            val plan = value(project.preview(request))
            val review = checkNotNull(plan.review)
            val selection = checkNotNull(review.selection)
            assertEquals(starter, selection.starter)
            assertEquals(query.dialect, selection.dialect)
            assertFalse(Files.exists(Path.of(plan.destination)))

            val grant = ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "reviewed starter")
            assertEquals(plan.destination, value(project.create(plan, grant)))
            assertEquals(setOf(":main", ":smoke"), review.registrations.flatMap { it.targetIds }.toSet())
            for (file in review.files) {
                val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(file.path)))
                assertEquals(file.after.digest, HexFormat.of().formatHex(digest))
            }
            val published = WorkspaceRef("published-starter", plan.destination, 1)
            SargaSdkAdapter().use { sdk ->
                val declared = value(sdk.declaredTargets(published, query.dialect))
                assertEquals(setOf("main", "smoke"), declared.targets.map { it.ref.target }.toSet())
                assertEquals(Path.of(plan.destination), Path.of(declared.modules.getValue(":")))
                assertTrue(declared.targets.all { it.ref.workspace == published && it.ref.dialect == query.dialect })
                assertEquals(declared.fingerprint, value(sdk.declaredTargets(published, query.dialect)).fingerprint)
            }
        }
    }

    private fun assertRestoredUnfilteredStarter(
        project: ProjectClientApi,
        query: ScaffoldStarterQuery,
    ) {
        val unfiltered = query.copy(targetIds = null)
        val offered = value(project.starters(unfiltered)).single { it.id == "model-test" }
        val restored =
            ScaffoldStarter(
                offered.id,
                offered.revision,
                offered.toolchainId,
                offered.wrapperMode,
                offered.parentModuleIds,
                offered.targetIds,
                offered.prerequisites,
                offered.catalogueRevision,
                offered.toolchain,
            )
        val preview = value(project.preview(starterRequest(unfiltered, restored)))
        assertEquals(offered, preview.review?.selection?.starter)
        assertFalse(Files.exists(Path.of(preview.destination)))
    }

    private fun starterRequest(
        query: ScaffoldStarterQuery,
        starter: ScaffoldStarter,
    ) = ScaffoldRequest(
        query.workspace,
        query.parent,
        "lotus-lighting-review",
        query.kind,
        query.sdk,
        query.dialect,
        null,
        emptyList(),
        emptySet(),
        emptyList(),
        true,
        selectedStarter = starter,
    )

    private fun assertUnsavedAnalysis(
        authoring: AuthoringClientApi,
        source: SourceSnapshot,
        saved: String,
    ) {
        val analysis = value(authoring.update(source))
        assertEquals(source, analysis.source)
        assertTrue(analysis.outline.any { it.label == "LotusProductionStoryboard" })
        assertTrue(analysis.diagnostics.mapNotNull { it.authored }.any { it.range.start >= saved.length })
        assertEquals(saved, Files.readString(Path.of(source.uri)))
    }

    private fun assertBoardPreview(
        creative: CreativeClientApi,
        target: TargetRef,
    ) {
        val header = value(creative.boards(target, null)).items.single()
        val board = value(creative.board(header.board))
        val shot = value(creative.shot(board.board, "entry-c9a05"))
        val preview = value(creative.shotPreview(board.board, shot.id, Duration.ZERO))
        assertEquals(shot.media.single(), preview.source)
        assertEquals(target, preview.source.target)
        assertEquals("product_hero_key.png", Path.of(checkNotNull(preview.resource)).fileName.toString())
    }

    private fun target(
        root: Path,
        module: String,
        name: String,
    ): TargetRef =
        TargetRef(
            WorkspaceRef("shared-client-review", root.toUri(), 1L),
            module,
            name,
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "review-1",
            SourceDialect.KOTLIN,
        )

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }

    private fun failure(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code
}
