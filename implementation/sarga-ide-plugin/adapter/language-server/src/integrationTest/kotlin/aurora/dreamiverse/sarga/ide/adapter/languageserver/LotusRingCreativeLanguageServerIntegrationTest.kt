package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.Gson
import com.google.gson.JsonParser
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LOTUS_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(LOTUS_WORKFLOW_TIMEOUT_SECONDS)
class LotusRingCreativeLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun opensTheReviewedLotusRingBoardAndItsAssetOnTheWire() =
        withPublishedLotusRing { server, graph ->
            val target = graph.selected(":lotus-ring-production", "storyboards")
            val board = value(server.storyboards(BoardList(target))).items.single()
            val view = value(server.storyboard(board.board))
            assertEquals(board.board, view.board)
            val hero = value(server.shot(ShotSelection(view.board, "entry-c9a05")))
            val media = hero.media.single()
            assertEquals(
                "storyboard.timeline-unavailable",
                failure(server.shotAt(BoardTime(view.board, Duration.ZERO))),
            )

            val preview = value(server.shotPreview(ShotPreview(view.board, hero.id, Duration.ZERO, media)))
            assertEquals(media, preview.source)
            val byShot = value(server.shotPreview(ShotPreview(view.board, hero.id, Duration.ZERO)))
            assertEquals(preview, byShot)
            assertEquals(view.board.identity, preview.metadata["boardRevision"])
            assertEquals("product_hero_key.png", Path.of(checkNotNull(preview.resource)).fileName.toString())
            val direct = value(server.previewMedia(MediaRequest(target, media, null, null, null, null, null)))
            val comparison = value(server.compareMedia(Comparison(preview.copy(metadata = direct.metadata), direct)))
            assertTrue(comparison.differences.isEmpty())
            assertEquals("media.seek-unavailable", failure(server.seek(MediaTime(preview, Duration.ZERO))))

            val search = AssetQuery(target, "product_hero_key", null, null, null, listOf(media.uri))
            assertEquals(
                media.identity,
                value(server.assets(search))
                    .items
                    .single()
                    .asset.identity,
            )
            val asset = value(server.asset(media))
            assertEquals(media, asset.asset)
            assertTrue(value(server.compareAssets(Comparison(asset, asset))).differences.isEmpty())
            assertEquals(media, value(server.openArtefact(media)).ref)
            assertTrue(value(server.artefacts(ArtefactQuery(target, "jar", null, null))).items.isEmpty())

            val stale = media.copy(target = target.copy(graphFingerprint = "prior-graph"))
            assertEquals("workspace.target", failure(server.openArtefact(stale)))
            verifyAvailableMediaActions(server, target, media)
            verifyContextualEvidence(server, StoryboardActionQuery(view.board, hero.id), media)
        }

    @Test
    fun preservesTheReviewedPipelineAndRequiresApprovalToRunIt() =
        withLotusRing { server, graph ->
            val target = graph.selected(":lotus-ring", "main")
            val query = PipelineQuery(target, "lotus-m1-studio-assets", null, grant(target, "pipeline.discover"))
            val pipeline = value(server.pipelines(query)).items.single()
            val ref = checkNotNull(pipeline.ref)
            assertEquals(":lotus-m1-studio-assets", pipeline.id)
            assertEquals(target, ref.target)
            val inspect =
                PipelineRequest(target, ref, null, emptyList(), null, grant(target, "pipeline.inspect"), pipeline)
            val workflow = value(server.pipelineGraph(inspect))
            assertEquals(ref, workflow.pipeline)
            val priorGraph = inspect.copy(graphRevision = "previous-graph")
            assertEquals("pipeline.graph-changed", failure(server.pipelineGraph(priorGraph)))
            assertTrue(workflow.nodes.any { it.id == "cup-petal-json/build" })
            val reviewed = inspect.copy(graphRevision = workflow.revision, stageId = "cup-petal-json/build")
            val contextual = PipelineContextSelection(reviewed, workflow)
            val selection =
                ActionContextSelection(ActionContextSubject(workflow = ActionWorkflowSelection(pipeline = contextual)))
            val actions = value(server.actionContext(selection)).actions
            val start = actions.single { it.id == "pipeline.run-stage" }.candidates.single()
            assertEquals(reviewed.copy(grant = null), start.workflow?.pipeline)
            val gson = Gson()
            val input = gson.toJsonTree(reviewed).asJsonObject.apply { remove("inputBindings") }
            val withoutBindings = contextual.copy(request = gson.fromJson(input, PipelineRequest::class.java))
            val unboundQuery =
                selection.copy(
                    subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipeline = withoutBindings)),
                )
            val unbound = value(server.actionContext(unboundQuery)).actions.single { it.id == "pipeline.run-stage" }.candidates.single()
            assertEquals(reviewed.copy(grant = null), unbound.workflow?.pipeline)
            val stale = contextual.copy(request = reviewed.copy(graphRevision = "previous-graph"))
            val staleQuery =
                selection.copy(
                    subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipeline = stale)),
                )
            assertEquals("actions.pipeline-graph", failure(server.actionContext(staleQuery)))
            assertEquals("pipeline.unapproved", failure(server.runPipeline(WorkflowRequest(inspect))))
        }

    @Test
    fun attributesTwoPublishedLotusPlansInOneFileToTheirOwnDeclarations() =
        withLotusAuthoredSources { server, graph ->
            val target = graph.selected(":", "component-band")
            val module = Path.of(target.moduleRoot ?: target.workspace.root)
            val path = module.resolve("src/main/sarga/artwork/lotus/assembly/LotusRingModel.sarga")
            val uri = path.toUri()
            val text = Files.readString(path)
            val file = ActionContextSelection(ActionContextSubject(resource = uri), graph.workspace)
            val fileChoices =
                value(
                    server.actionContext(file),
                ).actions.single { it.id == "source.run-entry" }.candidates
            assertTrue(fileChoices.any { it.entryId == ":band" })
            assertTrue(fileChoices.any { it.entryId == ":cup" })
            assertTrue(fileChoices.all { it.sourceEntry?.declaration?.contentDigest != null })

            val documents = server.textDocumentService
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri.toString(), "sarga-kotlin", 1, text)))
            val offset = text.indexOf("class LotusBandPlan") + "class ".length
            val caret = ActionContextSource(uri, 1, Range(offset, offset))
            val selected = file.copy(subject = ActionContextSubject(source = caret))
            val options = value(server.actionContext(selected)).actions
            val run = options.single { it.id == "source.run-entry" }.candidates.single()
            assertEquals(target, run.target)
            assertEquals(":band", run.entryId)
            assertEquals("artwork.lotus.assembly.LotusBandPlan", run.sourceEntry?.className)
            assertEquals(1L, run.sourceEntry?.declaration?.revision)

            val renamed = text.replace("package artwork.lotus.assembly", "package artwork.lotus.scratch")
            val edit = VersionedTextDocumentIdentifier(uri.toString(), 2)
            documents.didChange(DidChangeTextDocumentParams(edit, listOf(TextDocumentContentChangeEvent(renamed))))
            assertEquals("actions.source-stale", failure(server.actionContext(selected)))
            val changed = caret.copy(version = 2)
            val afterMove = selected.copy(subject = ActionContextSubject(source = changed))
            assertTrue(value(server.actionContext(afterMove)).actions.none { it.id == "source.run-entry" })
        }

    @Test
    fun keepsBuildAndSavedLaunchSelectionsSeparateForTwoSelectedLotusPlans() =
        withLotusAuthoredSources { server, graph ->
            val band = graph.selected(":", "component-band")
            val cup = graph.selected(":", "component-cup-petal")
            val module = Path.of(band.moduleRoot ?: band.workspace.root)
            val path = module.resolve("src/main/sarga/artwork/lotus/assembly/LotusRingModel.sarga")
            val uri = path.toUri()
            val text = Files.readString(path)
            val firstPlan = text.indexOf("class LotusBandPlan")
            val afterSecond = text.indexOf("class LotusShoulderPetalPlan")
            val document = TextDocumentItem(uri.toString(), "sarga-kotlin", 1, text)
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(document))
            val selected = ActionContextSource(uri, 1, Range(firstPlan, afterSecond))
            val query = ActionContextSelection(ActionContextSubject(source = selected), graph.workspace)
            val offered = value(server.actionContext(query)).actions
            val run = offered.single { it.id == "source.run-entry" }.candidates.associateBy { it.target }
            assertEquals(setOf(band, cup), run.keys)
            assertEquals(":band", run.getValue(band).entryId)
            assertEquals(":cup-petal", run.getValue(cup).entryId)
            assertTrue(run.values.all { it.sourceEntry?.declaration?.revision == 1L })
            for (method in listOf("source.build-run-entry", "source.debug-entry")) {
                val choices = offered.single { it.id == method }.candidates
                assertEquals(run.keys, choices.map { it.target }.toSet())
                for (choice in choices) {
                    assertEquals(run.getValue(choice.target).sourceEntry, choice.sourceEntry)
                    if (choice.buildAction == null) {
                        assertTrue(choice.requiresGradlePreparation || choice.diagnostic != null)
                    } else {
                        assertEquals("plan-archive", choice.buildAction.id)
                    }
                }
            }
            val saved = offered.single { it.id == "source.run-saved-build" }.candidates.associateBy { it.target }
            assertEquals(run.mapValues { it.value.sourceEntry }, saved.mapValues { it.value.sourceEntry })
            assertTrue(saved.values.all { it.buildAction == null })
        }

    @Test
    fun keepsTheDeclaredLotusOperationVisibleWhileItsExecutablePlanIsMissing() {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        val root = sandbox.resolve("assembly-review")
        retained.resolve("lotus-ring").toFile().copyRecursively(root.toFile())
        val declarations = root.resolve("sarga.run.json")
        val report = JsonParser.parseString(Files.readString(declarations)).asJsonObject
        val assembly =
            report.getAsJsonArray("operations").map { it.asJsonObject }.single {
                it
                    .getAsJsonObject("declaration")
                    .getAsJsonObject("task")
                    .get("localId")
                    .asString ==
                    "lotus-ring-assembly-direct"
            }
        checkNotNull(assembly.remove("planEntry"))
        Files.writeString(declarations, report.toString())
        val authored = root.resolve("src/main/sarga/artwork/lotus/assembly/LotusRingAssembly.sarga")
        session { server, _ ->
            server.initialize(initialize(root)).get(INITIALIZE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val graph = value(server.openProject(OpenProject(root.toUri())))
            val target = graph.selected(":", "direct-ring")
            val selection = ActionContextSelection(ActionContextSubject(resource = authored.toUri()), graph.workspace)
            val actions = value(server.actionContext(selection)).actions
            val declared = actions.single { it.id == "source.run-declared-operation" }.candidates.single()
            assertEquals(target, declared.target)
            assertEquals(":lotus-ring-assembly-direct", declared.entryId)
            assertEquals(false, declared.sourceEntry?.launchable)
            assertEquals("actions.prerequisite", declared.diagnostic?.code)
            assertTrue(checkNotNull(declared.diagnostic).message.contains("executable plan"))
            assertTrue(actions.none { it.id == "source.run-entry" })
            assertTrue(actions.single { it.id == "build.owning-target" }.candidates.any { it.target == target })
        }
    }

    @Test
    fun bindsTheLotusAssemblyOperationAndLeavesItsSchemaAsAuthoringSource() =
        withLotusAuthoredSources { server, graph ->
            val target = graph.selected(":", "direct-ring")
            val module = Path.of(target.moduleRoot ?: target.workspace.root)
            val root = module.resolve("src/main/sarga/artwork/lotus/assembly")
            val file =
                ActionContextSelection(
                    ActionContextSubject(resource = root.resolve("LotusRingAssembly.sarga").toUri()),
                    graph.workspace,
                )
            val actions = value(server.actionContext(file)).actions
            val operation = actions.single { it.id == "source.run-declared-operation" }.candidates.single()
            assertEquals(target, operation.target)
            assertEquals(":lotus-ring-assembly-direct", operation.entryId)
            assertEquals("artwork.lotus.assembly.LotusRingAssembly", operation.sourceEntry?.className)
            assertTrue(actions.none { it.id == "source.run-entry" })
            val related = actions.single { it.id == "pipeline.source-uses" }.candidates.single { it.target == target }
            val scope = checkNotNull(related.workflow?.sourcePipelines)
            val links = value(server.sourcePipelines(scope))
            assertTrue(
                links.items.any {
                    it.pipelineId == ":lotus-m1-ring" &&
                        it.relation == PipelineSourceRelation.CONSUMER
                },
            )
            assertTrue(links.items.none { it.pipelineId == ":lotus-photoshoot" })

            val schema =
                file.copy(
                    subject = ActionContextSubject(resource = root.resolve("LotusRingAssemblySchema.sarga").toUri()),
                )
            val schemaActions = value(server.actionContext(schema)).actions
            assertTrue(schemaActions.any { it.id == "build.owning-target" })
            assertTrue(schemaActions.none { it.id == "source.run-declared-operation" || it.id == "source.run-entry" })
        }

    private fun verifyContextualEvidence(
        server: TestServer,
        board: StoryboardActionQuery,
        media: ArtefactRef,
    ) {
        fun selection(evidence: ActionEvidenceSelection) =
            ActionContextSelection(ActionContextSubject(evidence = evidence), checkNotNull(media.target).workspace)

        val shot = value(server.actionContext(selection(ActionEvidenceSelection(storyboard = board))))
        val openShot = shot.actions.single { it.id == "storyboard.open-shot" }
        val shotEvidence = openShot.candidates.single().evidence
        assertEquals(board.board.identity, shotEvidence?.ref?.identity)
        assertEquals(board.shotId, shotEvidence?.shotId)

        val boardSubject = selection(ActionEvidenceSelection(storyboard = board.copy(shotId = null)))
        val boardActions = value(server.actionContext(boardSubject)).actions
        val openBoard = boardActions.single { it.id == "storyboard.open" }.candidates.single()
        assertEquals(board.board.identity, openBoard.evidence?.ref?.identity)
        assertNull(openBoard.evidence?.shotId)
        assertTrue(boardActions.none { it.id in setOf("storyboard.open-shot", "storyboard.timeline") })

        val unknownShot = selection(ActionEvidenceSelection(storyboard = board.copy(shotId = "removed-shot")))
        assertEquals("actions.shot", failure(server.actionContext(unknownShot)))
        val ambiguousEvidence = selection(ActionEvidenceSelection(storyboard = board, asset = media))
        assertEquals("actions.evidence", failure(server.actionContext(ambiguousEvidence)))

        val asset = value(server.actionContext(selection(ActionEvidenceSelection(asset = media))))
        val inspectAsset = asset.actions.single { it.id == "asset.inspect" }
        val assetChoice = inspectAsset.candidates.single()
        assertEquals(media, assetChoice.evidence?.ref)
        val result = value(server.actionContext(selection(ActionEvidenceSelection(result = media))))
        val openResult = result.actions.single { it.id == "results.open" }
        val resultChoice = openResult.candidates.single()
        assertEquals(media, resultChoice.evidence?.ref)
        assertTrue(result.actions.none { it.id == "run.saved-build" })

        val stale = media.copy(target = checkNotNull(media.target).copy(graphFingerprint = "prior-graph"))
        val priorResult = selection(ActionEvidenceSelection(result = stale))
        assertEquals("workspace.target", failure(server.actionContext(priorResult)))
    }

    private fun verifyAvailableMediaActions(
        server: TestServer,
        target: TargetRef,
        media: ArtefactRef,
    ) {
        val output = sandbox.resolve("product_hero_conversion.png")
        val conversion = AssetConversion(media, target, "preview", output.toUri(), grant(target, "asset.convert"))
        assertEquals("sdk.unsupported", failure(server.convertAsset(WorkflowRequest(conversion))))
        assertTrue(Files.notExists(output))
        val render = MediaRequest(target, media, null, 1, 2, null, grant(target, "media.render"))
        assertEquals("sdk.unsupported", failure(server.renderMedia(WorkflowRequest(render))))
        val mismatched = Confirmed(media, grant(target, "asset.convert"))
        assertEquals("creative.unapproved", failure(server.openNative(mismatched)))
        val native = Confirmed(media, grant(target, "media.open-native"))
        assertEquals("sdk.unsupported", failure(server.openNative(native)))
    }

    private fun withPublishedLotusRing(exercise: (TestServer, ProjectSnapshot) -> Unit) {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        session { server, _ ->
            server.initialize(initialize(root)).get(INITIALIZE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            exercise(server, value(server.openProject(OpenProject(root.toUri()))))
        }
    }

    private fun withLotusAuthoredSources(exercise: (TestServer, ProjectSnapshot) -> Unit) {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        val authored = retained.resolve("lotus-ring").toRealPath()
        session { server, _ ->
            server.initialize(initialize(authored)).get(INITIALIZE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            exercise(server, value(server.openProject(OpenProject(authored.toUri()))))
        }
    }

    private fun withLotusRing(exercise: (TestServer, ProjectSnapshot) -> Unit) {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LOTUS_PROJECT"))).toRealPath()
        session { server, editor ->
            server.initialize(initialize(root)).get(INITIALIZE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = generateSequence { editor.changes.next() }.first { it.root == root.toUri() }
            val workspace = checkNotNull(opened.project).workspace
            val import = ActionGrant(workspace, "gradle.import", true, "", "Review the LotusRing authoring model")
            exercise(server, value(server.refresh(WorkflowRequest(import))))
        }
    }

    private fun ProjectSnapshot.selected(
        module: String,
        target: String,
    ): TargetRef = targets.single { it.ref.module == module && it.ref.target == target }.ref

    private fun grant(
        target: TargetRef,
        action: String,
    ) = ActionGrant(target.workspace, action, true, target.graphFingerprint, "Review the LotusRing pipeline")

    private fun <T> value(response: CompletableFuture<WorkflowReply<T>>): T {
        val reply = response.get(120, TimeUnit.SECONDS)
        return checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
    }

    private fun failure(response: CompletableFuture<out WorkflowReply<*>>): String {
        val reply = response.get(45, TimeUnit.SECONDS)
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }
}

private const val LOTUS_WORKFLOW_TIMEOUT_SECONDS = 180L
private const val INITIALIZE_TIMEOUT_SECONDS = 30L
