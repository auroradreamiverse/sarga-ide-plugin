package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedMediaFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import com.google.gson.JsonParser
import org.eclipse.lsp4j.InitializedParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(180)
class RetainedEvidenceLanguageServerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_ARRIVAL_EVIDENCE", matches = ".+")
    fun preservesTheArrivalBoardAndExactShotMediaInTheirOwnMenus() {
        val evidence = Path.of(checkNotNull(System.getenv("SARGA_LSP_ARRIVAL_EVIDENCE")))
        val host = JsonParser.parseString(Files.readString(evidence.resolve("sdk-host.jsonl"))).asJsonObject
        val root = Path.of(URI(host.get("workspaceUri").asString)).toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(root.toUri())))
            val gallery = value(server.projectStoryboards(ProjectViewQuery(opened.workspace)))
            val board = value(server.storyboard(gallery.items.single { it.title == "Arrival" }.board))
            val shot = board.shots.single { it.id == "arrival" }
            assertEquals(
                2,
                shot.savedPreviews
                    .mapNotNull { it.content.receiptId }
                    .toSet()
                    .size,
            )
            val boardQuery = StoryboardActionQuery(board.board)
            val whole = value(server.actionContext(boardSelection(boardQuery)))
            assertTrue(whole.actions.any { it.id == "storyboard.open" })
            assertFalse(whole.actions.any { it.id == "storyboard.open-shot" })
            assertEquals(board.timing != null, whole.actions.any { it.id == "storyboard.timeline" })
            assertEquals(board.savedPreviews.isNotEmpty(), whole.actions.any { it.id == "storyboard.saved-media" })

            val shotQuery = boardQuery.copy(shotId = shot.id)
            val menu = value(server.actionContext(boardSelection(shotQuery)))
            val playback =
                menu.actions
                    .single { it.id == "storyboard.saved-media" }
                    .candidates
                    .single()
            assertEquals(shot.id, playback.evidence?.shotId)
            assertEquals(board.board, playback.evidence?.ref)
            assertTrue(menu.actions.any { it.id == "storyboard.open-shot" })
            assertFalse(menu.actions.any { it.id == "storyboard.open" })
            assertProductionChoices(server, shotQuery, menu)

            val retainedShot = value(server.shot(ShotSelection(board.board, shot.id)))
            assertEquals(shot, retainedShot)
            val missingId = "removed-arrival"
            val missingSelection = await(server.actionContext(boardSelection(shotQuery.copy(shotId = missingId))))
            assertNull(missingSelection.value)
            assertEquals("actions.shot", missingSelection.diagnostics.single().code)
            val missingPreview = await(server.shotPreview(ShotPreview(board.board, missingId, Duration.ZERO)))
            assertNull(missingPreview.value)
            assertEquals("storyboard.shot", missingPreview.diagnostics.single().code)
            val beforeTimeline = await(server.shotAt(BoardTime(board.board, Duration.ofSeconds(-1))))
            assertNull(beforeTimeline.value)
            assertEquals("storyboard.time", beforeTimeline.diagnostics.single().code)

            val earlier = board.board.copy(identity = "0".repeat(board.board.identity.length))
            val rejected = await(server.storyboard(earlier))
            assertNull(rejected.value)
            val oldMenu = await(server.actionContext(boardSelection(shotQuery.copy(board = earlier))))
            assertNull(oldMenu.value)
            assertEquals(rejected.diagnostics, oldMenu.diagnostics)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun offersOnlyTheRetainedCoursePackageEntriesForItsPublishedRole() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(project.toUri())))
            val model = opened.targets.single { it.ref.target == "course" }
            val role = checkNotNull(model.gameTarget).target.role
            val results = value(server.artefacts(ArtefactQuery(model.ref, null, null, null, limit = 100)))
            val retained = results.items.single { it.ref.receiptId == receipt }.ref
            val launch = checkNotNull(retained.launch)
            assertTrue(role in launch.roles && launch.entries.isNotEmpty())

            val subject = ActionContextSubject(evidence = ActionEvidenceSelection(result = retained))
            val query = ActionContextSelection(subject, opened.workspace)
            val menu = value(server.actionContext(query))
            val saved = menu.actions.single { it.id == "run.saved-build" }
            assertEquals(launch.entries, saved.candidates.map { it.entryId })
            assertTrue(
                saved.candidates.all { it.role == role && it.evidence?.ref == retained && it.target == model.ref },
            )
            assertEquals(
                launch.buildFingerprint,
                saved.candidates
                    .first()
                    .evidence
                    ?.ref
                    ?.launch
                    ?.buildFingerprint,
            )

            val frame = SavedMediaFrame("beauty", "sarga.blender.render-tool", 0, "main")
            val badEvidence =
                listOf(
                    ActionEvidenceSelection(result = retained.copy(receiptId = ""), frame = frame),
                    ActionEvidenceSelection(result = retained, frame = frame.copy(ordinal = -1)),
                    ActionEvidenceSelection(result = retained, frame = frame.copy(product = "")),
                )
            for (evidence in badEvidence) {
                val subjectWithFrame = ActionContextSubject(evidence = evidence)
                val denied = await(server.actionContext(ActionContextSelection(subjectWithFrame, opened.workspace)))
                assertNull(denied.value)
                assertEquals("actions.media-frame", denied.diagnostics.single().code)
            }
            assertEquals(menu, value(server.actionContext(query)))

            val earlier = opened.workspace.copy(revision = opened.workspace.revision - 1)
            val stale = await(server.actionContext(query.copy(workspace = earlier)))
            assertNull(stale.value)
            assertEquals("actions.workspace-stale", stale.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun refusesSavedGameLaunchUntilTheEditorSuppliesTheExactReceiptAndApproval() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(project.toUri())))
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val page = value(server.artefacts(ArtefactQuery(target, null, null, null, limit = 100)))
            val retained = page.items.single { it.ref.receiptId == receipt }.ref
            val launch = checkNotNull(retained.launch)
            val grant =
                ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Review the selected Course entry")
            val selected =
                LaunchRequest(
                    target = target,
                    build = retained,
                    destinationId = "desktop-packaged",
                    variant = launch.variant,
                    entry = launch.entries.first(),
                    map = null,
                    arguments = emptyList(),
                    roles = launch.roles,
                    debug = false,
                    grant = grant,
                )
            val oldGraph = target.copy(graphFingerprint = "earlier-course-graph")
            val cases =
                listOf(
                    selected.copy(grant = grant.copy(trusted = false)) to "execution.unapproved",
                    selected.copy(build = null) to "run.build-required",
                    selected.copy(target = oldGraph) to "workspace.target",
                )
            for ((input, code) in cases) {
                val denied = await(server.runExisting(WorkflowRequest(input)))
                assertNull(denied.value)
                assertEquals(if (input.target == target) OperationPhase.FAILED else null, denied.phase)
                assertEquals(code, denied.diagnostics.single().code)
            }

            val detached = retained.copy(target = null)
            val unowned = await(server.runExisting(WorkflowRequest(selected.copy(build = detached))))
            assertNull(unowned.value)
            assertEquals(OperationPhase.FAILED, unowned.phase)
            assertEquals("artefact.scope", unowned.diagnostics.single().code)
            val missingPackage = project.resolve("nonexistent-course-package").toUri()
            val missing =
                retained.copy(
                    uri = missingPackage,
                    identity = "0".repeat(64),
                    receiptId = "discarded-course-build",
                    launch = null,
                )
            val unavailable = await(server.openArtefact(missing))
            assertNull(unavailable.value)
            assertTrue(unavailable.diagnostics.isNotEmpty())
            val neverLaunch = selected.copy(build = missing, destinationId = "unavailable-course-destination")
            val refused = await(server.runExisting(WorkflowRequest(neverLaunch)))
            assertNull(refused.value)
            assertEquals(OperationPhase.FAILED, refused.phase)
            assertEquals(unavailable.diagnostics, refused.diagnostics)
            assertFalse(Files.exists(Path.of(missingPackage)))

            val selection = ActionEvidenceSelection(result = retained, asset = retained)
            val ambiguous = ActionContextSubject(evidence = selection)
            val rejected = await(server.actionContext(ActionContextSelection(ambiguous, opened.workspace)))
            assertNull(rejected.value)
            assertEquals("actions.evidence", rejected.diagnostics.single().code)
            assertEquals(retained, value(server.openArtefact(retained)).ref)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_REGISTERED_STARTER_EVIDENCE", matches = ".+")
    fun keepsPublishedContentAndRuntimeTargetsInTheirOwnExecutionMenus() {
        val record = Path.of(checkNotNull(System.getenv("SARGA_LSP_REGISTERED_STARTER_EVIDENCE")))
        val evidence = JsonParser.parseString(Files.readString(record)).asJsonObject
        val root = Path.of(URI(evidence.get("projectUri").asString)).toRealPath()
        val declaration = root.resolve("sarga.project.json")
        val reviewed = Files.readString(declaration)
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(root.toUri())))
            val games = opened.targets.filter { it.gameTarget != null }
            val content = games.single { it.gameTarget?.target?.role == "content" }
            val live = games.filter { it.ref != content.ref }
            assertEquals(
                setOf("editor", "client", "dedicatedServer"),
                live.mapNotNull { it.gameTarget?.target?.role }.toSet(),
            )
            val gameActionIds = setOf("game.destination", "game.run", "game.debug")
            val contentSubject = ActionContextSubject(target = content.ref)
            val assetMenu = value(server.actionContext(ActionContextSelection(contentSubject, opened.workspace)))
            assertTrue(assetMenu.actions.none { it.id in gameActionIds })
            val contentBuild = assetMenu.actions.single { it.id == "game.build" }
            assertTrue(contentBuild.candidates.isNotEmpty())
            assertTrue(contentBuild.candidates.all { it.target == content.ref })

            for (game in live) {
                val selection = ActionContextSelection(ActionContextSubject(target = game.ref), opened.workspace)
                val menu = value(server.actionContext(selection))
                assertEquals(game.ref, menu.scope.preferredTarget)
                val actions = menu.actions.associateBy { it.id }
                assertTrue("game.results" !in actions)
                for (id in gameActionIds + setOf("game.build")) {
                    val choices = actions.getValue(id).candidates
                    assertTrue(choices.isNotEmpty(), id)
                    assertTrue(choices.all { it.target == game.ref }, id)
                }
            }

            val projectSubject = ActionContextSubject(resource = root.toUri())
            val rootMenu = value(server.actionContext(ActionContextSelection(projectSubject, opened.workspace)))
            val build = rootMenu.actions.single { it.id == "game.build" }
            assertEquals(games.map { it.ref }.toSet(), build.candidates.map { it.target }.toSet())
            for (id in gameActionIds) {
                val choices = rootMenu.actions.single { it.id == id }.candidates
                assertEquals(live.map { it.ref }.toSet(), choices.map { it.target }.toSet())
                for (choice in choices) {
                    if (choice.entryId == null && id != "game.destination") {
                        assertNotNull(choice.diagnostic)
                    }
                }
            }
            assertEquals(reviewed, Files.readString(declaration))
        }
    }

    private fun assertProductionChoices(
        server: TestServer,
        query: StoryboardActionQuery,
        menu: ActionContextResult,
    ) {
        val reviewed = await(server.storyboardActions(query))
        val production = menu.actions.singleOrNull { it.id == "storyboard.produce" }
        val choices = reviewed.value.orEmpty()
        if (choices.isEmpty() && reviewed.diagnostics.isEmpty()) {
            assertNull(production)
        } else {
            val offered = checkNotNull(production)
            assertEquals(choices, offered.candidates.map { it.evidence?.storyboardAction })
            assertTrue(offered.candidates.all { it.evidence?.shotId == query.shotId })
            if (choices.isEmpty()) assertEquals(reviewed.diagnostics.firstOrNull(), offered.diagnostic)
        }
    }

    private fun boardSelection(query: StoryboardActionQuery): ActionContextSelection {
        val subject = ActionContextSubject(evidence = ActionEvidenceSelection(storyboard = query))
        return ActionContextSelection(subject, checkNotNull(query.board.target).workspace)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(60, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}
