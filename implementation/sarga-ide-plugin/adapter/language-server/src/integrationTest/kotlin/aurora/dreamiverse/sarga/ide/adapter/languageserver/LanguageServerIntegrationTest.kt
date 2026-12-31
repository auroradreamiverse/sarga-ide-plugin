package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRenderChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineConversionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimeline
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RenderResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ReviewedMediaHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunCatalogue
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunRecord
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardProductionRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.DidChangeConfigurationParams
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesCapabilities
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidChangeWorkspaceFoldersParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.MessageActionItem
import org.eclipse.lsp4j.MessageParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.ProgressParams
import org.eclipse.lsp4j.PublishDiagnosticsParams
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.RegistrationParams
import org.eclipse.lsp4j.ShowMessageRequestParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TextDocumentSyncKind
import org.eclipse.lsp4j.UnregistrationParams
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceClientCapabilities
import org.eclipse.lsp4j.WorkspaceFolder
import org.eclipse.lsp4j.WorkspaceFoldersChangeEvent
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
import org.eclipse.lsp4j.jsonrpc.messages.ResponseError
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.services.LanguageServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LanguageServerIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun publishesNamedProjectDialectsAndReadsNumericSelections() {
        val wire =
            GsonBuilder()
                .registerTypeAdapterFactory(EnumTypeAdapter.Factory())
                .also(::configureSargaJson)
                .create()
        for (dialect in SourceDialect.entries) {
            assertEquals(dialect.name, JsonParser.parseString(wire.toJson(dialect)).asString)
            assertEquals(dialect, wire.fromJson(wire.toJson(dialect), SourceDialect::class.java))
            assertEquals(dialect, wire.fromJson(dialect.ordinal.toString(), SourceDialect::class.java))
        }
        assertThrows(JsonParseException::class.java) { wire.fromJson("\"python\"", SourceDialect::class.java) }
        assertThrows(JsonParseException::class.java) { wire.fromJson("-1", SourceDialect::class.java) }
    }

    @Test
    fun `starts LSP sync for two actual project dialects and invalidates the old workspace when settings change`() {
        val kotlin = Files.createDirectory(root.resolve("animation"))
        val java = Files.createDirectory(root.resolve("desktop"))
        val properties = Files.writeString(kotlin.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        Files.writeString(java.resolve("gradle.properties"), "sarga.dialect=java\n")
        session { server, editor ->
            val result = server.initialize(initialize(kotlin, java)).get(20, TimeUnit.SECONDS)
            assertEquals("Sarga", result.serverInfo.name)
            assertEquals("utf-16", result.capabilities.positionEncoding)
            assertEquals(TextDocumentSyncKind.Incremental, result.capabilities.textDocumentSync.right.change)
            assertNull(result.capabilities.completionProvider)
            assertNull(result.capabilities.semanticTokensProvider)
            server.initialized(InitializedParams())
            val projects = List(2) { editor.changes.next().project!! }.associateBy { it.workspace.root }
            val original = projects.getValue(kotlin.toRealPath().toUri())
            assertEquals(SourceDialect.KOTLIN, original.dialect)
            assertEquals(SourceDialect.JAVA, projects.getValue(java.toRealPath().toUri()).dialect)
            val registered = editor.registrations.next().registrations
            assertEquals(listOf("workspace/didChangeWatchedFiles"), registered.map { it.method })

            val source = kotlin.resolve("Preview.sarga").toUri().toString()
            val documents = server.textDocumentService
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(source, "sarga-kotlin", 1, "ring(\"🎮\")")))
            assertEquals(1, editor.diagnostics.next().version)
            documents.didChange(DidChangeTextDocumentParams(VersionedTextDocumentIdentifier(source, 2), listOf(
                TextDocumentContentChangeEvent(Range(Position(0, 6), Position(0, 8)), "hero"),
            )))
            assertEquals(2, editor.diagnostics.next().version)
            val desktop = java.resolve("Preview.sarga").toUri().toString()
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(desktop, "sarga-java", 1, "ring();")))
            assertEquals(desktop, editor.diagnostics.next().uri)

            Files.writeString(properties, "sarga.dialect=java\n")
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(
                FileEvent(properties.toUri().toString(), FileChangeType.Changed),
            )))
            val newProject = checkNotNull(editor.changes.next().project)
            assertEquals(SourceDialect.JAVA, newProject.dialect)
            assertNotEquals(original.workspace.id, newProject.workspace.id)
            val stale = server.currentProject(original.workspace).get(10, TimeUnit.SECONDS)
            assertNull(stale.value)
            assertEquals("workspace.revision", stale.diagnostics.single().code)
            assertEquals(newProject, server.currentProject(newProject.workspace).get(10, TimeUnit.SECONDS).value)
            val refreshed = editor.diagnostics.next()
            assertEquals(source, refreshed.uri)
            assertEquals(2, refreshed.version)
            val desktopEdit =
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(desktop, 2),
                    listOf(TextDocumentContentChangeEvent("ring(2);")),
                )
            documents.didChange(desktopEdit)
            val desktopUpdate = generateSequence { editor.diagnostics.next() }.first { it.uri == desktop }
            assertEquals(2, desktopUpdate.version)
            documents.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(source)))
            documents.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(desktop)))
        }
    }

    @Test
    fun refusesWorkflowRequestsOutsideTheInitializedWorkspace() {
        val studio = Files.createDirectory(root.resolve("storyboard-studio")).toRealPath()
        val location = studio.toUri()
        val properties = Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val folder = WorkspaceFolder(location.toString(), "storyboard-studio")
        session { server, editor ->
            server.initialized(InitializedParams())
            protocolFailure(ResponseErrorCode.ServerNotInitialized, server.openProject(OpenProject(location)))
            val params = initialize().apply { rootUri = location.toString() }
            protocolReply(server.initialize(params))
            protocolFailure(ResponseErrorCode.InvalidRequest, server.initialize(params))
            server.initialized(InitializedParams())
            val original = checkNotNull(editor.changes.next().project)
            assertEquals(SourceDialect.KOTLIN, original.dialect)
            server.initialized(InitializedParams())
            assertEquals(original, protocolReply(server.currentProject(original.workspace)).value)

            val missing = protocolReply(server.openProject(OpenProject(studio.resolve("missing").toUri())))
            assertEquals("workspace.root", missing.diagnostics.single().code)
            val previousOperation = protocolReply(server.cancel(CancelOperation("finished-preview")))
            assertEquals("operation.unavailable", previousOperation.diagnostics.single().code)

            Files.writeString(properties, "sarga.dialect=java\n")
            server.workspaceService.didChangeConfiguration(DidChangeConfigurationParams(JsonObject()))
            val configured = checkNotNull(editor.changes.next().project)
            assertEquals(SourceDialect.JAVA, configured.dialect)
            val moved = Files.move(studio, studio.resolveSibling("moved-studio"))
            val change = WorkspaceFoldersChangeEvent(emptyList(), listOf(folder))
            server.workspaceService.didChangeWorkspaceFolders(DidChangeWorkspaceFoldersParams(change))
            assertNull(editor.changes.next().project)
            val removed = protocolReply(server.currentProject(configured.workspace))
            assertEquals("workspace.revision", removed.diagnostics.single().code)
            Files.move(moved, studio)
            server.workspaceService.didChangeWorkspaceFolders(
                DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(listOf(folder), emptyList())),
            )
            val reopened = checkNotNull(editor.changes.next().project)
            assertNotEquals(configured.workspace.id, reopened.workspace.id)
            assertEquals(SourceDialect.JAVA, reopened.dialect)
            protocolReply(server.shutdown())
            server.initialized(InitializedParams())
            protocolFailure(ResponseErrorCode.InvalidRequest, server.currentProject(reopened.workspace))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun refusesWorkflowCommandsFromThePreviousTargetAfterReopeningTheSameProject() {
        val project = scaffoldAuthoringProject(root).toRealPath()
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],
             "targets":[{"id":":main","kind":"MODEL","providerClass":"example.MainModel",
                         "sourceRoots":[{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]}]}
            """.trimIndent(),
        )
        val folder = WorkspaceFolder(project.toUri().toASCIIString(), "studio")
        val buildDirectory = project.resolve("build")
        session { server, editor ->
            protocolReply(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val original = checkNotNull(editor.changes.next().project)
            val target = original.targets.single().ref
            server.workspaceService.didChangeWorkspaceFolders(
                DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(emptyList(), listOf(folder))),
            )
            assertNull(editor.changes.next().project)
            server.workspaceService.didChangeWorkspaceFolders(
                DidChangeWorkspaceFoldersParams(WorkspaceFoldersChangeEvent(listOf(folder), emptyList())),
            )
            val reopened = checkNotNull(editor.changes.next().project)
            assertNotEquals(target.workspace.id, reopened.workspace.id)
            assertEquals(
                target.target,
                reopened.targets
                    .single()
                    .ref.target,
            )

            val archive =
                ArtefactRef(
                    buildDirectory.resolve("preview.jar").toUri(),
                    "sarga-plan-archive",
                    "a".repeat(64),
                    target,
                    null,
                    null,
                    "reviewed-preview",
                )
            assertStaleExecutionRequests(server, archive)
            assertStaleCreativeAndVerificationRequests(server, archive)
            assertUnownedRequests(server, archive)
            assertTrue(editor.progress.isEmpty())
            assertFalse(Files.exists(buildDirectory))
            assertEquals(reopened, protocolReply(server.currentProject(reopened.workspace)).value)
        }
    }

    private fun assertStaleExecutionRequests(
        server: TestServer,
        archive: ArtefactRef,
    ) {
        val target = checkNotNull(archive.target)
        val approval = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Review main")
        val launch =
            LaunchRequest(
                target,
                archive,
                "local",
                "main",
                ":preview",
                null,
                emptyList(),
                listOf("main"),
                false,
                approval,
            )
        val build =
            BuildRequest(target, "main", "main", "jvm", "any", null, "compile", approval.copy(action = "compile"))
        val run = RunRef("preview", archive, "local", "main", "recorded-process")
        val trace = archive.copy(format = "sarga-unreal-insights", receiptId = "reviewed-trace")
        val inspection = InspectionQuery(run, null, null, setOf("process"), null)
        val runtimeCapture = RuntimeCapture(run, trace, null, null, "local", emptyMap(), "trace")
        val debug = DebugRequest(run, null, archive.identity, approval)
        val debugStack = DebugCommand(run, "stack", null, null, null, 1, "reviewed-debug")
        val debugSession = DebugSessionRef(run, "reviewed-debug")
        val buildAndRun = BuildRunRequest(build, launch)
        val capture = CaptureRequest(inspection, "trace", null, approval)
        val debugLaunch = DebugLaunchSelection(buildAndRun, "main")
        assertStaleWorkflowReplies(
            listOf(
                "build actions" to server.buildActions(target),
                "destination build actions" to server.destinationBuildActions(DestinationBuildQuery(target, "local")),
                "legacy destinations" to server.destinations(target),
                "destination options" to server.destinationOptions(RunDestinationQuery(target)),
                "build validation" to server.validateBuild(build),
                "stop run" to server.stopRun(run),
                "debug command" to server.debugCommand(debugStack),
                "detach debugger" to server.detachDebug(run),
                "runtime inspection" to server.inspectRuntime(inspection),
                "runtime comparison" to server.compareCaptures(Comparison(runtimeCapture, runtimeCapture)),
                "native runtime tool" to server.openRuntimeTool(RuntimeToolSelection(run, "trace", approval)),
                "saved Insights" to server.openSavedInsights(Confirmed(trace, approval)),
                "build" to server.build(WorkflowRequest(build, "stale-build")),
                "build and run" to server.buildAndRun(WorkflowRequest(buildAndRun, "stale-build-run")),
                "run existing" to server.runExisting(WorkflowRequest(launch, "stale-run")),
                "rerun" to server.rerun(WorkflowRequest(Confirmed(run, approval), "stale-rerun")),
                "launch debugger" to server.launchDebug(WorkflowRequest(debugLaunch, "stale-debug-launch")),
                "attach debugger" to server.attachDebug(WorkflowRequest(debug, "stale-debug")),
                "observe debugger" to server.observeDebug(WorkflowRequest(debugSession, "stale-observe")),
                "capture runtime" to server.captureRuntime(WorkflowRequest(capture)),
            ),
        )
    }

    private fun assertStaleCreativeAndVerificationRequests(
        server: TestServer,
        archive: ArtefactRef,
    ) {
        val target = checkNotNull(archive.target)
        val approval = ActionGrant(target.workspace, "review", true, target.graphFingerprint, "Review saved preview")
        val scene = archive.copy(format = "sarga.blender.native-asset-bundle", receiptId = "reviewed-scene")
        val media = MediaRequest(target, scene, null, 0, 0, null, approval)
        val asset = AssetView(scene, emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val view =
            MediaView(
                scene,
                scene.uri,
                "image",
                CapabilitySet(emptySet(), emptyMap(), "earlier"),
                null,
                null,
                emptyList(),
                emptyList(),
            )
        val board = archive.copy(format = "storyboard", receiptId = "reviewed-board")
        val preview =
            StoryboardAction(
                "preview",
                "reviewed-action",
                board.identity,
                "opening",
                "local",
                target.target,
                emptyList(),
            )
        val pipelineUri = Path.of(target.workspace.root).resolve("preview.yaml").toUri()
        val pipeline =
            PipelineRequest(
                target,
                archive.copy(format = "yaml", receiptId = null, uri = pipelineUri),
                null,
                emptyList(),
                null,
                approval,
            )
        val test = TestCaseRef("preview-smoke", "preview", target, listOf("main"), null)
        val cases = TestRunRequest(listOf(test), archive, emptyList(), approval)
        val conversion = AssetConversion(scene, target, "preview", null, approval)
        assertStaleWorkflowReplies(
            listOf(
                "open receipt" to server.openArtefact(archive),
                "project receipt" to server.projectArtefact(ArtefactProjectionQuery(archive, "types", limit = 1)),
                "asset comparison" to server.compareAssets(Comparison(asset, asset)),
                "asset search" to server.assets(AssetQuery(target, "preview", null, null, null)),
                "pipeline graph" to server.pipelineGraph(pipeline),
                "media preview" to server.previewMedia(media),
                "media seek" to server.seek(MediaTime(view, Duration.ZERO)),
                "media comparison" to server.compareMedia(Comparison(view, view)),
                "list storyboards" to server.storyboards(BoardList(target)),
                "open a storyboard" to server.storyboard(board),
                "open a storyboard shot" to server.shot(ShotSelection(board, "opening")),
                "resolve a storyboard position" to server.shotAt(BoardTime(board, Duration.ZERO)),
                "preview a storyboard shot" to server.shotPreview(ShotPreview(board, "opening", Duration.ZERO)),
                "list storyboard actions" to server.storyboardActions(StoryboardActionQuery(board, "opening")),
                "open a native asset" to server.openNative(Confirmed(scene, approval)),
                "test catalogue" to server.tests(target),
                "test build catalogue" to server.testBuildChoices(TestBuildSelection(target, archive)),
                "compare tests" to server.compareTests(ResultComparison(archive, archive, "test")),
                "pipeline run" to server.runPipeline(WorkflowRequest(pipeline, "stale-pipeline")),
                "asset conversion" to server.convertAsset(WorkflowRequest(conversion)),
                "render media" to server.renderMedia(WorkflowRequest(media, "stale-render")),
                "reviewed storyboard production" to
                    server.produceStoryboard(
                        WorkflowRequest(StoryboardProductionRequest(board, preview, approval), "stale-storyboard"),
                    ),
                "storyboard run" to
                    server.runStoryboard(WorkflowRequest(Confirmed(board, approval), "stale-board-run")),
                "run project tests" to server.runTests(WorkflowRequest(cases, "stale-tests")),
            ),
        )
    }

    private fun assertStaleWorkflowReplies(replies: List<Pair<String, CompletableFuture<out WorkflowReply<*>>>>) {
        for ((action, response) in replies) {
            val denied = protocolReply(response)
            assertEquals("workspace.revision", denied.diagnostics.single().code, action)
            assertNull(denied.value, action)
            assertNull(denied.operationId, action)
        }
    }

    private fun assertUnownedRequests(
        server: TestServer,
        archive: ArtefactRef,
    ) {
        val target = checkNotNull(archive.target)
        val detached = archive.copy(target = null)
        val grant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Review main")
        val run = RunRef("preview", detached, "local", "main", "recorded-process")
        val board = detached.copy(format = "storyboard")
        val action =
            StoryboardAction(
                "preview",
                "reviewed-action",
                board.identity,
                "opening",
                "local",
                target.target,
                emptyList(),
            )
        val production = StoryboardProductionRequest(board, action, grant)
        val testRun = TestRunRequest(emptyList(), detached, emptyList(), grant)
        val replies =
            listOf(
                "run again" to server.rerun(WorkflowRequest(Confirmed(run, grant), "unowned-run")),
                "stop run" to server.stopRun(run),
                "run board" to server.runStoryboard(WorkflowRequest(Confirmed(board, grant), "unowned-board")),
                "produce board" to server.produceStoryboard(WorkflowRequest(production)),
                "run tests" to server.runTests(WorkflowRequest(testRun)),
                "retained tests" to server.retainedTests(detached),
            )
        for ((request, response) in replies) {
            val denied = protocolReply(response)
            assertEquals("workspace.target", denied.diagnostics.single().code, request)
            assertNull(denied.value, request)
            assertNull(denied.operationId, request)
        }
        val subject = ActionContextSubject(workflow = ActionWorkflowSelection(run = run))
        val menu = protocolReply(server.actionContext(ActionContextSelection(subject)))
        assertNull(menu.value)
        assertEquals("actions.workflow", menu.diagnostics.single().code)
    }

    @Test
    fun withdrawsTheOldWorkspaceWhenTheProjectDialectBecomesInvalid() {
        val studio = Files.createDirectory(root.resolve("mixed-syntax")).toRealPath()
        val properties = Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val watched =
            DidChangeWatchedFilesParams(listOf(FileEvent(properties.toUri().toString(), FileChangeType.Changed)))
        session { server, editor ->
            protocolReply(server.initialize(initialize(studio)))
            server.initialized(InitializedParams())
            val original = checkNotNull(editor.changes.next().project)
            Files.writeString(properties, "sarga.dialect=kotlin,java\n")
            server.workspaceService.didChangeWatchedFiles(watched)
            val invalid = editor.changes.next()
            assertNull(invalid.project)
            assertEquals("gradle.dialect", invalid.diagnostics.single().code)
            val old = protocolReply(server.currentProject(original.workspace))
            assertEquals("workspace.revision", old.diagnostics.single().code)

            Files.writeString(properties, "sarga.dialect=java\n")
            server.workspaceService.didChangeWatchedFiles(watched)
            val corrected = checkNotNull(editor.changes.next().project)
            assertEquals(SourceDialect.JAVA, corrected.dialect)
            assertNotEquals(original.workspace.id, corrected.workspace.id)
        }
    }

    @Test
    fun publishesPendingProjectsOnceAndExitsCleanlyAfterShutdown() {
        val studio = Files.createDirectory(root.resolve("recording-studio")).toRealPath()
        Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val editor = Editor()
        val exits = mutableListOf<Int>()
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run, exits::add).use { server ->
                server.connect(editor)
                server.initialized(InitializedParams())
                assertTrue(editor.changes.isEmpty())
                assertTrue(editor.registrations.isEmpty())
                assertEquals("Sarga", protocolReply(server.initialize(initialize(studio))).serverInfo.name)
                assertTrue(editor.changes.isEmpty())
                protocolFailure(ResponseErrorCode.InvalidRequest, server.initialize(initialize(studio)))

                server.initialized(InitializedParams())
                assertEquals(studio.toUri(), editor.changes.remove().root)
                val watcher =
                    editor.registrations
                        .remove()
                        .registrations
                        .single()
                assertEquals("workspace/didChangeWatchedFiles", watcher.method)
                server.initialized(InitializedParams())
                assertTrue(editor.changes.isEmpty())
                assertTrue(editor.registrations.isEmpty())

                assertNull(protocolReply(server.shutdown()))
                server.exit()
                assertEquals(listOf(0), exits)
            }
        }
    }

    @Test
    fun discardsPendingProjectChangesOnExitWithoutShutdown() {
        val studio = Files.createDirectory(root.resolve("unsent-studio")).toRealPath()
        Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=java\n")
        val editor = Editor()
        val exits = mutableListOf<Int>()
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run, exits::add).use { server ->
                server.connect(editor)
                protocolReply(server.initialize(initialize(studio)))
                server.exit()
                server.initialized(InitializedParams())
                assertEquals(listOf(1), exits)
                assertTrue(editor.changes.isEmpty())
                assertTrue(editor.registrations.isEmpty())
            }
        }
    }

    @Test
    fun rejectsTheFirstInitializeAfterShutdown() {
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { }.use { server ->
                assertNull(protocolReply(server.shutdown()))
                protocolFailure(ResponseErrorCode.InvalidRequest, server.initialize(initialize(root)))
            }
        }
    }

    @Test
    fun retriesRegistrationAfterAnEditorRejectsTheFirstRequest() {
        val studio = Files.createDirectory(root.resolve("watcher-studio")).toRealPath()
        val settings = Files.writeString(studio.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        session(Editor(rejectInitialRegistration = true)) { server, editor ->
            protocolReply(server.initialize(initialize(studio)))
            server.initialized(InitializedParams())
            val original = checkNotNull(editor.changes.next().project)
            val rejected =
                editor.registrations
                    .next()
                    .registrations
                    .single()
            assertEquals("workspace/didChangeWatchedFiles", rejected.method)
            assertEquals(original, protocolReply(server.currentProject(original.workspace)).value)

            Files.writeString(settings, "sarga.dialect=java\n")
            val event = FileEvent(settings.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event)))
            val updated = checkNotNull(editor.changes.next().project)
            assertEquals(SourceDialect.JAVA, updated.dialect)
            val retried =
                editor.registrations
                    .next()
                    .registrations
                    .single()
            assertEquals(rejected, retried)
        }
    }

    private fun protocolFailure(
        code: ResponseErrorCode,
        response: CompletableFuture<*>,
    ) {
        val failure = assertThrows(ExecutionException::class.java) { protocolReply(response) }
        val protocol = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
        assertEquals(code.value, protocol.responseError.code)
    }

    private fun <T> protocolReply(response: CompletableFuture<T>): T =
        response.get(PROTOCOL_UPDATE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun `imports a real SDK starter through typed requests and discovers SDK run destinations`() {
        val project = root.resolve("preview-studio")
        val log = root.resolve("init.log")
        val setup = ProcessBuilder(System.getenv("SARGA_SDK_EXECUTABLE"), "init", project.toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(setup.waitFor(90, TimeUnit.SECONDS))
            assertEquals(0, setup.exitValue(), Files.readString(log))
        } finally {
            if (setup.isAlive) setup.destroyForcibly()
        }
        Files.writeString(project.resolve("build.gradle.kts"),
            "\ntasks.register(\"reviewPlayback\") { doLast { Thread.sleep(25_000) } }\n",
            StandardOpenOption.APPEND,
        )

        session { server, editor ->
            server.initialize(initialize(project)).get(20, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            val approval = ActionGrant(workspace, "gradle.import", true, "", "approved starter import")
            val denied = server.refresh(WorkflowRequest(approval.copy(trusted = false))).get(10, TimeUnit.SECONDS)
            assertEquals("project.unapproved", denied.diagnostics.single().code)
            val imported = server.refresh(WorkflowRequest(approval, "starter-import")).get(120, TimeUnit.SECONDS)
            val graph = checkNotNull(imported.value) { imported.diagnostics.joinToString { it.message } }
            val token = editor.progress.next().token.left
            assertEquals("starter-import", token)
            assertTrue(!imported.operationId.isNullOrBlank())
            assertEquals(workspace.revision + 1, graph.workspace.revision)
            val target = graph.targets.single { it.ref.target == "main" }.ref
            val destinations = server.destinations(target).get(20, TimeUnit.SECONDS)
            assertEquals(listOf("local"), checkNotNull(destinations.value).map { it.id })
            assertBoundDeliveryTarget(server, target)
            val action = ":reviewPlayback"
            val grant = ActionGrant(graph.workspace, action, true, target.graphFingerprint, "approved playback build")
            val request = BuildRequest(target, "main", "review", "jvm", "any", null, action, grant)
            val build = server.build(WorkflowRequest(request, "playback-build"))
            val progress = editor.untilToken("playback-build")
            val payload = progress.value.right as JsonObject
            val operationId = payload.get("operationId").asString
            val selected = ActionContextSubject(workflow = ActionWorkflowSelection(operationId = operationId))
            val context = ActionContextSelection(selected, graph.workspace)
            val snapshot = checkNotNull(protocolReply(server.actionContext(context)).value)
            val choices = snapshot.actions.associateBy { it.id }
            assertEquals(setOf("operation.progress", "operation.logs", "operation.cancel"), choices.keys)
            val progressChoice = choices.getValue("operation.progress").candidates.single()
            val active = checkNotNull(progressChoice.workflow?.active)
            assertEquals(operationId, active.id)
            assertEquals(graph.workspace, active.workspace)
            val cancelChoice = choices.getValue("operation.cancel").candidates.single()
            assertEquals(operationId, cancelChoice.workflow?.active?.id)
            val stale = context.copy(workspace = graph.workspace.copy(revision = graph.workspace.revision - 1))
            val unavailable = protocolReply(server.actionContext(stale))
            assertNull(unavailable.value)
            assertEquals("operation.unavailable", unavailable.diagnostics.single().code)

            val cancellation = server.cancel(CancelOperation(operationId)).get(20, TimeUnit.SECONDS)
            assertTrue(cancellation.diagnostics.isEmpty())
            val cancelled = build.get(30, TimeUnit.SECONDS)
            assertEquals(operationId, cancelled.operationId)
            assertEquals(OperationPhase.CANCELLED, cancelled.phase)
            val finished = protocolReply(server.actionContext(context))
            assertNull(finished.value)
            assertEquals("operation.unavailable", finished.diagnostics.single().code)
            assertShutdownClosesPlayback(server, editor, request)
        }
    }

    private fun assertShutdownClosesPlayback(
        server: TestServer,
        editor: Editor,
        request: BuildRequest,
    ) {
        val token = "playback-before-shutdown"
        val waiting = server.build(WorkflowRequest(request, token))
        val started = editor.untilToken(token).value.right as JsonObject
        assertTrue(started.get("operationId").asString.isNotBlank())
        protocolReply(server.shutdown())
        protocolFailure(ResponseErrorCode.RequestCancelled, waiting)
    }

    private fun assertBoundDeliveryTarget(
        server: TestServer,
        target: TargetRef,
    ) {
        val timeoutSeconds = 20L
        val channels = server.channels(target).get(timeoutSeconds, TimeUnit.SECONDS)
        val local = checkNotNull(channels.value).single { it.id == "local-package-review" }
        assertEquals(target, local.target)
        val stale = target.copy(graphFingerprint = "previous-selection")
        val rejected = server.channels(stale).get(timeoutSeconds, TimeUnit.SECONDS)
        assertEquals("workspace.target", rejected.diagnostics.single().code)
    }
}

internal fun initialize(vararg folders: Path) =
    InitializeParams().apply {
        workspaceFolders = folders.map { WorkspaceFolder(it.toUri().toString(), it.fileName.toString()) }
        capabilities =
            ClientCapabilities().apply {
                workspace =
                    WorkspaceClientCapabilities().apply {
                        didChangeWatchedFiles = DidChangeWatchedFilesCapabilities(true)
                    }
            }
    }

internal fun session(
    editor: Editor = Editor(),
    exercise: (TestServer, Editor) -> Unit,
) {
    Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        SargaClientComposition().use { composition ->
            SargaLanguageServer(composition, executor) {}.use { server ->
                connect(server, executor, editor, exercise)
            }
        }
    }
}

private fun connect(
    server: SargaLanguageServer,
    executor: ExecutorService,
    editor: Editor,
    exercise: (TestServer, Editor) -> Unit,
) {
    val localhost = InetAddress.getLoopbackAddress()
    ServerSocket(0, 1, localhost).use { listener ->
        Socket(localhost, listener.localPort).use { clientSocket ->
            listener.accept().use { serverSocket ->
                val serverLauncher =
                    LanguageServerMain.launch(
                        server,
                        serverSocket.getInputStream(),
                        serverSocket.getOutputStream(),
                        executor,
                    )
                val clientLauncher =
                    Launcher
                        .Builder<TestServer>()
                        .setLocalService(editor)
                        .setRemoteInterface(TestServer::class.java)
                        .setClassLoader(TestServer::class.java.classLoader)
                        .setInput(clientSocket.getInputStream())
                        .setOutput(clientSocket.getOutputStream())
                        .setExecutorService(executor)
                        .configureGson(::configureSargaJson)
                        .create()
                serverLauncher.startListening()
                clientLauncher.startListening()
                exercise(clientLauncher.remoteProxy, editor)
                clientLauncher.remoteProxy.shutdown().get(10, TimeUnit.SECONDS)
            }
        }
    }
}

private const val PROTOCOL_UPDATE_TIMEOUT_SECONDS = 20L
internal const val COLD_ANALYSIS_TIMEOUT_SECONDS = 60L

internal fun <T> LinkedBlockingQueue<T>.next(timeoutSeconds: Long = PROTOCOL_UPDATE_TIMEOUT_SECONDS): T =
    checkNotNull(poll(timeoutSeconds, TimeUnit.SECONDS)) {
        "No protocol update arrived within $timeoutSeconds seconds."
    }

internal interface TestServer :
    LanguageServer,
    CreativeAssetRequests,
    StandalonePipelineRequests,
    StoryboardPreviewRequests,
    VerificationRequests,
    TestProjectRequests,
    TestRunRequests,
    TestDebugRequests,
    ReviewedCreativeRequests,
    TestRuntimeEvidenceRequests,
    ReviewedAuthoringRequests,
    NativeMediaRequests {
    @JsonRequest("sarga/pipelines/listRuns")
    fun listSharedPipelineRuns(target: TargetRef): CompletableFuture<WorkflowReply<SharedRunCatalogue>>

    @JsonRequest("sarga/pipelines/observeRun")
    fun observeSharedPipelineRun(
        request: WorkflowRequest<SharedRunSelection>,
    ): CompletableFuture<WorkflowReply<SharedRunRecord>>

    @JsonRequest("sarga/run/destinations")
    fun destinations(target: TargetRef): CompletableFuture<WorkflowReply<List<RunDestination>>>

    @JsonRequest("sarga/delivery/channels")
    fun channels(target: TargetRef): CompletableFuture<WorkflowReply<List<DeliveryChannel>>>

    @JsonRequest("sarga/delivery/prepare")
    fun prepareDelivery(request: DeliveryRequest): CompletableFuture<WorkflowReply<DeliveryPlan>>

    @JsonRequest("sarga/delivery/submit")
    fun submitDelivery(
        request: WorkflowRequest<Confirmed<DeliveryPlan>>,
    ): CompletableFuture<WorkflowReply<DeliveryReceipt>>

    @JsonRequest("sarga/delivery/status")
    fun deliveryStatus(request: DeliveryStatusSelection): CompletableFuture<WorkflowReply<DeliveryReceipt>>

    @JsonRequest("sarga/build/actions")
    fun buildActions(target: TargetRef): CompletableFuture<WorkflowReply<List<BuildAction>>>

    @JsonRequest("sarga/build/destinationActions")
    fun destinationBuildActions(query: DestinationBuildQuery): CompletableFuture<WorkflowReply<List<BuildAction>>>

    @JsonRequest("sarga/build/start")
    fun build(request: WorkflowRequest<BuildRequest>): CompletableFuture<WorkflowReply<BuildOutput>>

    @JsonRequest("sarga/operations/cancel")
    fun cancel(request: CancelOperation): CompletableFuture<WorkflowReply<Unit>>
}

internal interface ReviewedAuthoringRequests {
    @JsonRequest("sarga/authoring/editContext")
    fun authoringEditContext(
        request: AuthoringEditContextRequest,
    ): CompletableFuture<WorkflowReply<AuthoringEditContext>>

    @JsonRequest("sarga/authoring/editPreview")
    fun authoringEditPreview(request: AuthoringEditRequest): CompletableFuture<WorkflowReply<AuthoringEditPreview>>
}

internal interface NativeMediaRequests {
    @JsonRequest("sarga/media/renderOptions")
    fun renderOptions(request: MediaRequest): CompletableFuture<WorkflowReply<List<MediaRenderChoice>>>

    @JsonRequest("sarga/media/handoffPlan")
    fun mediaHandoff(request: MediaHandoffSelection): CompletableFuture<WorkflowReply<MediaHandoffPlan>>

    @JsonRequest("sarga/media/handoffOpen")
    fun openReviewedMedia(request: ReviewedMediaHandoff): CompletableFuture<WorkflowReply<URI>>
}

internal interface TestProjectRequests {
    @JsonRequest("sarga/actions/context")
    fun actionContext(request: ActionContextSelection): CompletableFuture<WorkflowReply<ActionContextResult>>

    @JsonRequest("sarga/project/open")
    fun openProject(request: OpenProject): CompletableFuture<WorkflowReply<ProjectSnapshot>>

    @JsonRequest("sarga/project/current")
    fun currentProject(workspace: WorkspaceRef): CompletableFuture<WorkflowReply<ProjectSnapshot>>

    @JsonRequest("sarga/project/refresh")
    fun refresh(request: WorkflowRequest<ActionGrant>): CompletableFuture<WorkflowReply<ProjectSnapshot>>

    @JsonRequest("sarga/project/prepareAction")
    fun prepareAction(
        request: WorkflowRequest<Confirmed<ActionPreparationSelection>>,
    ): CompletableFuture<WorkflowReply<PreparedActionContext>>

    @JsonRequest("sarga/project/select")
    fun selectTarget(target: TargetRef): CompletableFuture<WorkflowReply<TargetModel>>

    @JsonRequest("sarga/project/starters")
    fun projectStarters(request: ScaffoldStarterQuery): CompletableFuture<WorkflowReply<List<ScaffoldStarter>>>

    @JsonRequest("sarga/project/preview")
    fun previewProject(request: ScaffoldRequest): CompletableFuture<WorkflowReply<ScaffoldPlan>>

    @JsonRequest("sarga/project/create")
    fun createProject(request: Confirmed<ScaffoldPlan>): CompletableFuture<WorkflowReply<URI>>
}

internal interface CreativeAssetRequests {
    @JsonRequest("sarga/pipelines/sourceUses")
    fun sourcePipelines(query: SourcePipelineQuery): CompletableFuture<WorkflowReply<SourcePipelineUsePage>>

    @JsonRequest("sarga/artefacts/list")
    fun artefacts(request: ArtefactQuery): CompletableFuture<WorkflowReply<Page<ArtefactView>>>

    @JsonRequest("sarga/artefacts/projectResults")
    fun projectResults(query: ProjectViewQuery): CompletableFuture<WorkflowReply<ProjectViewPage<ArtefactView>>>

    @JsonRequest("sarga/artefacts/open")
    fun openArtefact(request: ArtefactRef): CompletableFuture<WorkflowReply<ArtefactView>>

    @JsonRequest("sarga/artefacts/project")
    fun projectArtefact(query: ArtefactProjectionQuery): CompletableFuture<WorkflowReply<ArtefactView>>

    @JsonRequest("sarga/assets/search")
    fun assets(request: AssetQuery): CompletableFuture<WorkflowReply<Page<AssetView>>>

    @JsonRequest("sarga/assets/inspect")
    fun asset(request: ArtefactRef): CompletableFuture<WorkflowReply<AssetView>>

    @JsonRequest("sarga/assets/compare")
    fun compareAssets(request: Comparison<AssetView>): CompletableFuture<WorkflowReply<ComparisonView>>

    @JsonRequest("sarga/pipelines/discover")
    fun pipelines(request: PipelineQuery): CompletableFuture<WorkflowReply<Page<PipelineEntry>>>

    @JsonRequest("sarga/pipelines/list")
    fun listPipelines(request: PipelineList): CompletableFuture<WorkflowReply<Page<PipelineEntry>>>

    @JsonRequest("sarga/pipelines/graph")
    fun pipelineGraph(request: PipelineRequest): CompletableFuture<WorkflowReply<PipelineGraph>>

    @JsonRequest("sarga/pipelines/run")
    fun runPipeline(request: WorkflowRequest<PipelineRequest>): CompletableFuture<WorkflowReply<PipelineRun>>
}

internal interface StandalonePipelineRequests {
    @JsonRequest("sarga/pipelines/inspectSource")
    fun inspectPipelineSource(query: PipelineSourceQuery): CompletableFuture<WorkflowReply<PipelineSourceInspection>>

    @JsonRequest("sarga/pipelines/validateSource")
    fun validatePipelineSource(query: PipelineSourceQuery): CompletableFuture<WorkflowReply<List<Diagnostic>>>

    @JsonRequest("sarga/pipelines/previewConversion")
    fun previewPipelineConversion(
        selection: PipelineConversionSelection,
    ): CompletableFuture<WorkflowReply<PipelineConversionReview>>

    @JsonRequest("sarga/pipelines/convertSource")
    fun convertPipelineSource(
        request: Confirmed<PipelineConversionReview>,
    ): CompletableFuture<WorkflowReply<ArtefactRef>>
}

internal interface StoryboardPreviewRequests {
    @JsonRequest("sarga/project/openPresentation")
    fun openPresentationProject(request: OpenProject): CompletableFuture<WorkflowReply<aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationWorkspaceSnapshot>>

    @JsonRequest("sarga/storyboards/board")
    fun presentationBoard(ref: aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationBoardRef): CompletableFuture<WorkflowReply<StoryboardView>>

    @JsonRequest("sarga/storyboards/presentation")
    fun presentationView(request: PresentationBoardViewQuery): CompletableFuture<WorkflowReply<aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewRef>>

    @JsonRequest("sarga/storyboards/playback")
    fun presentationPlayback(request: PresentationPlaybackWire): CompletableFuture<WorkflowReply<aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackSnapshot>>

    @JsonRequest("sarga/storyboards/timeline")
    fun presentationTimeline(query: PresentationTimelineQuery): CompletableFuture<WorkflowReply<PresentationTimeline>>

    @JsonRequest("sarga/storyboards/exportPlan")
    fun presentationExportPlan(selection: PresentationExportSelection): CompletableFuture<WorkflowReply<PresentationExportPlan>>

    @JsonRequest("sarga/storyboards/export")
    fun presentationExport(
        request: WorkflowRequest<PresentationExportReview>,
    ): CompletableFuture<WorkflowReply<PresentationReceiptRef>>

    @JsonRequest("sarga/storyboards/receipt")
    fun storyboardReceipt(query: StoryboardReceiptQuery): CompletableFuture<WorkflowReply<StoryboardReceiptOutput>>

    @JsonRequest("sarga/storyboards/project")
    fun projectStoryboards(query: ProjectViewQuery): CompletableFuture<WorkflowReply<ProjectViewPage<StoryboardView>>>

    @JsonRequest("sarga/storyboards/list")
    fun storyboards(request: BoardList): CompletableFuture<WorkflowReply<Page<StoryboardView>>>

    @JsonRequest("sarga/storyboards/open")
    fun storyboard(request: ArtefactRef): CompletableFuture<WorkflowReply<StoryboardView>>

    @JsonRequest("sarga/storyboards/shot")
    fun shot(request: ShotSelection): CompletableFuture<WorkflowReply<StoryboardShot>>

    @JsonRequest("sarga/storyboards/shotAt")
    fun shotAt(request: BoardTime): CompletableFuture<WorkflowReply<StoryboardShot>>

    @JsonRequest("sarga/storyboards/shotPreview")
    fun shotPreview(request: ShotPreview): CompletableFuture<WorkflowReply<MediaView>>

    @JsonRequest("sarga/media/preview")
    fun previewMedia(request: MediaRequest): CompletableFuture<WorkflowReply<MediaView>>

    @JsonRequest("sarga/media/compare")
    fun compareMedia(request: Comparison<MediaView>): CompletableFuture<WorkflowReply<ComparisonView>>

    @JsonRequest("sarga/media/seek")
    fun seek(request: MediaTime): CompletableFuture<WorkflowReply<MediaView>>
}

internal interface ReviewedCreativeRequests {
    @JsonRequest("sarga/assets/convert")
    fun convertAsset(request: WorkflowRequest<AssetConversion>): CompletableFuture<WorkflowReply<AssetView>>

    @JsonRequest("sarga/media/render")
    fun renderMedia(request: WorkflowRequest<MediaRequest>): CompletableFuture<WorkflowReply<RenderResult>>

    @JsonRequest("sarga/creative/openNative")
    fun openNative(request: Confirmed<ArtefactRef>): CompletableFuture<WorkflowReply<URI>>

    @JsonRequest("sarga/storyboards/actions")
    fun storyboardActions(request: StoryboardActionQuery): CompletableFuture<WorkflowReply<List<StoryboardAction>>>

    @JsonRequest("sarga/storyboards/produce")
    fun produceStoryboard(
        request: WorkflowRequest<StoryboardProductionRequest>,
    ): CompletableFuture<WorkflowReply<List<ArtefactRef>>>

    @JsonRequest("sarga/storyboards/run")
    fun runStoryboard(
        request: WorkflowRequest<Confirmed<ArtefactRef>>,
    ): CompletableFuture<WorkflowReply<List<ArtefactRef>>>
}

internal interface TestRunRequests {
    @JsonRequest("sarga/build/validate")
    fun validateBuild(request: BuildRequest): CompletableFuture<WorkflowReply<List<Diagnostic>>>

    @JsonRequest("sarga/run/buildAndRun")
    fun buildAndRun(request: WorkflowRequest<BuildRunRequest>): CompletableFuture<WorkflowReply<RunSession>>

    @JsonRequest("sarga/run/existing")
    fun runExisting(request: WorkflowRequest<LaunchRequest>): CompletableFuture<WorkflowReply<RunSession>>

    @JsonRequest("sarga/run/rerun")
    fun rerun(request: WorkflowRequest<Confirmed<RunRef>>): CompletableFuture<WorkflowReply<RunSession>>

    @JsonRequest("sarga/run/stop")
    fun stopRun(request: RunRef): CompletableFuture<WorkflowReply<Unit>>
}

internal interface TestDebugRequests {
    @JsonRequest("sarga/debug/launch")
    fun launchDebug(request: WorkflowRequest<DebugLaunchSelection>): CompletableFuture<WorkflowReply<DebugSnapshot>>

    @JsonRequest("sarga/debug/attach")
    fun attachDebug(request: WorkflowRequest<DebugRequest>): CompletableFuture<WorkflowReply<DebugSnapshot>>

    @JsonRequest("sarga/debug/command")
    fun debugCommand(request: DebugCommand): CompletableFuture<WorkflowReply<DebugSnapshot>>

    @JsonRequest("sarga/debug/detach")
    fun detachDebug(request: RunRef): CompletableFuture<WorkflowReply<Unit>>

    @JsonRequest("sarga/debug/observe")
    fun observeDebug(request: WorkflowRequest<DebugSessionRef>): CompletableFuture<WorkflowReply<DebugSnapshot>>
}

internal interface TestRuntimeEvidenceRequests {
    @JsonRequest("sarga/runtime/inspect")
    fun inspectRuntime(request: InspectionQuery): CompletableFuture<WorkflowReply<RuntimeObservation>>

    @JsonRequest("sarga/runtime/capture")
    fun captureRuntime(request: WorkflowRequest<CaptureRequest>): CompletableFuture<WorkflowReply<RuntimeCapture>>

    @JsonRequest("sarga/runtime/compare")
    fun compareCaptures(request: Comparison<RuntimeCapture>): CompletableFuture<WorkflowReply<ComparisonView>>

    @JsonRequest("sarga/runtime/openNative")
    fun openRuntimeTool(request: RuntimeToolSelection): CompletableFuture<WorkflowReply<URI>>

    @JsonRequest("sarga/runtime/openSavedInsights")
    fun openSavedInsights(request: Confirmed<ArtefactRef>): CompletableFuture<WorkflowReply<URI>>
}

internal interface VerificationRequests {
    @JsonRequest("sarga/run/destinationOptions")
    fun destinationOptions(query: RunDestinationQuery): CompletableFuture<WorkflowReply<List<RunDestination>>>

    @JsonRequest("sarga/tests/discover")
    fun tests(target: TargetRef): CompletableFuture<WorkflowReply<List<TestCaseRef>>>

    @JsonRequest("sarga/tests/discoverBuild")
    fun testBuildChoices(selection: TestBuildSelection): CompletableFuture<WorkflowReply<List<TestCaseRef>>>

    @JsonRequest("sarga/tests/retained")
    fun retainedTests(matrix: ArtefactRef): CompletableFuture<WorkflowReply<List<TestCaseResult>>>

    @JsonRequest("sarga/tests/run")
    fun runTests(request: WorkflowRequest<TestRunRequest>): CompletableFuture<WorkflowReply<TestRunResult>>

    @JsonRequest("sarga/tests/rerun")
    fun rerunTest(request: WorkflowRequest<Confirmed<TestCaseResult>>): CompletableFuture<WorkflowReply<TestRunResult>>

    @JsonRequest("sarga/tests/compare")
    fun compareTests(request: ResultComparison): CompletableFuture<WorkflowReply<ComparisonView>>
}

internal class Editor(
    rejectInitialRegistration: Boolean = false,
) : SargaProtocolClient {
    private val rejectRegistration = AtomicBoolean(rejectInitialRegistration)
    val changes = LinkedBlockingQueue<ProjectChange>()
    val diagnostics = LinkedBlockingQueue<PublishDiagnosticsParams>()
    val progress = LinkedBlockingQueue<ProgressParams>()
    val registrations = LinkedBlockingQueue<RegistrationParams>()
    val unregistrations = LinkedBlockingQueue<UnregistrationParams>()

    override fun inventoryChanged(change: WorkspaceInventoryChange) = Unit

    override fun projectChanged(change: ProjectChange) {
        changes.add(change)
    }

    override fun publishDiagnostics(params: PublishDiagnosticsParams) {
        diagnostics.add(params)
    }

    override fun notifyProgress(params: ProgressParams) {
        progress.add(params)
    }

    override fun registerCapability(params: RegistrationParams): CompletableFuture<Void> {
        registrations.add(params)
        if (rejectRegistration.getAndSet(false)) {
            val response =
                ResponseError(ResponseErrorCode.InvalidRequest, "The editor failed to register the watcher.", null)
            return CompletableFuture.failedFuture(ResponseErrorException(response))
        }
        return CompletableFuture.completedFuture(null)
    }

    override fun unregisterCapability(params: UnregistrationParams): CompletableFuture<Void> {
        unregistrations.add(params)
        return CompletableFuture.completedFuture(null)
    }

    override fun showMessageRequest(params: ShowMessageRequestParams): CompletableFuture<MessageActionItem> =
        CompletableFuture.completedFuture(null)

    override fun telemetryEvent(value: Any?) = Unit
    override fun logMessage(params: MessageParams) = Unit
    override fun showMessage(params: MessageParams) = Unit

    fun untilToken(token: String): ProgressParams {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (System.nanoTime() < deadline) {
            val update = progress.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
            if (update.token.left == token) return update
        }
        error("No progress for $token.")
    }
}
