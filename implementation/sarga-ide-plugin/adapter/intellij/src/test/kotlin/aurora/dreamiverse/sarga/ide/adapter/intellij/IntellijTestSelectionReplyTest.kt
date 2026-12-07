package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestAssertion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoiceBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.URI
import javax.swing.JButton

internal class IntellijTestSelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijTesting>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val test = TestCaseRef("courseGeometry", "geometry", target, emptyList(), null, ":course:test")
    private val native = test.copy(id = "nativeEntry", gradleTask = null, roles = listOf("client"))
    private val desktop =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered"),
        )
    private val matrix = ref("course-matrix", "sarga-test-matrix", "course-matrix-r9")
    private val old = ref("old-course-matrix", "sarga-test-matrix", "course-matrix-r8")
    private val nativeJson = ref("course-evidence.json", "runtime-test-output", "course-evidence-r9")
    private val cell = TestCaseResult(test, null, desktop, "failed", null, emptyList(), listOf(matrix))
    private val unavailable = Diagnostic("CATALOGUE_RACE", "error", "Discover the current suite.", null, null, null)

    fun testTestDispatchRequiresExactCaseSuiteAndBuildSelectionsBeforeCallingTheProvider() {
        val missing = IntellijContextTestSelection(test)
        val demands =
            listOf(
                "test.run-case" to choice(),
                "test.run-suite" to choice(),
                "test.run-case" to choice(selection = missing.copy(suite = true)),
                "test.run-suite" to choice(selection = missing),
                "test.run-case" to
                    choice(
                        selection =
                            missing.copy(
                                build = TestBuildSelection(target.copy(target = "server"), nativeJson),
                            ),
                    ),
                "test.run-suite" to
                    choice(
                        selection =
                            missing.copy(
                                suite = true,
                                build = TestBuildSelection(target.copy(module = ":tools"), nativeJson),
                            ),
                    ),
            )
        val expected =
            listOf(
                "Select the exact test case or suite.",
                "Select the exact test case or suite.",
                "The selected test scope changed.",
                "The selected test scope changed.",
                "The test build belongs to a different target.",
                "The test build belongs to a different target.",
            )
        for ((request, selection) in demands.zip(expected)) {
            assertEquals(selection, failure(request.first, request.second))
        }
    }

    fun testContextualCaseRejectsEveryStaleOrAmbiguousCatalogueBeforeOpeningApproval() {
        val variations =
            listOf(
                emptyList(),
                listOf(test.copy(id = "other")),
                listOf(test.copy(suite = "collision")),
                listOf(test.copy(target = target.copy(module = ":other"))),
                listOf(test.copy(target = target.copy(target = "server"))),
                listOf(test.copy(target = target.copy(graphFingerprint = "graph-r10"))),
                listOf(test, test),
            )
        for (offered in variations) {
            cases(offered)
            assertEquals(
                offered.toString(),
                "The selected test catalogue changed. Discover its tests again.",
                failure("test.run-case", choice(selection = IntellijContextTestSelection(test))),
            )
        }
    }

    fun testSuiteReviewHandlesTheExactOwnedDeclaredCasesAndExcludesOtherTargetsAndSuites() =
        withEvidenceWindow {
            val expanded =
                listOf(
                    test.copy(id = "meshIntegrity"),
                    test.copy(id = "surfaceNormal"),
                )
            val foreign =
                listOf(
                    test.copy(id = "notThisSuite", suite = "lighting"),
                    test.copy(id = "wrongModule", target = target.copy(module = ":other")),
                    test.copy(id = "wrongTarget", target = target.copy(target = "server")),
                )
            cases(listOf(test) + expanded + foreign)
            val seen = mutableListOf<String>()
            withReview({ note ->
                seen += note
                Messages.NO
            }) {
                interact {
                    controls.contextual(
                        "test.run-suite",
                        choice(selection = IntellijContextTestSelection(test, suite = true)),
                    )
                }
            }
            assertEquals(
                (listOf(test) + expanded).map { "Run this Sarga test?\ngeometry · ${it.id}" },
                seen,
            )
        }

    fun testSuiteReportsAProviderProblemForOneCaseAndStillReviewsTheOtherCase() =
        withEvidenceWindow { window ->
            cases(listOf(test, native, test.copy(id = "meshIntegrity")))
            nativeReply("artefacts", Page<ArtefactView>(emptyList(), null, "results-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            val reviewed = mutableListOf<String>()
            withReview({ note ->
                reviewed += note
                Messages.NO
            }) {
                interact {
                    controls.contextual(
                        "test.run-suite",
                        choice(selection = IntellijContextTestSelection(test, suite = true)),
                    )
                }
            }
            assertEquals(listOf("courseGeometry", "meshIntegrity"), reviewed.map { it.substringAfterLast(" · ") })
            assertTrue(
                evidenceText(
                    window,
                    "Sarga Test Suite · geometry",
                ).contains("nativeEntry · Sarga reported no current build receipt eligible for this test."),
            )
        }

    fun testNativeTestCatalogueNeverSubstitutesAnotherBuildOrFillsInMissingCells() {
        val selected = IntellijContextTestSelection(native, TestBuildSelection(target, nativeJson))
        val cases =
            listOf(
                listOf(native.copy(id = "another")) to "The selected test catalogue changed. Discover its tests again.",
                listOf(native, native.copy(source = null)) to
                    "The selected test catalogue changed. Discover its tests again.",
                listOf(native) to "The selected build does not declare this test case.",
            )
        for ((offered, expected) in cases) {
            nativeReply("testsForBuild", offered) {
                assertEquals(TestBuildSelection(target, nativeJson), decode<TestBuildSelection>(it))
            }
            assertEquals(expected, failure("test.run-case", choice(selection = selected)))
        }
    }

    fun testTestComparisonKeepsOnlyCurrentPeersForTheExactReceiptOwner() {
        val peers =
            listOf(
                row(matrix),
                row(matrix.copy(identity = "changed-same-receipt")),
                row(old.copy(target = target.copy(module = ":other"))),
                row(old.copy(target = target.copy(target = "server"))),
                row(old).copy(metadata = mapOf("availability" to "stale")),
            )
        nativeReply("artefacts", Page(peers, null, "results-r9")) {
            assertEquals(ArtefactQuery(target, matrix.format, null, null), decode<ArtefactQuery>(it))
        }
        assertEquals(
            "No other saved Sarga test result is available for this target and format.",
            failure("test.compare", choice(result = cell)),
        )
    }

    fun testUnreceiptedComparisonUsesTheExactUriAndAllowsCancellingAStandalonePeer() {
        val before = matrix.copy(receiptId = null)
        val candidate = old.copy(receiptId = null)
        nativeReply(
            "artefacts",
            Page(
                listOf(row(before), row(before.copy(identity = "changed-same-uri")), row(candidate)),
                null,
                "results-r9",
            ),
        ) {
            assertEquals(ArtefactQuery(target, matrix.format, null, null), decode<ArtefactQuery>(it))
        }
        select("Compare Sarga Test Results", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("${candidate.identity} · ${candidate.uri}"), labels)
            labels.single()
        }
        interact { controls.contextual("test.compare", choice(result = cell.copy(evidence = listOf(before)))) }
    }

    fun testRetryStopsCompletedSuccessfulAndInfrastructureFailedCellsBeforeReview() {
        for (status in listOf("passed", "error", "running", "completed", "unknown", "timeout")) {
            assertEquals(
                status,
                "Select a failed or interrupted Sarga test cell.",
                failure("test.retry", choice(result = cell.copy(status = status))),
            )
        }
    }

    fun testNoSavedTestCellEvidenceOrOwnerCanBeInferredFromTheCurrentProject() {
        assertEquals(
            "This cell has no saved result to compare.",
            failure("test.compare", choice(result = cell.copy(evidence = emptyList()))),
        )
        assertEquals(
            "The saved test result does not identify a target.",
            failure("test.compare", choice(result = cell.copy(evidence = listOf(matrix.copy(target = null))))),
        )
        assertEquals(
            unavailable.description(),
            failure("test.retry", choice(result = cell).copy(diagnostic = unavailable)),
        )
    }

    fun testNativeTestChoicesKeepTheExactRoleToolchainAndAdmittedDestination() {
        val android = desktop.copy(id = "tablet-emulator", platform = "android", kind = "emulator")
        val run = nativeChoice(android)
        val blocked = nativeChoice(desktop).copy(availability = "blocked", prerequisites = listOf(unavailable))
        val disabled = nativeChoice(desktop).copy(availability = "disabled")
        val declared = native.copy(native = nativeTest(listOf(run, blocked, disabled), listOf(desktop, android)))
        select("Review Sarga Test Cell") { labels ->
            assertEquals(listOf("sdk-toolchain · logs · client · tablet-emulator · arm64"), labels)
            labels.single()
        }
        val selection = interact { IntellijTestSelection(requests).prepare(declared, nativeJson) }
        assertEquals(IntellijReviewedTest(declared, nativeJson, listOf(android), run), selection)
    }

    fun testNativeTestWithoutQualifiedExecutionCellReturnsItsPrerequisiteOrMissingChoice() {
        val current = nativeChoice(desktop)
        val variations =
            listOf(
                emptyList<NativeTestChoice>() to "Sarga reported no qualified cell for this test and build.",
                listOf(current.copy(availability = "disabled")) to
                    "Sarga reported no qualified cell for this test and build.",
                listOf(current.copy(availability = "blocked", prerequisites = listOf(unavailable))) to
                    unavailable.message,
                listOf(current.copy(prerequisites = listOf(unavailable))) to unavailable.message,
            )
        for ((reported, note) in variations) {
            val selection = native.copy(native = nativeTest(reported, listOf(desktop)))
            val problem =
                interact {
                    runCatching { IntellijTestSelection(requests).prepare(selection, nativeJson) }.exceptionOrNull()
                }
            assertEquals(note, problem?.message)
        }
    }

    fun testNativeTestCanCancelTheAdmittedCellWithoutSubstitutingADefaultDestination() {
        val offered = native.copy(native = nativeTest(listOf(nativeChoice(desktop)), listOf(desktop)))
        select("Review Sarga Test Cell", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
        assertNull(interact { IntellijTestSelection(requests).prepare(offered, nativeJson) })
    }

    fun testProjectTestBuildDiscoveryHonorsEligibleReceiptIdsAndRechecksTheNativeCase() {
        val expected = native.copy(native = nativeTest(listOf(nativeChoice(desktop)), listOf(desktop)))
        val alternatives =
            listOf(
                row(nativeJson),
                row(nativeJson.copy(receiptId = "unrelated", identity = "unrelated")),
                row(nativeJson.copy(receiptId = null, identity = "discarded")),
                row(nativeJson.copy(receiptId = "stale", identity = "stale")).copy(
                    metadata =
                        mapOf("availability" to "stale"),
                ),
            )
        nativeReply("artefacts", Page(alternatives, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
        select("Sarga Test Build") { labels ->
            assertEquals(listOf("${nativeJson.receiptId} · ${nativeJson.identity}"), labels)
            labels.single()
        }
        nativeReply("testsForBuild", listOf(expected.copy(id = "unrelatedCase"), expected)) {
            assertEquals(TestBuildSelection(target, nativeJson), decode<TestBuildSelection>(it))
        }
        select("Review Sarga Test Cell") { it.single() }
        assertEquals(
            IntellijReviewedTest(expected, nativeJson, listOf(desktop), nativeChoice(desktop)),
            interact { IntellijTestSelection(requests).prepare(expected, null) },
        )
    }

    fun testLegacyTestCanReviewOnlyCurrentJvmArchivesAndLocalDeckReceipts() {
        val jvm = ref("course-tests.jar", "jvm-class-archive", "course-jvm-r9")
        val stale = nativeJson.copy(identity = "superseded-deck", receiptId = "superseded-deck")
        val receiptless = nativeJson.copy(identity = "preview-without-receipt", receiptId = null)
        val remote =
            ref("unrelated-plan", "unreal.game.archive", "unused")
                .copy(uri = URI.create("urn:sarga:archive"))
        val inventory =
            listOf(
                row(jvm),
                row(nativeJson),
                row(stale).copy(metadata = mapOf("availability" to "stale")),
                row(receiptless),
                row(remote),
            )
        nativeReply("artefacts", Page(inventory, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
        select("Sarga Test Build", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(
                listOf("${jvm.receiptId} · ${jvm.identity}", "${nativeJson.receiptId} · ${nativeJson.identity}"),
                labels,
            )
            labels.last()
        }

        assertNull(interact { IntellijTestSelection(requests).prepare(native, null) })
    }

    fun testWhenBuildCatalogueDropsTheCaseOrReportsDuplicatesTheAdapterStopsBeforeReview() {
        val expected = native.copy(native = nativeTest(listOf(nativeChoice(desktop)), listOf(desktop)))
        val combinations =
            listOf(
                emptyList(),
                listOf(expected.copy(id = "renamedCase")),
                listOf(expected.copy(suite = "different-suite")),
                listOf(expected.copy(native = null)),
                listOf(expected, expected.copy(source = null)),
            )
        for (offered in combinations) {
            nativeReply("artefacts", Page(listOf(row(nativeJson)), null, "saved-r9"))
            select("Sarga Test Build") { it.single() }
            nativeReply("testsForBuild", offered) {
                assertEquals(TestBuildSelection(target, nativeJson), decode<TestBuildSelection>(it))
            }
            val result =
                interact {
                    runCatching { IntellijTestSelection(requests).prepare(expected, null) }.exceptionOrNull()
                }
            assertEquals("The selected build does not declare this test case.", result?.message)
        }
    }

    fun testExplicitSavedBuildChoiceCannotBeReusedWithAnotherNativeCatalogueRevision() {
        val pinned = native.copy(native = nativeTest(listOf(nativeChoice(desktop)), listOf(desktop)))
        val stale = pinned.copy(native = pinned.native?.copy(catalogueRevision = "tests-r10"))
        val selected = IntellijContextTestSelection(pinned, TestBuildSelection(target, nativeJson))
        nativeReply("testsForBuild", listOf(stale)) {
            assertEquals(TestBuildSelection(target, nativeJson), decode<TestBuildSelection>(it))
        }
        assertEquals(
            "The selected test catalogue changed. Discover its tests again.",
            failure("test.run-case", choice(selection = selected)),
        )
    }

    fun testSelectedTestResultShowsItsExactRoleBuildAssertionsLogAndEvidence() =
        withEvidenceWindow { window ->
            val log = workspace.root.resolve("reports/Beacon.log")
            val unretained = nativeJson.copy(receiptId = null)
            val tested =
                cell.copy(
                    test = native,
                    build = nativeJson,
                    duration = java.time.Duration.ofMillis(380),
                    diagnostics = listOf(unavailable),
                    evidence = listOf(matrix, unretained),
                    native =
                        retainedCell().copy(
                            assertions =
                                listOf(
                                    NativeTestAssertion("world-ready", true, null),
                                    NativeTestAssertion("gate-open", false, "Gate remained closed."),
                                ),
                            logs = listOf(log),
                        ),
                )
            interact { controls.contextual("test.results", choice(result = tested)) }
            assertEquals(
                listOf(
                    "${native.suite} · ${native.id} · ${desktop.id} · client · failed",
                    "Cell · beacon-cell · cells-r9",
                    "Matrix · ${matrix.receiptId} · ${matrix.identity}",
                    "Passed · world-ready · ",
                    "Failed · gate-open · Gate remained closed.",
                    "Log · $log",
                    "Duration · PT0.38S",
                    "Build · ${nativeJson.receiptId} · ${nativeJson.identity}",
                    unavailable.description(),
                    "${matrix.format} · ${matrix.receiptId} · ${matrix.uri}",
                    "${unretained.format} · ${unretained.identity} · ${unretained.uri}",
                ),
                evidenceText(window, "Sarga Test Result").lines(),
            )
        }

    fun testUnretainedTestResultHasOnlyItsActualOutcomeAndNeverSubstitutesAMatrix() =
        withEvidenceWindow { window ->
            val timeline = cell.copy(status = "not-run", evidence = emptyList())
            interact { controls.contextual("test.results", choice(result = timeline)) }
            assertEquals(
                "${test.suite} · ${test.id} · ${desktop.id} · not-run",
                evidenceText(window, "Sarga Test Result"),
            )
        }

    fun testMissingOrAmbiguousRetryRouteCannotSubstituteAnotherCell() {
        val retained = cell.copy(test = native, native = retainedCell())
        val retry = IntellijContextualAction("test.retry", "Retry", listOf(choice(result = retained)), null)
        for (actions in listOf(
            emptyList(),
            listOf(retry, retry.copy(label = "Duplicate retry")),
            listOf(retry.copy(candidates = emptyList())),
            listOf(retry.copy(candidates = retry.candidates + choice(result = retained.copy(status = "cancelled")))),
        )) {
            reopening(listOf(retained))
            select("Retry Sarga Test Cell") { options ->
                assertEquals(listOf("${native.id} · ${desktop.id} · client"), options)
                options.single()
            }
            retryActions(retained, actions)
            assertEquals(
                "Sarga no longer offers a retry for the selected test cell.",
                interact { runCatching { controls.retry(null) }.exceptionOrNull()?.message },
            )
        }
    }

    fun testReopenAndRetryOnlyOffersFailedOrInterruptedCellsAndUsesTheCurrentSdkDiagnostic() {
        val retained = cell.copy(test = native, native = retainedCell())
        val passed = retained.copy(status = "passed")
        val error = retained.copy(status = "error")
        val cancelled = retained.copy(test = native.copy(id = "interrupted"), status = "cancelled")
        reopening(listOf(passed, error, retained, cancelled))
        select("Retry Sarga Test Cell") { options ->
            assertEquals(
                listOf("${native.id} · ${desktop.id} · client", "interrupted · ${desktop.id} · client"),
                options,
            )
            options.last()
        }
        val retry = IntellijContextualAction("test.retry", "Retry", emptyList(), unavailable)
        retryActions(cancelled, listOf(retry))
        assertEquals(
            unavailable.description(),
            interact { runCatching { controls.retry(null) }.exceptionOrNull()?.message },
        )
    }

    fun testNoRetainedTestMatrixAndAnAllPassedMatrixReportDifferentRecoverySteps() {
        reopenedProject()
        nativeReply("artefacts", Page(listOf(row(matrix.copy(receiptId = null))), null, "saved-r9"))
        assertEquals(
            "No retained test matrix is available for this target.",
            interact { runCatching { controls.retry(null) }.exceptionOrNull()?.message },
        )
        reopening(listOf(cell.copy(status = "passed"), cell.copy(status = "error")))
        assertEquals(
            "This matrix has no retryable failed or interrupted cells.",
            interact { runCatching { controls.retry(null) }.exceptionOrNull()?.message },
        )
    }

    fun testCancellingEitherRetainedRetryPickerDoesNotResolveOrStartARetry() {
        reopenedProject()
        nativeReply("artefacts", Page(listOf(row(matrix)), null, "saved-r9"))
        select("Saved Sarga Test Matrix", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
        interact { controls.retry(null) }
        reopening(listOf(cell))
        select("Retry Sarga Test Cell", exit = DialogWrapper.CANCEL_EXIT_CODE) { options ->
            assertEquals(listOf("${test.id} · ${desktop.id}"), options)
            options.single()
        }
        interact { controls.retry(null) }
    }

    fun testDeclinedRetryDisplaysTheExactRetainedCellAndKeepsTheOriginalReceipt() {
        val retained = cell.copy(test = native, build = nativeJson, native = retainedCell())
        reopening(listOf(retained, retained.copy(status = "passed")))
        select("Retry Sarga Test Cell") { it.single() }
        retryActions(
            retained,
            listOf(IntellijContextualAction("test.retry", "Retry", listOf(choice(result = retained)), null)),
        )
        withReview({ note ->
            assertTrue(note.startsWith("Retry this Sarga test cell?"))
            for (field in listOf(
                native.id,
                desktop.id,
                "client",
                "beacon-cell",
                "cells-r9",
                "sdk-toolchain",
                "Matrix · ${matrix.receiptId} · ${matrix.identity}",
                nativeJson.identity,
            )) {
                assertTrue("Missing reviewed field $field", field in note.lines())
            }
            Messages.NO
        }) { interact { controls.retry(null) } }
    }

    fun testSavedMatrixCellActionsOpenOnlyTheSelectedNativeRoleAndSkipUnrelatedRoutes() =
        withEvidenceWindow { window ->
            val selected = cell.copy(test = native, native = retainedCell())
            val earlier = selected.copy(test = native.copy(id = "prior"), status = "passed")
            nativeReply("retainedTests", listOf(earlier, selected)) { assertEquals(matrix, decode<ArtefactRef>(it)) }
            interact { controls.matrix(matrix) }
            val facts = evidenceText(window, "Sarga Test Matrix")
            assertTrue(facts.contains("${matrix.receiptId} · ${matrix.identity}"))
            select("Saved Sarga Test Cells") { labels ->
                assertEquals(2, labels.size)
                labels.single { "nativeEntry" in it && it.endsWith("failed") }
            }
            val actions =
                listOf(
                    IntellijContextualAction("game.run", "Run Game", listOf(choice(result = selected)), null),
                    IntellijContextualAction("test.retry", "Retry", listOf(choice(result = selected)), unavailable),
                    IntellijContextualAction("test.results", "Open Result", listOf(choice(result = selected)), null),
                )
            retryActions(selected, actions)
            select("Actions for ${native.id}") { labels ->
                assertEquals(listOf("Retry · ${unavailable.description()}", "Open Result"), labels)
                labels.last()
            }
            matrixButton(window).doClick(0)
            awaitDisplay(window, "Sarga Test Result")
            assertTrue(evidenceText(window, "Sarga Test Result").contains("Cell · beacon-cell · cells-r9"))
        }

    fun testIncompleteSavedMatrixRetainsReceiptDetailsAndTheReadOnlySdkDiagnostic() =
        withEvidenceWindow { window ->
            nativeReject("retainedTests", unavailable) { assertEquals(matrix, decode<ArtefactRef>(it)) }
            interact { controls.matrix(matrix) }
            val shown = evidenceText(window, "Sarga Test Matrix")
            assertTrue(shown.contains(checkNotNull(matrix.receiptId)))
            assertTrue(shown.contains(unavailable.description()))
            val content = checkNotNull(window.contentManager.selectedContent).component
            assertEquals(
                listOf("Compare Saved Matrices"),
                UIUtil.findComponentsOfType(content, JButton::class.java).map(JButton::getText),
            )
        }

    fun testMatrixWithoutAVerifiedReceiptCannotResolveAnyTestCell() =
        withEvidenceWindow { window ->
            val previous = window.contentManager.selectedContent
            val error = interact { runCatching { controls.matrix(matrix.copy(receiptId = null)) }.exceptionOrNull() }
            assertEquals("Select the exact saved test matrix.", error?.message)
            assertSame(previous, window.contentManager.selectedContent)
        }

    fun testOlderCellWithoutAssertionsOrLogsKeepsTheExactNativeRoleAndTraceIdentity() =
        withEvidenceWindow { window ->
            val earlier =
                wireJson
                    .toJsonTree(cell.copy(test = native, native = retainedCell().copy(matrixReceipt = null)))
                    .asJsonObject
                    .apply {
                        getAsJsonObject("native").remove("assertions")
                        getAsJsonObject("native").remove("logs")
                    }
            interact { controls.contextual("test.results", choice(result = decode<TestCaseResult>(earlier))) }
            val text = evidenceText(window, "Sarga Test Result")
            assertTrue(text.contains("Cell · beacon-cell · cells-r9"))
            assertTrue(text.contains("client · failed"))
            assertFalse(text.contains("Matrix ·"))
            assertFalse(text.contains("Log ·"))
        }

    fun testRetainedCellActionsRequireTheirExactCurrentCellBeforeAnySdkOperation() =
        withEvidenceWindow { window ->
            val previous = window.contentManager.selectedContent
            val base = choice()
            for (action in listOf("test.results", "test.compare", "test.retry")) {
                for (selection in listOf(base, base.copy(workflow = null))) {
                    val error = interact { runCatching { controls.contextual(action, selection) }.exceptionOrNull() }
                    assertTrue("$action should require an exact selected cell", error is IllegalStateException)
                    assertSame(previous, window.contentManager.selectedContent)
                }
            }
        }

    fun testContextualSuiteCannotScanAnotherTargetWhenItsReviewedScopeIsMissing() {
        val base = choice().copy(workflow = null)
        for (action in listOf("test.run-case", "test.run-suite")) {
            assertEquals("Select the exact test case or suite.", failure(action, base))
        }
        assertEquals("Select the exact Sarga test target.", failure("test.run", base.copy(target = null)))
    }

    fun testSavedMatrixCellSelectionCanCancelBeforeResolvingAnyAction() =
        withEvidenceWindow { window ->
            val selected = cell.copy(test = native, native = retainedCell())
            nativeReply("retainedTests", listOf(selected)) { assertEquals(matrix, decode<ArtefactRef>(it)) }
            interact { controls.matrix(matrix) }
            val dismissed = CompletableDeferred<Unit>()
            select("Saved Sarga Test Cells", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.single().contains(selected.test.id))
                dismissed.complete(Unit)
                labels.single()
            }
            matrixButton(window).doClick(0)
            interact { dismissed.await() }
            assertTrue(evidenceText(window, "Sarga Test Matrix").contains(checkNotNull(matrix.receiptId)))
        }

    fun testSavedMatrixActionShowsTheCurrentActionDiagnosticBeforeTheCandidateDiagnostic() =
        withEvidenceWindow { window ->
            val selected = cell.copy(test = native, native = retainedCell())
            val replaced = unavailable.copy(code = "CELL_CHANGED", message = "Reopen the current retained cell.")
            nativeReply("retainedTests", listOf(selected)) { assertEquals(matrix, decode<ArtefactRef>(it)) }
            interact { controls.matrix(matrix) }
            for ((actionIssue, candidateIssue) in listOf(
                unavailable to replaced,
                unavailable to null,
                null to replaced,
            )) {
                select("Saved Sarga Test Cells") { it.single() }
                retryActions(
                    selected,
                    listOf(
                        IntellijContextualAction(
                            "test.retry",
                            "Retry",
                            listOf(choice(result = selected).copy(diagnostic = candidateIssue)),
                            actionIssue,
                        ),
                    ),
                )
                val expected = checkNotNull(actionIssue ?: candidateIssue).description()
                select("Actions for ${native.id}") { labels ->
                    assertEquals(listOf("Retry · $expected"), labels)
                    labels.single()
                }
                val reported = CompletableDeferred<String>()
                withReview({ note ->
                    reported.complete(note)
                    Messages.OK
                }) {
                    matrixButton(window).doClick(0)
                    assertEquals(expected, interact { reported.await() })
                }
                assertEquals("Sarga Test Matrix", window.contentManager.selectedContent?.displayName)
            }
        }

    fun testSavedMatrixCanDismissItsExactAdmittedActionBeforeRetryOrResultReview() =
        withEvidenceWindow { window ->
            val selected = cell.copy(test = native, native = retainedCell())
            nativeReply("retainedTests", listOf(selected))
            interact { controls.matrix(matrix) }
            select("Saved Sarga Test Cells") { it.single() }
            retryActions(
                selected,
                listOf(IntellijContextualAction("test.retry", "Retry", listOf(choice(result = selected)), null)),
            )
            val dismissed = CompletableDeferred<Unit>()
            select("Actions for ${native.id}", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Retry"), labels)
                dismissed.complete(Unit)
                labels.single()
            }
            matrixButton(window).doClick(0)
            interact { dismissed.await() }
            assertEquals("Sarga Test Matrix", window.contentManager.selectedContent?.displayName)
        }

    fun testRetainedMatrixCancelledByTheSdkLeavesTheExistingToolWindowAlone() =
        withEvidenceWindow { window ->
            val before = window.contentManager.selectedContent
            nativeExchange("retainedTests") {
                assertEquals(matrix, decode<ArtefactRef>(it))
                java.util.concurrent.CompletableFuture.completedFuture(
                    reply(
                        null,
                        phase = aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase.CANCELLED,
                    ),
                )
            }
            val cancelled = interact { runCatching { controls.matrix(matrix) }.exceptionOrNull() }
            assertTrue(cancelled is kotlinx.coroutines.CancellationException)
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testSuiteReportsAnUnavailableCaseAndStillReviewsTheNextPublishedCase() =
        withEvidenceWindow { window ->
            val blocked = test.copy(id = "beaconBlocked", gradleTask = null, roles = listOf("client"))
            val runnable = test.copy(id = "beaconSmoke")
            val unrelated = test.copy(id = "otherSuite", suite = "integration")
            cases(listOf(blocked, unrelated, runnable))
            nativeReply("artefacts", Page(emptyList<ArtefactView>(), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            val questions = mutableListOf<String>()
            withReview({ note ->
                questions.add(note)
                Messages.NO
            }) {
                interact {
                    val reviewed = IntellijContextTestSelection(runnable, suite = true)
                    controls.contextual("test.run-suite", choice(selection = reviewed))
                }
            }
            val failures = evidenceText(window, "Sarga Test Suite · ${test.suite}")
            assertTrue(failures.contains(blocked.id))
            assertFalse(failures.contains(unrelated.id))
            assertEquals(1, questions.size)
            assertTrue(questions.single().contains(runnable.id))
        }

    fun testRetainedEvidenceWithoutReceiptOrDurationKeepsTheExactAssertionAndArtifactIdentity() =
        withEvidenceWindow { window ->
            val direct = nativeJson.copy(receiptId = null)
            val assertion =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestAssertion(
                    "beacon-placed",
                    true,
                    null,
                )
            val selected =
                cell.copy(
                    native = retainedCell().copy(matrixReceipt = null, assertions = listOf(assertion)),
                    duration = null,
                    evidence = listOf(direct),
                )
            interact { controls.contextual("test.results", choice(result = selected)) }
            val text = evidenceText(window, "Sarga Test Result")
            assertTrue(text.contains("Passed · beacon-placed"))
            assertTrue(text.contains("${direct.format} · ${direct.identity} · ${direct.uri}"))
            assertFalse(text.contains("Duration"))
            assertFalse(text.contains("Matrix ·"))
        }

    fun testMalformedComparisonDoesNotInferACellFromTestHistory() =
        withEvidenceWindow { window ->
            val before = window.contentManager.selectedContent
            val problem = failure("test.compare", choice(result = cell.copy(evidence = emptyList())))
            assertEquals("This cell has no saved result to compare.", problem)
            assertSame(before, window.contentManager.selectedContent)
        }

    private fun matrixButton(window: ToolWindow): JButton =
        UIUtil
            .findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JButton::class.java)
            .single { it.text == "Test Cell Actions" }

    private fun awaitDisplay(
        window: ToolWindow,
        title: String,
    ) {
        interact(10_000) {
            withTimeout(8_000) {
                while (withContext(Dispatchers.EDT) { window.contentManager.selectedContent?.displayName } !=
                    title
                ) {
                    delay(15)
                }
            }
        }
    }

    private fun reopenedProject() {
        val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
        val model = TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), capabilities)
        val snapshot = ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList())
        nativeRead("openProject", snapshot) {
            val root =
                java.nio.file.Path
                    .of(checkNotNull(project.basePath))
                    .toUri()
            assertEquals(OpenProject(root), decode<OpenProject>(it))
        }
    }

    private fun reopening(cells: List<TestCaseResult>) {
        reopenedProject()
        nativeReply("artefacts", Page(listOf(row(matrix)), null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, "sarga-test-matrix", null, null), decode<ArtefactQuery>(it))
        }
        select("Saved Sarga Test Matrix") { options ->
            assertEquals(listOf("${matrix.receiptId} · ${matrix.uri}"), options)
            options.single()
        }
        nativeReply("retainedTests", cells) { assertEquals(matrix, decode<ArtefactRef>(it)) }
    }

    private fun retryActions(
        selected: TestCaseResult,
        routes: List<IntellijContextualAction>,
    ) {
        val scope = IntellijActionScope(workspace, null, null, target.module, target)
        nativeReply("actionContext", IntellijActionContext(scope, routes)) {
            val choice = IntellijWorkflowSelection(testResult = selected)
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(workflow = choice), workspace),
                decode<IntellijActionSelection>(it),
            )
        }
    }

    private fun retainedCell() =
        NativeTestCell(
            "arrival-matrix",
            "beacon-cell",
            "cells-r9",
            "client",
            "logs",
            null,
            emptyList(),
            emptyList(),
            matrixReceipt = matrix,
            choice = nativeChoice(desktop),
        )

    private fun nativeChoice(destination: RunDestination): NativeTestChoice =
        NativeTestChoice(
            "cell-${destination.id}",
            native.suite,
            native.id,
            "sdk-toolchain",
            "tool-r9",
            listOf("client"),
            destination.id,
            destination.kind,
            "logs",
            destination.platform,
            destination.architecture,
            NativeTestChoiceBuild(nativeJson.format, nativeJson.receiptId, nativeJson.identity),
            "supported",
            emptyList(),
        )

    private fun nativeTest(
        choices: List<NativeTestChoice>,
        destinations: List<RunDestination>,
    ): NativeTestCase =
        NativeTestCase(
            "tests-r9",
            listOf("logs"),
            destinations.map(RunDestination::id),
            listOf(checkNotNull(nativeJson.receiptId)),
            cellChoices = choices,
            destinations = destinations,
        )

    private fun cases(offered: List<TestCaseRef>) {
        nativeReply("tests", offered) { assertEquals(target, decode<TargetRef>(it)) }
    }

    private fun choice(
        selection: IntellijContextTestSelection? = null,
        result: TestCaseResult? = null,
    ): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course test",
            target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            IntellijWorkflowChoice(
                null,
                null,
                null,
                null,
                selection,
                result,
                null,
                null,
                null,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                null,
                null,
            ),
            null,
        )

    private fun failure(
        action: String,
        selection: IntellijActionCandidate,
    ): String? =
        withReview({ note -> error("Unexpected review: $note") }) {
            interact { runCatching { controls.contextual(action, selection) }.exceptionOrNull()?.message }
        }

    private fun ref(
        path: String,
        format: String,
        id: String,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve(path), format, "digest-$id", target, null, null, id)

    private fun row(ref: ArtefactRef) =
        ArtefactView(ref, mapOf("availability" to "current"), emptyList(), emptyList(), null, false, emptyList())
}
