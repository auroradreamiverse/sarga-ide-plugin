package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceFormat
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import com.google.gson.Gson
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.ClientCapabilities
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.SemanticTokensParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.TypeHierarchyPrepareParams
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardOpenOption.APPEND
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_LEGACY_PROJECT", matches = ".+")
class LegacySdkLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun offersGradlePreparationForTheExactLegacyTestAfterItsInputsChange() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val approval = ActionGrant(opened.workspace, "gradle.import", true, "", "Review the declared smoke test")
            val refreshed = await(server.refresh(WorkflowRequest(approval)))
            val project = checkNotNull(refreshed.value) { refreshed.diagnostics.joinToString { it.message } }
            val model = project.targets.single { it.ref.target == "main" }
            val test = project.targets.single { it.ref.target == "smoke" }
            assertTrue("gradle" in test.capabilities.available)
            assertFalse("tests.discover" in test.capabilities.available)

            val folder = ActionContextSelection(ActionContextSubject(resource = root.toUri()), project.workspace)
            val target = ActionContextSelection(ActionContextSubject(target = test.ref), project.workspace)
            val menu = checkNotNull(await(server.actionContext(folder)).value)
            val choices =
                menu.actions
                    .single { it.id == "test.run" }
                    .candidates
                    .associateBy { it.target }
            assertNotNull(choices.getValue(model.ref).diagnostic)
            val before = choices.getValue(test.ref)
            assertNull(before.diagnostic)
            assertFalse(before.requiresGradlePreparation)

            val build =
                Files.writeString(
                    root.resolve("build.gradle.kts"),
                    "\n// Recheck the smoke target inputs\n",
                    APPEND,
                )
            val event = FileEvent(build.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(event)))
            val invalidated =
                generateSequence { editor.changes.next() }.first {
                    it.root == root.toUri() &&
                        it.needsImport
                }
            assertEquals(project.workspace, invalidated.project?.workspace)
            val stale = checkNotNull(await(server.actionContext(target)).value)
            val after =
                stale.actions
                    .single { it.id == "test.run" }
                    .candidates
                    .single()
            assertEquals(test.ref, after.target)
            assertNull(after.diagnostic)
            assertTrue(after.requiresGradlePreparation)
            assertNotNull(after.preparationFingerprint)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/smoke/compiled/code.jar")))
        }
    }

    @Test
    fun keepsGradleSmokeResultsAndRetriesBoundToTheDeclaredTestWithoutANativeMatrix() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LEGACY_PROJECT"))).toRealPath()
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            val review = ActionGrant(workspace, "gradle.import", true, "", "Review the declared smoke test")
            val imported = await(server.refresh(WorkflowRequest(review)))
            val graph = checkNotNull(imported.value) { imported.diagnostics.joinToString { it.message } }
            val target = graph.targets.single { it.ref.target == "smoke" }.ref
            val declared = await(server.tests(target))
            val test =
                checkNotNull(declared.value) { declared.diagnostics.joinToString { it.message } }
                    .single { it.gradleTask == ":sargaTest__smoke" }
            val choice = TestContextSelection(test)
            val selection = ActionWorkflowSelection(test = choice)
            val offered = checkNotNull(await(server.actionContext(workflow(selection, target))).value)
            val runCase = offered.actions.single { it.id == "test.run-case" }
            assertEquals(
                choice,
                runCase.candidates
                    .single()
                    .workflow
                    ?.test,
            )
            val grant =
                ActionGrant(
                    graph.workspace,
                    "testing.run",
                    true,
                    target.graphFingerprint,
                    "Run the declared smoke test",
                )
            val request = TestRunRequest(listOf(test), null, emptyList(), grant)
            val completed = server.runTests(WorkflowRequest(request)).get(120, TimeUnit.SECONDS)
            val output = checkNotNull(completed.value) { completed.diagnostics.joinToString { it.message } }
            assertEquals(OperationPhase.COMPLETED, completed.phase)
            val result = output.cases.single()
            assertEquals(test, result.test)
            assertNull(result.native)
            assertEquals("unreported", result.status)
            assertTrue(result.taskPhase in setOf(OperationPhase.COMPLETED, OperationPhase.REUSED))
            assertTrue(result.diagnostics.any { it.code == "testing.report-unavailable" })

            val actions =
                checkNotNull(
                    await(server.actionContext(workflow(ActionWorkflowSelection(testResult = result), target))).value,
                ).actions.associateBy { it.id }
            val retained =
                actions
                    .getValue("test.results")
                    .candidates
                    .single()
                    .workflow
            assertEquals(result, retained?.testResult)
            assertEquals(result.evidence, retained?.artefacts)
            assertEquals(
                result,
                actions
                    .getValue("test.retry")
                    .candidates
                    .single()
                    .workflow
                    ?.testResult,
            )
            assertEquals(result.evidence.isNotEmpty(), "test.compare" in actions)
            val evidence = result.evidence.firstOrNull()
            if (evidence != null && evidence.receiptId == null) {
                val wrongBuild = selection.copy(test = choice.copy(build = TestBuildSelection(target, evidence)))
                val diagnostic =
                    checkNotNull(await(server.actionContext(workflow(wrongBuild, target))).value)
                        .actions
                        .single { it.id == "test.run-case" }
                assertTrue(diagnostic.candidates.isEmpty())
                assertEquals("testing.build", diagnostic.diagnostic?.code)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun keepsPublishedSourceLinksWhenTheSdkCannotListLinkedReceipts() {
        val legacy = Path.of(checkNotNull(System.getenv("SARGA_LSP_LEGACY_PROJECT"))).toRealPath()
        val root = sandbox.toRealPath()
        for (name in listOf(
            "sarga.build.json",
            "settings.gradle.kts",
            "build.gradle.kts",
            "gradle.properties",
            "gradle.lockfile",
            "settings-gradle.lockfile",
            "gradlew",
        )) {
            Files.copy(legacy.resolve(name), root.resolve(name), COPY_ATTRIBUTES)
        }
        legacy.resolve("gradle").toFile().copyRecursively(root.resolve("gradle").toFile())
        legacy.resolve("src").toFile().copyRecursively(root.resolve("src").toFile())
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val definition =
            Files.copy(
                reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
                root.resolve("preview.yaml"),
            )
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("sarga.run.json"),
            """
            {"pipelines":[{"id":":acting-preview","source":"preview.yaml","inputs":[{"path":"src/main/sarga/example/Main.sarga"}]}]}
            """.trimIndent(),
        )
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(await(server.openProject(OpenProject(root.toUri()))).value)
            val review =
                ActionGrant(opened.workspace, "gradle.import", true, "", "Review the published pipeline sources")
            val imported = await(server.refresh(WorkflowRequest(review)))
            val graph = checkNotNull(imported.value) { imported.diagnostics.joinToString { it.message } }
            val target = graph.targets.single { it.ref.target == "main" }
            val prerequisite = checkNotNull(capabilityDiagnostic(target, "receipts.list"))
            for ((file, relation) in listOf(
                definition to PipelineSourceRelation.DEFINITION,
                source to PipelineSourceRelation.CONSUMER,
            )) {
                val bytes = Files.readAllBytes(file)
                val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                val span = SourceSpan(file.toUri(), null, SourceRange(0, bytes.decodeToString().length), digest)
                val reply = await(server.sourcePipelines(SourcePipelineQuery(target.ref, span)))
                val lineage = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
                val link = lineage.items.single()
                assertEquals(":acting-preview", link.pipelineId)
                assertEquals(target.ref, link.target)
                assertEquals(relation, link.relation)
                assertNull(link.receipt)
                assertEquals(listOf(prerequisite), lineage.diagnostics)
                assertNull(lineage.next)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun keepsPipelineInspectionAndConversionWhenTheSdkHasNoStandaloneValidation() {
        val legacy = Path.of(checkNotNull(System.getenv("SARGA_LSP_LEGACY_PROJECT"))).toRealPath()
        val root = sandbox.toRealPath()
        Files.copy(legacy.resolve("sarga.build.json"), root.resolve("sarga.build.json"))
        val reference = Path.of(checkNotNull(System.getenv("SARGA_REFERENCE_CHECKOUT")))
        val source =
            Files.copy(
                reference.resolve("examples/blender/acting/pipelines/preview.yaml"),
                root.resolve("preview.yaml"),
            )
        val bytes = Files.readAllBytes(source)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val selection = PipelineSourceSelection(source.toUri(), digest)
        session { server, _ ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val subject = ActionContextSubject(workflow = ActionWorkflowSelection(pipelineSource = selection))
            val offered = await(server.actionContext(ActionContextSelection(subject)))
            val actions =
                checkNotNull(offered.value) { offered.diagnostics.joinToString { it.message } }
                    .actions
                    .associateBy { it.id }
            val inspection =
                checkNotNull(
                    actions
                        .getValue("pipeline.open-definition")
                        .candidates
                        .single()
                        .workflow,
                )
            val workspace = checkNotNull(inspection.pipelineWorkspace)
            val query = PipelineSourceQuery(workspace, selection)
            val inspected = checkNotNull(await(server.inspectPipelineSource(query)).value)
            assertEquals(bytes.decodeToString(), inspected.text)
            val validate = actions.getValue("pipeline.validate")
            assertEquals("actions.prerequisite", validate.diagnostic?.code)
            val rejected = await(server.validatePipelineSource(query))
            assertNull(rejected.value)
            assertEquals("sdk.unsupported", rejected.diagnostics.single().code)
            val convert = actions.getValue("pipeline.convert")
            assertNull(convert.diagnostic)
            assertEquals(PipelineSourceFormat.entries, convert.candidates.map { it.workflow?.pipelineFormat })
            assertTrue(Files.readAllBytes(source).contentEquals(bytes))
        }
    }

    private fun workflow(
        selection: ActionWorkflowSelection,
        target: TargetRef,
    ) = ActionContextSelection(ActionContextSubject(workflow = selection), target.workspace)

    @Test
    fun keepsSdkAuthoringUnavailableWhenAnOlderSdkDoesNotProvideIt() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_LEGACY_PROJECT"))).toRealPath()
        session { server, editor ->
            val params = initialize(root).apply { capabilities = legacyClient() }
            server.initialize(params).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val workspace = checkNotNull(editor.changes.next().project).workspace
            assertEquals(
                "workspace/didChangeWatchedFiles",
                editor.registrations
                    .next()
                    .registrations
                    .single()
                    .method,
            )
            val approved = ActionGrant(workspace, "gradle.import", true, "", "Review the older SDK starter")
            val imported =
                server
                    .refresh(
                        WorkflowRequest(approved),
                    ).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val graph = checkNotNull(imported.value) { imported.diagnostics.joinToString { it.message } }
            val target = graph.targets.single { it.ref.target == "main" }.ref
            val reply = server.selectTarget(target).get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val selected = checkNotNull(reply.value) { reply.diagnostics.joinToString { it.message } }
            assertEquals(
                "sdk.unsupported",
                selected.capabilities.unavailable
                    .getValue("source analysis")
                    .code,
            )
            assertEquals(
                "sdk.unsupported",
                selected.capabilities.unavailable
                    .getValue("contextual completion")
                    .code,
            )
            verifyEditorFallback(server, editor, root)
            verifyContextualFallback(server, root, target)
        }
    }

    private fun verifyEditorFallback(
        server: TestServer,
        editor: Editor,
        root: Path,
    ) {
        val file = root.resolve("src/main/sarga/example/Main.sarga")
        val source = Files.readString(file)
        val document = TextDocumentIdentifier(file.toUri().toString())
        val service = server.textDocumentService
        service.didOpen(DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", 1, source)))
        assertTrue(
            editor.diagnostics
                .next()
                .diagnostics
                .isEmpty(),
        )
        val caret = Position(0, 0)
        val completed = await(service.completion(CompletionParams(document, caret)))
        assertNotNull(completed.right)
        assertTrue(completed.right.items.isEmpty())
        assertTrue(completed.right.isIncomplete)
        assertTrue(await(service.prepareCallHierarchy(CallHierarchyPrepareParams(document, caret))).isEmpty())
        assertTrue(await(service.prepareTypeHierarchy(TypeHierarchyPrepareParams(document, caret))).isEmpty())
        assertTrue(await(service.semanticTokensFull(SemanticTokensParams(document))).data.isEmpty())
        val symbols = await(server.workspaceService.symbol(WorkspaceSymbolParams("MainModel")))
        assertTrue(symbols.map({ it.isEmpty() }, { it.isEmpty() }))
        assertNull(editor.registrations.poll(REGISTRATION_GRACE_SECONDS, TimeUnit.SECONDS))
        assertEquals(source, Files.readString(file))
    }

    private fun verifyContextualFallback(
        server: TestServer,
        root: Path,
        target: TargetRef,
    ) {
        val path = root.resolve("src/main/sarga/example/Main.sarga")
        val offset = SourceRange(0, 0)
        val editorSource = ActionContextSource(path.toUri(), 1, offset)
        val context = ActionContextSelection(ActionContextSubject(source = editorSource), target.workspace)
        val offered = await(server.actionContext(context))
        val menu = checkNotNull(offered.value) { offered.diagnostics.joinToString { it.message } }
        val build =
            menu.actions
                .single { it.id == "build.owning-target" }
                .candidates
                .single()
        assertEquals(target, build.target)
        assertNull(build.buildAction)
        assertNull(build.diagnostic)
        val navigation = menu.actions.single { it.id == "source.definition" }
        assertTrue(navigation.candidates.none { it.diagnostic == null })

        val selected = checkNotNull(menu.scope.source)
        val sourceResults = await(server.artefacts(ArtefactQuery(target, null, null, null, source = selected)))
        val receipts = checkNotNull(sourceResults.value) { sourceResults.diagnostics.joinToString { it.message } }
        assertTrue(receipts.items.isEmpty())
        assertNull(receipts.next)
        val resultChoices = menu.actions.single { it.id == "results.source" }.candidates
        val resultAvailability = resultChoices.single { it.target == target }.diagnostic
        val pipelines = await(server.sourcePipelines(SourcePipelineQuery(target, selected)))
        if (resultAvailability == null) {
            val uses = checkNotNull(pipelines.value) { pipelines.diagnostics.joinToString { it.message } }
            assertTrue(uses.items.isEmpty())
            assertNull(uses.next)
        } else {
            assertNull(pipelines.value)
            assertTrue(resultAvailability in pipelines.diagnostics)
        }

        val edit = AuthoringEditRequest(path.toUri().toString(), 1, "organizeImports", offset, EditorActionSelection())
        val review = await(server.authoringEditPreview(edit))
        assertNull(review.value)
        assertEquals("authoring.edit-stale", review.diagnostics.single().code)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(LEGACY_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun legacyClient(): ClientCapabilities =
        Gson().fromJson(
            """{"workspace":{"didChangeWatchedFiles":{"dynamicRegistration":true}},
            "textDocument":{"completion":{"dynamicRegistration":true},"definition":{"dynamicRegistration":true},
            "semanticTokens":{"dynamicRegistration":true}}}""",
            ClientCapabilities::class.java,
        )
}

private const val LEGACY_RESPONSE_TIMEOUT_SECONDS = 45L
private const val REGISTRATION_GRACE_SECONDS = 1L
