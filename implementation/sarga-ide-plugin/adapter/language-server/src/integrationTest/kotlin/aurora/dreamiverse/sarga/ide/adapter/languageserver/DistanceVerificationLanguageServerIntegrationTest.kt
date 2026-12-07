package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.json.adapters.EnumTypeAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_LSP_DISTANCE_PROJECT", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
@Timeout(DISTANCE_WORKFLOW_TIMEOUT_SECONDS)
class DistanceVerificationLanguageServerIntegrationTest {
    private val wire =
        GsonBuilder()
            .registerTypeAdapterFactory(EnumTypeAdapter.Factory())
            .also(::configureSargaJson)
            .create()

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    fun keepsEvidenceAndMenuActionsScopedToTheRetainedFailedTestCell() {
        withRetainedFailedCell { server, _, retained ->
            val menu = value(savedCellContext(server, retained))
            val choices = menu.actions.associateBy { it.id }
            assertEquals(setOf("test.results", "test.compare", "test.retry"), choices.keys)
            for (action in choices.values) {
                val choice = checkNotNull(action.candidates.single().workflow)
                assertEquals(retained.evidence, choice.artefacts)
                assertEquals(retained, choice.testResult)
                assertEquals(retained.test.target.workspace, menu.scope.workspace)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_PASSED_CELL", matches = ".+")
    fun reopensThePassedCellWithoutOfferingRetryAndKeepsItsCaseSelectable() {
        withRetainedFailedCell { server, _, failed ->
            val cellId = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_PASSED_CELL"))
            val declared = value(await(server.tests(failed.test.target))).single { it.id == "correct-distance" }
            val native = checkNotNull(failed.native).copy(cellId = cellId)
            val selection = failed.copy(test = declared, native = native, evidence = emptyList())
            val menu = value(savedCellContext(server, selection))
            val results = menu.actions.single { it.id == "test.results" }
            val reopened = checkNotNull(results.candidates.single().workflow)
            val passed = checkNotNull(reopened.testResult)
            assertEquals(declared.id, passed.test.id)
            assertEquals("passed", passed.status)
            assertEquals(cellId, passed.native?.cellId)
            assertEquals(native.matrixReceipt, passed.native?.matrixReceipt)
            assertEquals(passed.evidence, reopened.artefacts)
            val expected =
                if (passed.evidence.isEmpty()) setOf("test.results") else setOf("test.results", "test.compare")
            assertEquals(expected, menu.actions.map { it.id }.toSet())
            verifyDeclaredCaseActions(server, declared)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    fun rejectsSavedCellSelectionsThatReferToAnotherOwnerOrToANonMatrixReceipt() {
        withRetainedFailedCell { server, project, retained ->
            val cell = checkNotNull(retained.native)
            val receipt = checkNotNull(cell.matrixReceipt)
            val other = project.targets.single { it.ref.target == "main" }.ref
            val wrongOwner = cell.copy(matrixReceipt = receipt.copy(target = other))
            val wrongType = cell.copy(matrixReceipt = retained.evidence.single())
            val missing = cell.copy(matrixReceipt = null)
            for ((native, code) in listOf(
                wrongOwner to "actions.test-receipt",
                missing to "actions.test-receipt",
                wrongType to "testing.matrix",
            )) {
                val rejected = savedCellContext(server, retained.copy(native = native))
                assertNull(rejected.value)
                assertEquals(code, rejected.diagnostics.single().code)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    fun rejectsBlankOrExpiredSavedCellSelectionsBeforeOfferingRetry() {
        withRetainedFailedCell { server, _, retained ->
            val cell = checkNotNull(retained.native)
            val invalid =
                listOf(
                    cell.copy(cellId = " ") to "testing.matrix",
                    cell.copy(matrixId = "replaced-matrix") to "actions.test-cell",
                    cell.copy(selectionRevision = "earlier-catalogue") to "actions.test-cell",
                )
            for ((native, code) in invalid) {
                val rejected = savedCellContext(server, retained.copy(native = native))
                assertNull(rejected.value)
                assertEquals(code, rejected.diagnostics.single().code)
            }
            assertTrue(value(savedCellContext(server, retained)).actions.any { it.id == "test.retry" })
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_BUILD", matches = ".+")
    fun keepsTestChoicesAndApprovalBoundToTheBuildBehindTheSavedMatrix() {
        withRetainedFailedCell { server, _, retained ->
            val target = retained.test.target
            val buildId = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_BUILD"))
            val query = ArtefactQuery(target, "jvm-class-archive", null, null, limit = 100)
            val receipts = value(await(server.artefacts(query)))
            val archive = receipts.items.single { it.ref.receiptId == buildId }.ref
            val build = TestBuildSelection(target, archive)
            val catalogue = value(await(server.testBuildChoices(build)))
            val selected = catalogue.single { it.id == retained.test.id }
            verifyCaseActions(server, TestContextSelection(selected, build))

            val wrongEvidence = build.copy(build = checkNotNull(retained.native?.matrixReceipt))
            val selectedWithMatrix = TestContextSelection(selected, wrongEvidence)
            val subject = ActionContextSubject(workflow = ActionWorkflowSelection(test = selectedWithMatrix))
            val blocked = value(await(server.actionContext(ActionContextSelection(subject)))).actions.single()
            val rejectedCatalogue = await(server.testBuildChoices(wrongEvidence))
            assertNull(rejectedCatalogue.value)
            assertEquals(rejectedCatalogue.diagnostics.first(), blocked.diagnostic)
            assertTrue(blocked.candidates.isEmpty())

            val grant =
                ActionGrant(target.workspace, "testing.run", false, target.graphFingerprint, "Review distance cases")
            val rejected = await(server.rerunTest(WorkflowRequest(Confirmed(retained, grant))))
            assertNull(rejected.value)
            assertEquals("testing.unapproved", rejected.diagnostics.single().code)
        }
    }

    @Test
    @Timeout(DISTANCE_MATRIX_WORKFLOW_TIMEOUT_SECONDS)
    fun keepsNativeFailedCellEvidenceAndComparesTheRetriedReceiptOverLsp() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_DISTANCE_PROJECT"))).toRealPath()
        session { server, editor ->
            val target = importDistanceAssertions(server, editor, root)
            val request = reviewedMatrix(server, target)
            verifyMatrix(server, editor, request)
        }
    }

    private fun withRetainedFailedCell(exercise: (TestServer, ProjectSnapshot, TestCaseResult) -> Unit) {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_DISTANCE_PROJECT"))).toRealPath()
        val receiptId = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_MATRIX"))
        session { server, editor ->
            val owner = importDistanceAssertions(server, editor, root)
            val graph = value(await(server.currentProject(owner.workspace)))
            val query = ArtefactQuery(owner, "sarga-test-matrix", null, null, limit = 100)
            val receipt = value(await(server.artefacts(query))).items.single { it.ref.receiptId == receiptId }.ref
            val failed = value(await(server.retainedTests(receipt))).single { it.test.id == "incorrect-distance" }
            assertEquals("failed", failed.status)
            assertEquals(owner, failed.test.target)
            exercise(server, graph, failed)
        }
    }

    private fun savedCellContext(
        server: TestServer,
        selection: TestCaseResult,
    ): WorkflowReply<ActionContextResult> {
        val subject = ActionContextSubject(workflow = ActionWorkflowSelection(testResult = selection))
        return await(server.actionContext(ActionContextSelection(subject, selection.test.target.workspace)))
    }

    private fun importDistanceAssertions(
        server: TestServer,
        editor: Editor,
        root: Path,
    ): TargetRef {
        await(server.initialize(initialize(root)))
        server.initialized(InitializedParams())
        val workspace = checkNotNull(editor.changes.next().project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Review distance assertion build")
        val project = value(await(server.refresh(WorkflowRequest(grant))))
        return project.targets.single { it.ref.target == "smoke" }.ref
    }

    private fun reviewedMatrix(
        server: TestServer,
        target: TargetRef,
    ): TestRunRequest {
        val artifact = compileDistanceAssertions(server, target)
        val declared = value(await(server.tests(target))).filter { it.suite == "units" }
        assertEquals(setOf("correct-distance", "incorrect-distance"), declared.map { it.id }.toSet())
        verifyDeclaredCaseActions(server, declared.single { it.id == "correct-distance" })
        val selection = TestBuildSelection(target, artifact)
        val stale = await(server.testBuildChoices(selection.copy(target = target.copy(graphFingerprint = "old-graph"))))
        assertNull(stale.value)
        assertEquals("workspace.target", stale.diagnostics.single().code)
        val cases = value(await(server.testBuildChoices(selection))).filter { it.suite == "units" }
        assertEquals(setOf("correct-distance", "incorrect-distance"), cases.map { it.id }.toSet())
        verifyCaseActions(server, TestContextSelection(cases.first(), selection))
        val destination = checkNotNull(cases.first().native).destinations.single { it.id == "local-desktop" }
        val choices =
            cases.map {
                checkNotNull(it.native).cellChoices.single { choice ->
                    choice.evidenceMode ==
                        "local-jvm"
                }
            }
        val grant =
            ActionGrant(target.workspace, "testing.run", true, target.graphFingerprint, "Review both distance cases")
        val request =
            TestRunRequest(
                cases,
                artifact,
                listOf(destination),
                grant,
                "local-jvm",
                listOf("main"),
                choices.map { it.choiceId },
            )
        val empty = await(server.runTests(WorkflowRequest(request.copy(cases = emptyList()))))
        assertNull(empty.value)
        assertEquals("workspace.target", empty.diagnostics.single().code)
        val refused = await(server.runTests(WorkflowRequest(request.copy(grant = grant.copy(trusted = false)))))
        assertNull(refused.value)
        assertEquals("testing.unapproved", refused.diagnostics.single().code)
        return request
    }

    private fun verifyDeclaredCaseActions(
        server: TestServer,
        declared: TestCaseRef,
    ) {
        fun actions(selection: TestContextSelection): WorkflowReply<ActionContextResult> {
            val subject = ActionContextSubject(workflow = ActionWorkflowSelection(test = selection))
            return await(server.actionContext(ActionContextSelection(subject)))
        }
        val original = TestContextSelection(declared)
        val individual = value(actions(original)).actions.single()
        assertEquals("test.run-case", individual.id)
        assertEquals(declared.id, individual.candidates.single().label)
        assertEquals(
            original,
            individual.candidates
                .single()
                .workflow
                ?.test,
        )

        val selected = original.copy(suite = true)
        val suite = value(actions(selected)).actions.single()
        assertEquals("test.run-suite", suite.id)
        assertEquals(declared.suite, suite.candidates.single().label)
        assertEquals(
            selected,
            suite.candidates
                .single()
                .workflow
                ?.test,
        )
        val changed = actions(selected.copy(test = declared.copy(suite = "former-units")))
        assertNull(changed.value)
        assertEquals("actions.test-revision", changed.diagnostics.single().code)
    }

    private fun verifyCaseActions(
        server: TestServer,
        selected: TestContextSelection,
    ) {
        fun context(choice: TestContextSelection): WorkflowReply<ActionContextResult> {
            val workflow = ActionWorkflowSelection(test = choice)
            return await(server.actionContext(ActionContextSelection(ActionContextSubject(workflow = workflow))))
        }

        for (choice in listOf(selected, selected.copy(suite = true))) {
            val available = value(context(choice)).actions.single()
            assertEquals(if (choice.suite) "test.run-suite" else "test.run-case", available.id)
            val offered = available.candidates.single()
            assertEquals(choice, offered.workflow?.test)
        }
        val test = selected.test
        val obsolete = checkNotNull(test.native).copy(catalogueRevision = "earlier-distance-catalogue")
        val former =
            listOf(
                test.copy(native = obsolete),
                test.copy(native = null),
                test.copy(id = "removed-distance-case"),
                test.copy(suite = "former-distance-suite"),
            )
        for (case in former) {
            val rejected = context(selected.copy(test = case))
            assertNull(rejected.value)
            assertEquals("actions.test-revision", rejected.diagnostics.single().code)
        }

        val build = checkNotNull(selected.build)
        val foreignBuild = build.copy(target = build.target.copy(graphFingerprint = "earlier-distance-graph"))
        val foreign = context(selected.copy(build = foreignBuild))
        assertNull(foreign.value)
        assertEquals("actions.test-build", foreign.diagnostics.single().code)
    }

    private fun compileDistanceAssertions(
        server: TestServer,
        target: TargetRef,
    ): ArtefactRef {
        val action = value(await(server.buildActions(target))).single { it.id == "compile" }
        val grant =
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "Compile distance cases")
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                action,
            )
        val output = value(await(server.build(WorkflowRequest(build))))
        return (listOfNotNull(output.primary) + output.produced).distinct().single { it.format == "jvm-class-archive" }
    }

    private fun verifyMatrix(
        server: TestServer,
        editor: Editor,
        request: TestRunRequest,
    ) {
        val token = "distance-cases"
        val first =
            server
                .runTests(
                    WorkflowRequest(request, token),
                ).get(DISTANCE_MATRIX_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val initial = failedSnapshot(first, editor, token)
        assertEquals(request, initial.request)
        assertEquals("passed", initial.cases.single { it.test.id == "correct-distance" }.status)
        val failed = initial.cases.single { it.test.id == "incorrect-distance" }
        val native = checkNotNull(failed.native)
        assertFalse(native.assertions.single().passed)
        assertTrue(native.logs.any { Files.readString(Path.of(it)).contains("actual 2.5 m, expected 25.0 m") })

        val matrix = checkNotNull(native.matrixReceipt)
        val missing = await(server.retainedTests(matrix.copy(target = null)))
        assertNull(missing.value)
        assertEquals("workspace.target", missing.diagnostics.single().code)
        val priorGraph = checkNotNull(matrix.target).copy(graphFingerprint = "earlier-distance-graph")
        val stale = await(server.retainedTests(matrix.copy(target = priorGraph)))
        assertNull(stale.value)
        assertEquals("workspace.target", stale.diagnostics.single().code)
        val retained = value(await(server.retainedTests(matrix))).single { it.test.id == failed.test.id }
        assertEquals(native.cellId, retained.native?.cellId)
        assertEquals(native.choice, retained.native?.choice)
        assertEquals(native.assertions, retained.native?.assertions)
        verifyResultActions(server, failed, retryEligible = true)
        verifyResultActions(server, initial.cases.single { it.test.id == "correct-distance" }, retryEligible = false)
        verifyRetainedCellRejections(server, failed)
        val unapproved = Confirmed(retained, request.grant.copy(trusted = false))
        val deniedRetry = await(server.rerunTest(WorkflowRequest(unapproved)))
        assertNull(deniedRetry.value)
        assertEquals("testing.unapproved", deniedRetry.diagnostics.single().code)

        val retryToken = "distance-retry"
        val retry =
            server
                .rerunTest(WorkflowRequest(Confirmed(retained, request.grant), retryToken))
                .get(DISTANCE_MATRIX_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val repeated = failedSnapshot(retry, editor, retryToken).cases.single()
        assertEquals(failed.test, repeated.test)
        assertEquals(failed.destination, repeated.destination)
        assertEquals(native.cellId, repeated.native?.cellId)
        assertEquals(native.matrixId, repeated.native?.retryOf)
        val before = failed.evidence.single()
        val after = repeated.evidence.single()
        assertNotEquals(before.receiptId, after.receiptId)
        val compared = value(await(server.compareTests(ResultComparison(before, after, "test"))))
        assertEquals(before, compared.before)
        assertEquals(after, compared.after)
        assertTrue("test-cell-elapsed" in compared.differences)
        val detached = await(server.compareTests(ResultComparison(before.copy(target = null), after, "test")))
        assertNull(detached.value)
        assertEquals("workspace.target", detached.diagnostics.single().code)
    }

    private fun verifyRetainedCellRejections(
        server: TestServer,
        result: TestCaseResult,
    ) {
        val cell = checkNotNull(result.native)
        val receipt = checkNotNull(cell.matrixReceipt)
        val invalid =
            listOf(
                cell.copy(matrixReceipt = null) to "actions.test-receipt",
                cell.copy(matrixReceipt = result.evidence.single()) to "testing.matrix",
                cell.copy(matrixReceipt = receipt.copy(target = result.test.target.copy(target = "main"))) to
                    "actions.test-receipt",
                cell.copy(cellId = " ") to "testing.matrix",
                cell.copy(matrixId = "earlier-distance-matrix") to "actions.test-cell",
                cell.copy(selectionRevision = "earlier-distance-selection") to "actions.test-cell",
            )
        for ((stale, diagnostic) in invalid) {
            val workflow = ActionWorkflowSelection(testResult = result.copy(native = stale))
            val input = ActionContextSelection(ActionContextSubject(workflow = workflow))
            val rejected = await(server.actionContext(input))
            assertNull(rejected.value)
            assertEquals(diagnostic, rejected.diagnostics.single().code)
        }
    }

    private fun verifyResultActions(
        server: TestServer,
        result: TestCaseResult,
        retryEligible: Boolean,
    ) {
        val input =
            ActionContextSelection(ActionContextSubject(workflow = ActionWorkflowSelection(testResult = result)))
        val choices = value(await(server.actionContext(input))).actions
        val opened =
            choices
                .single { it.id == "test.results" }
                .candidates
                .single()
                .workflow
                ?.testResult
        assertEquals(result.native?.cellId, opened?.native?.cellId)
        assertEquals(result.status, opened?.status)
        assertEquals(retryEligible, choices.any { it.id == "test.retry" })
    }

    private fun failedSnapshot(
        reply: WorkflowReply<TestRunResult>,
        editor: Editor,
        token: String,
    ): TestRunResult {
        assertEquals(OperationPhase.FAILED, reply.phase)
        assertNull(reply.value)
        val id = checkNotNull(reply.operationId)
        var event: JsonObject
        do {
            event = editor.untilToken(token).value.right as JsonObject
            assertEquals(id, event.get("operationId").asString)
        } while (event.get("stage").asString != "testing.evidence")
        val selected = checkNotNull(event.getAsJsonObject("snapshot"))
        return wire.fromJson(selected, TestRunResult::class.java)
    }

    private fun <T> await(reply: CompletableFuture<T>): T =
        reply.get(DISTANCE_RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
}

private const val DISTANCE_RESPONSE_TIMEOUT_SECONDS = 120L
private const val DISTANCE_WORKFLOW_TIMEOUT_SECONDS = 240L
private const val DISTANCE_MATRIX_TIMEOUT_SECONDS = 420L
private const val DISTANCE_MATRIX_WORKFLOW_TIMEOUT_SECONDS = 900L
