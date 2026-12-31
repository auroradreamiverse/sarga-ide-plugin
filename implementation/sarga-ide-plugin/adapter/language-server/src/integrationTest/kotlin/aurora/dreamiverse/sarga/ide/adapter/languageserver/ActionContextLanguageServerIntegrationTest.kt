package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineHandoff
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SharedRunSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.Gson
import com.google.gson.JsonNull
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit

@Timeout(CONTEXT_TIMEOUT)
class ActionContextLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun limitsAnUnownedFolderToProjectCreationAndRejectsAnAmbiguousSubject() {
        val folder = Files.createDirectory(sandbox.resolve("gallery")).toRealPath()
        val document = Files.writeString(folder.resolve("notes.txt"), "lighting reference")
        session { server, _ ->
            server.initialize(initialize(folder)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val root = ActionContextSelection(ActionContextSubject(resource = folder.toUri()))
            val choices = server.actionContext(root).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals(listOf("project.new"), choices.value?.actions?.map(ContextualAction::id))
            assertNull(choices.value?.scope?.workspace)

            val file = root.copy(subject = ActionContextSubject(resource = document.toUri()))
            val unrelated = server.actionContext(file).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertTrue(
                unrelated.value
                    ?.actions
                    .orEmpty()
                    .isEmpty(),
            )

            val malformed = ActionContextSubject(folder.toUri(), ActionContextSource(document.toUri(), 1, Range(0, 0)))
            val refused = server.actionContext(root.copy(subject = malformed)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.subject", refused.diagnostics.single().code)
            for (selection in listOf(null, ActionContextSubject())) {
                val absent = server.actionContext(root.copy(subject = selection)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
                assertNull(absent.value)
                assertEquals("actions.subject", absent.diagnostics.single().code)
            }
            val virtualDocument = URI.create("untitled:/gallery/Lighting.sarga")
            val virtual = root.copy(subject = ActionContextSubject(resource = virtualDocument))
            val unavailable = server.actionContext(virtual).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertNull(unavailable.value)
            assertEquals("actions.resource", unavailable.diagnostics.single().code)
            val noUri = ActionContextSubject(source = ActionContextSource(null, 1, Range(0, 0)))
            val unboundBuffer = server.actionContext(root.copy(subject = noUri)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertNull(unboundBuffer.value)
            assertEquals("actions.resource", unboundBuffer.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun limitsNestedModuleActionsToTheirOwnSubtreeAndRequiresItsCurrentWorkspace() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val modules =
            linkedMapOf(
                ":" to project,
                ":scene" to Files.createDirectories(project.resolve("scene")),
                ":scene:lighting" to Files.createDirectories(project.resolve("scene/lighting")),
                ":scene-export" to Files.createDirectories(project.resolve("scene-export")),
            )
        val declarations =
            modules.entries.joinToString(",\n") { (id, folder) ->
                """{"projectPath":"$id","directory":"${project.relativize(folder)}"}"""
            }
        val targets =
            listOf(
                ":main",
                ":scene:review",
                ":scene:lighting:preview",
                ":scene-export:archive",
            ).joinToString(",\n") { id ->
                """{"id":"$id","kind":"MODEL","providerClass":"example.MainModel"}"""
            }
        Files.writeString(
            project.resolve("sarga.project.json"),
            """{"schemaVersion":1,"projects":[$declarations],"targets":[$targets]}""",
        )
        val outside = Files.createDirectory(sandbox.resolve("unregistered"))
        session { server, editor ->
            server.initialize(initialize(project)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val snapshot = checkNotNull(editor.changes.next().project)

            fun menu(path: Path): ActionContextResult {
                val selection =
                    ActionContextSelection(ActionContextSubject(resource = path.toUri()), snapshot.workspace)
                return checkNotNull(server.actionContext(selection).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            }

            for ((owner, expected) in mapOf(
                ":scene" to listOf("review", "preview"),
                ":scene:lighting" to listOf("preview"),
                ":scene-export" to listOf("archive"),
                ":" to listOf("main", "review", "archive", "preview"),
            )) {
                val scoped = menu(modules.getValue(owner))
                assertEquals(owner, scoped.scope.module)
                val inspect = scoped.actions.single { it.id == "project.inspect" }
                assertEquals(expected.toSet(), inspect.candidates.mapNotNull { it.target?.target }.toSet())
                assertEquals(expected.size, inspect.candidates.size)
            }
            val target = snapshot.targets.single { it.ref.target == "preview" }.ref
            val expired = snapshot.workspace.copy(revision = snapshot.workspace.revision + 1)
            val stale =
                listOf(
                    ActionContextSelection(ActionContextSubject(target = target), expired),
                    ActionContextSelection(ActionContextSubject(resource = outside.toUri()), snapshot.workspace),
                )
            for (selection in stale) {
                val reply = server.actionContext(selection).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
                assertNull(reply.value)
                assertEquals("actions.workspace-stale", reply.diagnostics.single().code)
            }
        }
    }

    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    @ParameterizedTest(name = "rejects a contextual reply after the chosen {0} changes")
    @ValueSource(strings = ["editor overlay", "saved file"])
    fun discardsTheMenuWhenTheSelectedSourceChangesDuringDiscovery(selectionKind: String) {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        writeTargetDeclaration(project)
        val file = project.resolve("src/main/sarga/example/Main.sarga")
        val source = Files.readString(file)
        val uri = file.toUri()
        val documents = LspDocuments()
        var afterSelection: (() -> Unit)? = null
        SargaClientComposition().use { clients ->
            val provider = clients.project
            val changedSelection =
                object : ProjectClientApi by provider {
                    override fun forSource(
                        workspace: WorkspaceRef,
                        uri: URI,
                    ) = provider.forSource(workspace, uri).also {
                        if (selectionKind == "editor overlay") afterSelection?.invoke()
                    }

                    override fun current(workspace: WorkspaceRef) =
                        provider.current(workspace).also {
                            if (selectionKind == "saved file") afterSelection?.invoke()
                        }
                }
            SargaWorkspaceService(changedSelection) {}.use { workspaces ->
                val graph = (workspaces.open(project.toUri()) as Result.Success).value
                val subject =
                    if (selectionKind == "editor overlay") {
                        documents.open(uri, 3, source)
                        ActionContextSubject(source = ActionContextSource(uri, 3, Range(0, 0)))
                    } else {
                        ActionContextSubject(resource = uri)
                    }
                val chosen = ActionContextSelection(subject, graph.workspace)
                WorkflowOperations(Runnable::run, { null }, { true }).use { operations ->
                    val context = actionContext(workspaces, documents, clients, operations)
                    val initial = (context.resolve(chosen) as Result.Success).value
                    assertTrue(initial.actions.any { it.id == "build.owning-target" })
                    assertEquals(uri, initial.scope.source?.uri)

                    // The original source has been pinned when the resolver reaches these provider calls.
                    afterSelection = {
                        afterSelection = null
                        val edited = "$source\n// Changed during contextual discovery\n"
                        if (selectionKind == "editor overlay") {
                            documents.open(uri, 4, edited)
                        } else {
                            Files.writeString(file, edited)
                        }
                    }
                    val expired = context.resolve(chosen) as Result.Failure
                    assertEquals("actions.source-stale", expired.diagnostics.single().code)
                    val current =
                        if (selectionKind == "editor overlay") {
                            chosen.copy(
                                subject = ActionContextSubject(source = ActionContextSource(uri, 4, Range(0, 0))),
                            )
                        } else {
                            chosen
                        }
                    val recovered = (context.resolve(current) as Result.Success).value
                    assertTrue(recovered.actions.any { it.id == "build.owning-target" })
                    assertTrue(initial.scope.source != recovered.scope.source)
                }
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun discardsProjectMenuActionsWhenItsWorkspaceClosesBeforePublication() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(project.resolve("sarga.project.json"))
        SargaClientComposition().use { clients ->
            val provider = clients.project
            var closeOnRead = false
            val lifecycle =
                object : ProjectClientApi by provider {
                    override fun current(workspace: WorkspaceRef) =
                        if (closeOnRead) {
                            closeOnRead = false
                            provider.close(workspace)
                            provider.current(workspace)
                        } else {
                            provider.current(workspace)
                        }
                }
            SargaWorkspaceService(lifecycle) {}.use { workspaces ->
                val graph = (workspaces.open(project.toUri()) as Result.Success).value
                assertTrue(graph.targets.isEmpty())
                WorkflowOperations(Runnable::run, { null }, { true }).use { operations ->
                    val context = actionContext(workspaces, LspDocuments(), clients, operations)
                    val selected =
                        ActionContextSelection(ActionContextSubject(resource = project.toUri()), graph.workspace)
                    val before = (context.resolve(selected) as Result.Success).value
                    assertTrue(before.actions.any { it.id == "project.add-module" })
                    closeOnRead = true
                    val refused = context.resolve(selected) as Result.Failure
                    assertEquals("actions.workspace-stale", refused.diagnostics.single().code)
                    assertFalse(closeOnRead)
                }
            }
        }
    }

    @Test
    fun rejectsMissingConflictingAndUnrecognizedWorkflowSelections() {
        val folder = Files.createDirectory(sandbox.resolve("cut-review")).toRealPath()
        val definition = Files.writeString(folder.resolve("rehearsal.yaml"), "name: rehearsal\n")
        val digest =
            HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(definition)),
            )
        val source = PipelineSourceSelection(definition.toUri(), digest)
        session { server, _ ->
            server.initialize(initialize(folder)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())

            val previousOperation = "4a44b17e-84fc-4dcf-aa2d-97fb6279b0d1"
            val cases =
                listOf(
                    ActionWorkflowSelection() to "actions.workflow",
                    ActionWorkflowSelection(pipelineSource = source, operationId = previousOperation) to
                        "actions.workflow",
                    ActionWorkflowSelection(operationId = previousOperation) to "operation.unavailable",
                )
            for ((workflow, diagnostic) in cases) {
                val request = ActionContextSelection(ActionContextSubject(workflow = workflow))
                val denied = server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
                assertNull(denied.value)
                assertEquals(diagnostic, denied.diagnostics.single().code)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun pinsTheClickedSourceAndRejectsOldDocumentAndWorkspaceRevisions() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val declaration = writeTargetDeclaration(project)
        val file = project.resolve("src/main/sarga/example/Main.sarga")
        val text = Files.readString(file)
        val resource = file.toUri()
        session { server, editor ->
            server.initialize(initialize(sandbox)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val snapshot = checkNotNull(editor.changes.next().project)
            val target = snapshot.targets.single { it.ref.target == "main" }.ref
            val documents = server.textDocumentService
            documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(resource.toString(), "sarga-kotlin", 1, text)))
            editor.diagnostics.next(CONTEXT_TIMEOUT)

            val source = ActionContextSource(resource, 1, Range(0, 0))
            val request = ActionContextSelection(ActionContextSubject(source = source), snapshot.workspace)
            val context = checkNotNull(server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertEquals(resource, context.scope.source?.uri)
            assertEquals(1L, context.scope.source?.revision)
            val build = context.actions.single { it.id == "build.owning-target" }
            assertTrue(build.candidates.isNotEmpty())
            assertTrue(build.candidates.all { it.target == target })
            assertTrue(context.actions.any { it.id == "source.definition" })
            assertTrue(context.actions.none { it.id.startsWith("game.") })
            assertFalse(Files.exists(project.resolve(".gradle")))

            val targetOnly = ActionContextSelection(ActionContextSubject(target = target))
            val targetContext =
                checkNotNull(server.actionContext(targetOnly).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertEquals(target, targetContext.scope.preferredTarget)
            assertNull(targetContext.scope.source)
            val olderTarget = target.copy(graphFingerprint = "earlier-declaration")
            val mismatched = targetOnly.copy(subject = ActionContextSubject(target = olderTarget))
            val wrongGraph = server.actionContext(mismatched).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertNull(wrongGraph.value)
            assertEquals("workspace.target", wrongGraph.diagnostics.single().code)

            val unavailableSource =
                listOf(
                    source.copy(range = null),
                    source.copy(range = Range(text.length + 1, text.length + 1)),
                    source.copy(uri = resource.resolve("Closed.sarga")),
                )
            for (selection in unavailableSource) {
                val review = request.copy(subject = ActionContextSubject(source = selection))
                val refused = server.actionContext(review).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
                assertNull(refused.value)
                assertEquals("actions.source-stale", refused.diagnostics.single().code)
            }

            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(resource.toString(), 2),
                    listOf(TextDocumentContentChangeEvent("$text\n")),
                ),
            )
            editor.diagnostics.next()
            val oldSource = server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.source-stale", oldSource.diagnostics.single().code)
            Files.writeString(declaration, "\n", APPEND)
            val changed = FileEvent(declaration.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(changed)))
            assertEquals(
                snapshot.workspace.revision + 1,
                editor.changes
                    .next()
                    .project
                    ?.workspace
                    ?.revision,
            )

            val currentSource = source.copy(version = 2)
            val previousProject = request.copy(subject = ActionContextSubject(source = currentSource))
            val stale = server.actionContext(previousProject).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("actions.workspace-stale", stale.diagnostics.single().code)
            assertNull(stale.value)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun keepsOwningTargetBuildWhenSavedSourceCannotBeReadAndRecoversForAnOpenBuffer() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        writeTargetDeclaration(project)
        val file = project.resolve("src/main/sarga/example/Main.sarga")
        val original = Files.readString(file)
        val unreadable = byteArrayOf(0xC3.toByte(), 0x28)
        Files.write(file, unreadable)
        val resource = file.toUri()
        session { server, editor ->
            server.initialize(initialize(project)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val snapshot = checkNotNull(editor.changes.next().project)
            val target = snapshot.targets.single { it.ref.target == "main" }.ref
            val clicked = ActionContextSelection(ActionContextSubject(resource = resource), snapshot.workspace)
            val disk = checkNotNull(server.actionContext(clicked).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertNull(disk.scope.source)
            assertEquals(listOf("build.owning-target"), disk.actions.map { it.id })
            assertEquals(
                target,
                disk.actions
                    .single()
                    .candidates
                    .single()
                    .target,
            )

            val trimmed = original.trimEnd() + "\nfun reviewStageLighting() = 32\n"
            val document = TextDocumentItem(resource.toString(), "sarga-kotlin", 1, trimmed)
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(document))
            assertEquals(document.version, editor.diagnostics.next().version)
            val offset = trimmed.indexOf("reviewStageLighting")
            val source = ActionContextSource(resource, 1, Range(offset, offset))
            val selected = clicked.copy(subject = ActionContextSubject(source = source))
            val open = checkNotNull(server.actionContext(selected).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertEquals(resource, open.scope.source?.uri)
            assertEquals(1L, open.scope.source?.revision)
            assertTrue(open.actions.any { it.id == "source.definition" })
            val results =
                open.actions
                    .single { it.id == "results.source" }
                    .candidates
                    .single()
            assertEquals(open.scope.source, results.workflow?.sourceReceipts?.source)
            assertTrue(Files.readAllBytes(file).contentEquals(unreadable))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun scopesModuleCreationAndOmitsBuildActionsForSourceOutsideThePublishedRoots() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        val models = Files.createDirectories(project.resolve("scene"))
        val authored = Files.writeString(models.resolve("Planning.sarga"), "package scene\n")
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""},{"projectPath":":scene","directory":"scene"}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.MainModel",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
        session { server, editor ->
            server.initialize(initialize(project)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val snapshot = checkNotNull(editor.changes.next().project)

            fun menu(path: Path): ActionContextResult {
                val query = ActionContextSelection(ActionContextSubject(resource = path.toUri()), snapshot.workspace)
                return checkNotNull(server.actionContext(query).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            }
            val root = menu(project)
            assertTrue(root.actions.any { it.id == "project.add-module" })
            assertTrue(
                root.actions
                    .single { it.id == "build.target" }
                    .candidates
                    .isNotEmpty(),
            )
            val scene = menu(models)
            assertEquals(":scene", scene.scope.module)
            assertTrue(scene.actions.any { it.id == "project.add-submodule" })
            assertTrue(
                scene.actions
                    .single { it.id == "build.target" }
                    .candidates
                    .isEmpty(),
            )
            val workFile = menu(authored)
            assertEquals(":scene", workFile.scope.module)
            assertNull(workFile.scope.source)
            assertTrue(workFile.actions.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun offersInstalledStandaloneActionsForTheExactSavedActingPreview() {
        val folder = Files.createDirectory(sandbox.resolve("standalone")).toRealPath()
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val definition = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val local = Files.copy(definition, folder.resolve("preview.yaml"))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(local)))
        val source = PipelineSourceSelection(local.toUri(), digest)
        val query =
            ActionContextSelection(ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = source)))
        session { server, _ ->
            server.initialize(initialize(folder)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened = server.actionContext(query).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val context = checkNotNull(opened.value)
            assertNull(context.scope.preferredTarget)
            assertEquals(
                source,
                context.actions
                    .first()
                    .candidates
                    .single()
                    .workflow
                    ?.pipelineSource,
            )
            val convert = context.actions.single { it.id == "pipeline.convert" }
            assertEquals("pipeline.project-required", convert.diagnostic?.code)
            assertEquals(PipelineSourceFormat.entries, convert.candidates.map { it.workflow?.pipelineFormat })
            assertFalse(Files.exists(folder.resolve("build")))

            Files.writeString(local, "\n# Updated locally", APPEND)
            val old = server.actionContext(query).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("pipeline.source-changed", old.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun offersOnlyTheExactResolvedCoursePackagingStageForReview() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        session { server, editor ->
            server.initialize(initialize(project)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            val snapshot = checkNotNull(server.currentProject(workspace).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val grant =
                ActionGrant(workspace, "pipeline.discover", true, target.graphFingerprint, "Review Course packaging")
            val listed = server.pipelines(PipelineQuery(target, "course-package-preview", null, grant))
            val entry = checkNotNull(listed.get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value).items.single()
            val ref = checkNotNull(entry.ref)
            val inspect =
                PipelineRequest(
                    target,
                    ref,
                    null,
                    emptyList(),
                    null,
                    grant.copy(action = "pipeline.inspect"),
                    registration = entry,
                )
            val response = server.pipelineGraph(inspect).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val graph = checkNotNull(response.value) { response.diagnostics.joinToString { it.message } }
            assertTrue(graph.resolved)
            val stage = graph.nodes.single { it.id == "package" }
            val reviewed = inspect.copy(graphRevision = graph.revision, stageId = stage.id)

            fun menu(
                choose: PipelineContextSelection,
                owner: WorkspaceRef? = workspace,
            ): WorkflowReply<ActionContextResult> {
                val selection = ActionWorkflowSelection(pipeline = choose)
                val context = ActionContextSelection(ActionContextSubject(workflow = selection), owner)
                return server.actionContext(context).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            }
            val selected = PipelineContextSelection(reviewed, graph)
            val result = checkNotNull(menu(selected).value)
            assertEquals(target, result.scope.preferredTarget)
            assertEquals(selected.copy(request = reviewed.copy(grant = null)), result.scope.workflow?.pipeline)
            assertEquals(result, menu(selected, owner = null).value)
            val previousOwner = menu(selected, owner = workspace.copy(revision = workspace.revision - 1))
            assertNull(previousOwner.value)
            assertEquals("actions.workspace-stale", previousOwner.diagnostics.single().code)
            assertEquals(
                setOf("pipeline.view", "pipeline.results", "pipeline.run-stage"),
                result.actions.map { it.id }.toSet(),
            )
            val run = result.actions.single { it.id == "pipeline.run-stage" }
            assertNull(run.diagnostic)
            assertEquals(
                reviewed.copy(grant = null),
                run.candidates
                    .single()
                    .workflow
                    ?.pipeline,
            )
            assertEquals(ref.uri, result.scope.resource)
            val whole = checkNotNull(menu(PipelineContextSelection(inspect)).value)
            val runPipeline = whole.actions.single { it.id == "pipeline.run" }
            assertNull(runPipeline.diagnostic)
            assertEquals(
                inspect.copy(grant = null),
                runPipeline.candidates
                    .single()
                    .workflow
                    ?.pipeline,
            )
            val unregistered = checkNotNull(menu(PipelineContextSelection(inspect.copy(registration = null))).value)
            assertEquals(
                "actions.prerequisite",
                unregistered.actions
                    .single { it.id == "pipeline.run" }
                    .diagnostic
                    ?.code,
            )
            val provisional = checkNotNull(menu(PipelineContextSelection(reviewed, graph.copy(resolved = false))).value)
            assertEquals(
                "actions.prerequisite",
                provisional.actions
                    .single { it.id == "pipeline.run-stage" }
                    .diagnostic
                    ?.code,
            )

            val foreignRef = ref.copy(target = target.copy(target = "former-owner"))
            val mismatch = menu(PipelineContextSelection(inspect.copy(pipeline = foreignRef)))
            assertNull(mismatch.value)
            assertEquals("actions.pipeline", mismatch.diagnostics.single().code)
            val previousSource = ref.copy(identity = "0".repeat(64))
            val savedBeforeEdit =
                inspect.copy(
                    pipeline = previousSource,
                    registration = entry.copy(ref = previousSource),
                )
            val changed = menu(PipelineContextSelection(savedBeforeEdit))
            assertNull(changed.value)
            assertEquals("pipeline.source-changed", changed.diagnostics.single().code)

            val stale = reviewed.copy(graphRevision = "earlier-course-packaging-graph")
            val denied = menu(PipelineContextSelection(stale, graph))
            assertNull(denied.value)
            assertEquals("actions.pipeline-graph", denied.diagnostics.single().code)
            for (selection in listOf(reviewed.copy(stageId = "removed-stage"), reviewed.copy(graphRevision = null))) {
                val wrongStage = menu(PipelineContextSelection(selection, graph))
                assertNull(wrongStage.value)
                assertEquals("actions.pipeline-stage", wrongStage.diagnostics.single().code)
            }
            val disconnected =
                menu(PipelineContextSelection(reviewed.copy(target = target.copy(target = "retired-course")), graph))
            assertNull(disconnected.value)
            assertEquals("workspace.target", disconnected.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun bindsPipelineActionsToTheExactSourceRegistrationAndStage() {
        val project = scaffoldAuthoringProject(sandbox).toRealPath()
        writeTargetDeclaration(project)
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val definition = reference.resolve("examples/blender/acting/pipelines/preview.yaml")
        val saved = Files.copy(definition, project.resolve("preview.yaml"))
        Files.writeString(
            project.resolve("sarga.run.json"),
            """{"pipelines":[{"id":":acting-preview","source":"preview.yaml"}]}""",
        )

        session { server, _ ->
            server.initialize(initialize(project)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened =
                checkNotNull(
                    server.openProject(OpenProject(project.toUri())).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value,
                )
            val target = opened.targets.single { it.ref.target == "main" }.ref
            val grant =
                ActionGrant(
                    opened.workspace,
                    "pipeline.discover",
                    true,
                    target.graphFingerprint,
                    "Review Acting Preview",
                )
            val discovered =
                server
                    .pipelines(
                        PipelineQuery(target, "acting", null, grant),
                    ).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val registered = checkNotNull(discovered.value).items.single()
            val pipeline = checkNotNull(registered.ref)
            val listed = server.listPipelines(PipelineList(target)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val listedRegistration = checkNotNull(listed.value).items.single { it.id == registered.id }
            assertEquals(pipeline.uri, listedRegistration.ref?.uri)
            val oldTarget = target.copy(graphFingerprint = "older-acting-preview-graph")
            val previousList = server.listPipelines(PipelineList(oldTarget)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertNull(previousList.value)
            assertEquals("workspace.target", previousList.diagnostics.single().code)

            val inspect =
                PipelineRequest(target, pipeline, null, emptyList(), null, grant.copy(action = "pipeline.inspect"))
            val graph = checkNotNull(server.pipelineGraph(inspect).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
            assertFalse(graph.resolved)
            val request = inspect.copy(graphRevision = graph.revision, registration = registered)
            val prepared = PipelineContextSelection(request, graph)

            fun actions(selection: PipelineContextSelection): WorkflowReply<ActionContextResult> {
                val workflow = ActionWorkflowSelection(pipeline = selection)
                val context = ActionContextSelection(ActionContextSubject(workflow = workflow), opened.workspace)
                return server.actionContext(context).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            }

            val whole = checkNotNull(actions(prepared).value).actions.associateBy { it.id }
            val run = whole.getValue("pipeline.run").candidates.single()
            assertEquals(request.copy(grant = null), run.workflow?.pipeline)
            val gson = Gson()
            val optionalBindings = gson.toJsonTree(prepared).asJsonObject
            optionalBindings.getAsJsonObject("request").add("inputBindings", JsonNull.INSTANCE)
            val previousEditor = gson.fromJson(optionalBindings, PipelineContextSelection::class.java)
            val normalized = checkNotNull(actions(previousEditor).value)
            assertEquals(whole.values.toList(), normalized.actions)
            assertEquals(
                request.copy(grant = null),
                normalized.scope.workflow
                    ?.pipeline
                    ?.request,
            )
            val unopened = request.copy(graphRevision = null)
            for (review in listOf(PipelineContextSelection(unopened), prepared.copy(request = unopened))) {
                val parent = checkNotNull(actions(review).value).actions.associateBy { it.id }
                assertEquals(whole.keys, parent.keys)
                assertEquals(
                    unopened.copy(grant = null),
                    parent
                        .getValue("pipeline.run")
                        .candidates
                        .single()
                        .workflow
                        ?.pipeline,
                )
                assertEquals(whole.getValue("pipeline.run").diagnostic, parent.getValue("pipeline.run").diagnostic)
            }
            val viewOnly = checkNotNull(actions(prepared.copy(request = request.copy(registration = null))).value)
            assertTrue(viewOnly.actions.single { it.id == "pipeline.run" }.diagnostic != null)
            val stage = prepared.copy(request = request.copy(stageId = "preview"))
            val unresolved = checkNotNull(actions(stage).value).actions.single { it.id == "pipeline.run-stage" }
            assertTrue(unresolved.diagnostic != null)
            assertEquals(
                stage.request.copy(grant = null),
                unresolved.candidates
                    .single()
                    .workflow
                    ?.pipeline,
            )
            val nonRunnable = prepared.copy(request = request.copy(registration = registered.copy(runnable = false)))
            val recorded = checkNotNull(actions(nonRunnable).value)
            val blocked = recorded.actions.single { it.id == "pipeline.run" }
            assertEquals("actions.prerequisite", blocked.diagnostic?.code)
            val offered = blocked.candidates.single()
            assertEquals(nonRunnable.request.copy(grant = null), offered.workflow?.pipeline)
            assertTrue(recorded.actions.any { it.id == "pipeline.view" && it.diagnostic == null })

            val foreignPipeline = pipeline.copy(identity = "previous-definition")
            val previousTarget = target.copy(graphFingerprint = "earlier-course-graph")
            val wrongOwner = pipeline.copy(target = previousTarget)
            val foreignOwner = prepared.copy(request = request.copy(pipeline = wrongOwner, registration = null))
            val outside = pipeline.copy(uri = definition.toUri())
            val alias = Files.createSymbolicLink(project.resolve("preview-alias.yaml"), saved)
            val symbolic = pipeline.copy(uri = alias.toUri())
            val denied =
                listOf(
                    prepared.copy(request = request.copy(registration = registered.copy(ref = foreignPipeline))) to
                        "actions.pipeline",
                    prepared.copy(graph = graph.copy(pipeline = foreignPipeline)) to "actions.pipeline-graph",
                    prepared.copy(request = request.copy(graphRevision = "previous-acting-preview")) to
                        "actions.pipeline-graph",
                    foreignOwner to "actions.pipeline",
                    prepared.copy(request = request.copy(pipeline = outside, registration = null)) to
                        "pipeline.source-changed",
                    prepared.copy(request = request.copy(pipeline = symbolic, registration = null)) to
                        "pipeline.source-changed",
                    stage.copy(graph = null) to "actions.pipeline-stage",
                    stage.copy(request = stage.request.copy(graphRevision = null)) to "actions.pipeline-stage",
                    stage.copy(request = stage.request.copy(stageId = "deleted-stage")) to "actions.pipeline-stage",
                )
            for ((selection, code) in denied) {
                val rejected = actions(selection)
                assertNull(rejected.value)
                assertEquals(code, rejected.diagnostics.single().code)
            }
            Files.writeString(saved, "\n# A newer Acting Preview definition", APPEND)
            val stale = actions(prepared)
            assertNull(stale.value)
            assertEquals("pipeline.source-changed", stale.diagnostics.single().code)
            assertFalse(Files.exists(project.resolve(".gradle")))
            assertFalse(Files.exists(project.resolve("build/sarga/ide")))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["kotlin", "java"])
    @EnabledIfEnvironmentVariable(named = "SARGA_PIPELINE_SCOPE_FIXTURE", matches = ".+")
    fun keepsPublicPipelineActionsAndIndependentCapabilitiesAvailable(dialect: String) {
        val fixture = Path.of(checkNotNull(System.getenv("SARGA_PIPELINE_SCOPE_FIXTURE")))
        val root = fixture.resolve(dialect).toRealPath()
        session { server, _ ->
            server.initialize(initialize(root)).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened =
                checkNotNull(
                    server.openProject(OpenProject(root.toUri())).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value,
                )
            val target = opened.targets.single { it.ref.target == "studio-library" }
            val available = target.capabilities.available
            assertTrue(
                available.containsAll(listOf("editor.analyze", "build.actions.list", "run.plan")),
                available.toString(),
            )
            assertFalse(available.any { it == "pipeline.graph" || it == "pipeline.start" })

            val menu = ActionContextSelection(ActionContextSubject(target = target.ref), opened.workspace)
            val targetActions =
                checkNotNull(
                    server.actionContext(menu).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value,
                ).actions
            for (id in listOf("pipeline.view", "pipeline.run")) {
                assertNull(targetActions.single { it.id == id }.diagnostic)
            }
            assertNull(targetActions.single { it.id == "build.target" }.diagnostic)

            val reply =
                server
                    .listPipelines(
                        PipelineList(target.ref, savedYamlOnly = true),
                    ).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val listed = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
            val entry = listed.items.single { it.id == ":lotus-m1-studio-assets" }
            val source = checkNotNull(entry.ref)
            val authored = root.resolve("src/main/pipelines/lotus-m1-studio-assets.yaml")
            assertEquals(authored.toUri(), source.uri)
            assertEquals(target.ref, source.target)
            assertEquals(root.relativize(authored).toString(), entry.origin)
            assertEquals(listed.revision, entry.revision)
            assertEquals("", entry.version)
            assertTrue(entry.runnable)

            val exact = PipelineRequest(target.ref, source, null, emptyList(), null, null, entry)

            fun runAction(selection: PipelineRequest): ContextualAction {
                val context = ActionWorkflowSelection(pipeline = PipelineContextSelection(selection))
                val request = ActionContextSelection(ActionContextSubject(workflow = context), opened.workspace)
                val result = checkNotNull(server.actionContext(request).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS).value)
                return result.actions.single { it.id == "pipeline.run" }
            }
            assertNull(runAction(exact).diagnostic)
            val reviewed = runAction(exact.copy(profile = "review"))
            assertEquals(target.capabilities.unavailable.getValue("pipeline.graph"), reviewed.diagnostic)

            val ring = listed.items.single { it.id == ":lotus-m1-ring" }
            val ringSource = checkNotNull(ring.ref)
            val grant =
                ActionGrant(
                    opened.workspace,
                    "pipeline.inspect",
                    true,
                    target.ref.graphFingerprint,
                    "Open the saved ring graph",
                )
            val preview =
                PipelineRequest(target.ref, ringSource, null, emptyList(), null, grant, ring, authoredPreview = true)
            val inspected = server.pipelineGraph(preview).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val graph = checkNotNull(inspected.value) { inspected.diagnostics.joinToString { it.message } }
            assertFalse(graph.resolved)
            assertEquals(ringSource.identity, graph.revision)
            assertEquals(
                listOf(
                    "band",
                    "cup-petal",
                    "shoulder-petal",
                    "center-diamond",
                    "cup",
                    "assembly",
                ),
                graph.nodes.map {
                    it.id
                },
            )
            val assembly = graph.nodes.last()
            assertEquals(listOf("band", "cup", "shoulder_petal", "diamond"), assembly.authoredInputs.map { it.id })
            assertEquals("build/results/assets/lotus-ring.blend", assembly.authoredOutputs.single().path)
            assertTrue(PipelineHandoff("cup-petal", "component", "cup", "cup_petal", null) in graph.handoffs)
            assertEquals(listOf("cup-petal"), graph.dependencies.getValue("cup"))
            assertTrue(graph.diagnostics.isEmpty())
            assertFalse(Files.exists(root.resolve("build/results/assets/lotus-ring.blend")))
            val refused =
                server
                    .runPipeline(
                        WorkflowRequest(preview.copy(grant = grant.copy(action = "pipeline.run"))),
                    ).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("pipeline.selection", refused.diagnostics.single().code)

            val live = server.listSharedPipelineRuns(target.ref).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            val inventory = checkNotNull(live.value) { live.diagnostics.joinToString { it.message } }
            assertEquals(root.toUri(), inventory.scope.root)
            val selection = SharedRunSelection(target.ref, inventory.scope, UUID.randomUUID())
            val stale = selection.copy(scope = selection.scope.copy(sdkRevision = "stale-sdk"))
            val rejected =
                server
                    .observeSharedPipelineRun(
                        WorkflowRequest(stale),
                    ).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("run.progress-scope", rejected.diagnostics.single().code)
            val unavailable =
                server
                    .observeSharedPipelineRun(
                        WorkflowRequest(selection),
                    ).get(CONTEXT_TIMEOUT, TimeUnit.SECONDS)
            assertEquals("RUN_PROGRESS_UNAVAILABLE", unavailable.diagnostics.single().code)
        }
    }

    private fun actionContext(
        workspaces: SargaWorkspaceService,
        documents: LspDocuments,
        clients: SargaClientComposition,
        operations: WorkflowOperations,
    ): WorkspaceActionContext =
        WorkspaceActionContext(
            workspaces,
            LspActionSources(documents, workspaces),
            WorkspaceActionCatalogue(ExecutionActionChoices(workspaces, clients)),
            EvidenceActionChoices(clients),
            WorkflowActionContext(workspaces, operations, clients),
        )

    private fun writeTargetDeclaration(project: Path): Path =
        Files.writeString(
            project.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.MainModel",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
}

private const val CONTEXT_TIMEOUT = 60L
