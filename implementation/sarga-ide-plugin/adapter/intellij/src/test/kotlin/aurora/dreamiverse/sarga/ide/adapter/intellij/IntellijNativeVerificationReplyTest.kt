package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBaseBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBuildIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryContentEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackageManifest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoiceBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ResultComparison
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestBuildSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestRunResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.testframework.sm.runner.ui.SMTRunnerConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.util.concurrent.CompletableFuture

internal class IntellijNativeVerificationReplyTest : IntellijNativeReplyTestCase() {
    private val testing get() = project.service<IntellijTesting>()
    private val delivery get() = project.service<IntellijDelivery>()
    private val workspace = WorkspaceRef("course", URI("file:///retained-course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val capabilities = CapabilitySet(setOf("submit"), emptyMap(), "registered")
    private val desktop = RunDestination("desktop-packaged", "macos", "desktop", "15.0", "arm64", capabilities)
    private val build = ref("course-package", "unreal.game.archive")
    private val matrix = ref("matrix-r9", "sarga-test-matrix")
    private val choice =
        NativeTestChoice(
            "beacon-client-mac",
            "Smoke",
            "BeaconVisible",
            "unreal",
            "tool-r9",
            listOf("client"),
            desktop.id,
            desktop.kind,
            "assertions",
            desktop.platform,
            desktop.architecture,
            NativeTestChoiceBuild(build.format, build.receiptId, build.identity),
            "supported",
            emptyList(),
        )
    private val test =
        TestCaseRef(
            "BeaconVisible",
            "Smoke",
            target,
            listOf("client"),
            null,
            native =
                NativeTestCase(
                    "catalogue-r9",
                    listOf("assertions"),
                    listOf(desktop.id),
                    listOf(checkNotNull(build.receiptId)),
                    cellChoices = listOf(choice),
                    destinations = listOf(desktop),
                ),
        )
    private val cell = TestCaseResult(test, null, desktop, "failed", null, emptyList(), listOf(matrix), build = build)
    private val channel =
        DeliveryChannel(
            "private-archive",
            "local",
            "Private archive",
            target,
            capabilities,
            setOf(build.format),
            workspace.root.resolve("private-export/"),
            listOf("export"),
            variantId = "desktop-dev",
            requirementsRevision = "req-9",
        )
    private val deliver = DeliveryRequest(target, channel.id, listOf(build), "export")
    private val manifest =
        DeliveryPackageManifest(
            1,
            "patch-manifest",
            "patch-sha",
            "patch",
            ":course",
            DeliveryBuildIdentity("course-client", "build-9", "1.2.1"),
            DeliveryBaseBuild("base-receipt", DeliveryBuildIdentity("course-client", "build-8", "1.2.0")),
            listOf(
                DeliveryContentEntry("core", "chunk-core", "core-sha", 384, emptyList()),
                DeliveryContentEntry("beacon", "chunk-beacon", "beacon-sha", 2048, listOf("core")),
            ),
            "base-sha",
        )
    private val plan =
        DeliveryPlan(
            deliver,
            channel,
            "plan-9",
            emptyList(),
            "approval-9",
            NativeDeliveryPlan(
                "plan-9",
                "export",
                "desktop-dev",
                listOf(DeliveryPackage(checkNotNull(build.receiptId), build.identity, build.format, "Course.app")),
                listOf(manifest),
            ),
        )

    fun testApprovedNativeCellSendsTheReviewedToolchainRoleDestinationAndEvidenceMode() {
        val console = consoles()
        selectTest()
        nativeReply("runTests", result("passed")) { body ->
            val reviewed = decode<WorkflowInput<TestRunRequest>>(body).input
            assertTestSelection(reviewed)
        }
        withReview({ prompt ->
            assertTrue(prompt.contains("unreal · tool-r9"))
            assertTrue(prompt.contains("assertions"))
            assertTrue(prompt.contains("desktop-packaged · macos · arm64"))
            Messages.YES
        }) {
            interact {
                testing.contextual(
                    "test.run-case",
                    cellCandidate(selection = IntellijContextTestSelection(test, TestBuildSelection(target, build))),
                )
            }
        }
        assertEquals(listOf("BeaconVisible · desktop-packaged"), tests(console).children.map { it.name })
        assertTrue(tests(console).children.single().isPassed)
    }

    fun testInterruptedNativeCellKeepsItsLastReportedFailureAndExactDestination() {
        val console = consoles()
        selectTest()
        val cancelled = diagnostic("TEST_INTERRUPTED", "The requested test run was interrupted.")
        nativeExchange("runTests") { body ->
            val selected = decode<WorkflowInput<TestRunRequest>>(body)
            assertTestSelection(selected.input)
            val snapshot =
                TestRunResult(
                    "native-test",
                    selected.input,
                    listOf(cell.copy(diagnostics = listOf(cancelled))),
                    listOf(cancelled),
                )
            assertTrue(
                requests.progress(
                    selected.progressToken,
                    SargaProgress(
                        "test-client",
                        60,
                        listOf(matrix),
                        listOf(cancelled),
                        com.google.gson.JsonParser
                            .parseString(wireJson.toJson(snapshot)),
                        OperationPhase.RUNNING,
                        "test-op",
                    ),
                ),
            )
            CompletableFuture.completedFuture(reply(null, listOf(cancelled), OperationPhase.CANCELLED))
        }
        val error =
            withReview({ Messages.YES }) {
                interact {
                    runCatching {
                        testing.contextual(
                            "test.run-case",
                            cellCandidate(
                                selection = IntellijContextTestSelection(test, TestBuildSelection(target, build)),
                            ),
                        )
                    }.exceptionOrNull()
                }
            }
        assertEquals("Sarga operation cancelled.", error?.message)
        val reported = tests(console).children.single()
        assertTrue(reported.isDefect)
        assertEquals("BeaconVisible · desktop-packaged", reported.name)
    }

    fun testNativeRunFailureBeforeAnyCellReportLeavesTheTestConsoleClosed() {
        val console = consoles()
        selectTest()
        val problem = diagnostic("TEST_BUILD_CHANGED", "Select the current game package.")
        nativeReject("runTests", problem)
        val error =
            withReview({ Messages.YES }) {
                interact {
                    runCatching {
                        testing.contextual(
                            "test.run-case",
                            cellCandidate(
                                selection = IntellijContextTestSelection(test, TestBuildSelection(target, build)),
                            ),
                        )
                    }.exceptionOrNull()
                }
            }
        assertEquals(problem.description(), error?.message)
        assertEmpty(console)
    }

    fun testSdkSuiteReviewKeepsErrorsAttachedToTheirCasesAndContinuesToTheNextCase() =
        withEvidenceWindow { window ->
            val console = consoles()
            val first = TestCaseRef("BeaconBounds", "Smoke", target, emptyList(), null, ":course:test")
            val second = first.copy(id = "BeaconVisible")
            val other = first.copy(id = "OtherProject", suite = "Another")
            val problem = diagnostic("TEST_TASK_INVALID", "The requested test task no longer exists.")
            nativeReply("tests", listOf(first, second, other))
            nativeReject("runTests", problem) { body ->
                val request = decode<WorkflowInput<TestRunRequest>>(body).input
                assertEquals(listOf(first), request.cases)
                assertNull(request.build)
                assertEmpty(request.destinations)
            }
            nativeExchange("runTests") { body ->
                val request = decode<WorkflowInput<TestRunRequest>>(body).input
                assertEquals(listOf(second), request.cases)
                val success = cell.copy(test = second, status = "passed", build = null)
                CompletableFuture.completedFuture(reply(TestRunResult("test-2", request, listOf(success), emptyList())))
            }
            withReview({ Messages.YES }) {
                interact {
                    testing.contextual(
                        "test.run-suite",
                        cellCandidate(selection = IntellijContextTestSelection(first, suite = true)),
                    )
                }
            }
            assertEquals("BeaconBounds · ${problem.description()}", evidenceText(window, "Sarga Test Suite · Smoke"))
            assertEquals("BeaconVisible · desktop-packaged", tests(console).children.single().name)
            assertTrue(tests(console).children.single().isPassed)
        }

    fun testApprovedRetryResubmitsExactlyTheFailedSavedCell() {
        val consoles = consoles()
        nativeExchange("rerunTest") { body ->
            val approved = decode<WorkflowInput<Confirmed<TestCaseResult>>>(body).input
            assertEquals(cell, approved.selection)
            assertEquals("testing.run", approved.grant.action)
            CompletableFuture.completedFuture(reply(result("passed")))
        }
        withReview({ prompt ->
            assertTrue(prompt.startsWith("Retry this Sarga test cell?"))
            assertTrue(prompt.contains(build.identity))
            Messages.YES
        }) { interact { testing.contextual("test.retry", cellCandidate(result = cell)) } }
        assertTrue(tests(consoles).children.single().isPassed)
        assertEquals("BeaconVisible · desktop-packaged", tests(consoles).children.single().name)
    }

    fun testMatrixComparisonRejectsAReplyThatSubstitutesASavedPeer() =
        withEvidenceWindow { window ->
            val other = ref("matrix-other", matrix.format)
            selectMatrixPeer(other)
            nativeReply(
                "compareTests",
                ComparisonView(matrix, other.copy(identity = "replacement"), emptyMap(), emptyList()),
            ) { body ->
                assertEquals(ResultComparison(matrix, other, "test"), decode<ResultComparison>(body))
            }
            val failure =
                interact {
                    runCatching {
                        testing.contextual(
                            "test.compare",
                            cellCandidate(result = cell),
                        )
                    }.exceptionOrNull()
                }
            assertEquals("Sarga returned a different comparison selection.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testPatchManifestReviewPreservesBaseBuildDigestAndChunkDependencies() =
        withEvidenceWindow { window ->
            nativeReply("prepareDelivery", plan) { body -> assertEquals(deliver, decode<DeliveryRequest>(body)) }
            val agreements = mutableListOf<String>()
            withReview({ prompt ->
                agreements.add(prompt)
                Messages.NO
            }) { interact { delivery.contextual(deliveryChoice()) } }
            val summary = evidenceText(window, "Delivery Review")
            assertTrue(summary.contains("patch · course-client · Build build-9 · Version 1.2.1"))
            assertTrue(summary.contains("Manifest · patch-manifest · patch-sha"))
            assertTrue(summary.contains("Base · course-client · Build build-8 · Version 1.2.0"))
            assertTrue(summary.contains("Base receipt · base-receipt · base-sha"))
            assertTrue(
                summary.lines().containsAll(
                    listOf(
                        "Chunk core · 384 bytes · chunk-core · core-sha",
                        "Chunk beacon · 2048 bytes · chunk-beacon · beacon-sha",
                        "Dependencies · core",
                    ),
                ),
            )
            assertEquals(1, summary.lines().count { it.startsWith("Dependencies ·") })
            assertEquals("Submit reviewed outputs?\n$summary", agreements.single())
        }

    fun testChangedChannelRequirementsAfterReviewRejectThePlanBeforeSubmit() =
        withEvidenceWindow { window ->
            nativeReply("prepareDelivery", plan.copy(channel = channel.copy(requirementsRevision = "req-10")))
            val failure =
                withReview({ error("A changed channel requested submit approval: $it") }) {
                    interact { runCatching { delivery.contextual(deliveryChoice()) }.exceptionOrNull() }
                }
            assertEquals("Sarga returned a different delivery selection. Review the current channel.", failure?.message)
            assertNull(window.contentManager.selectedContent)
        }

    fun testProviderDiagnosticsStayVisibleAndPreventPublicationReview() =
        withEvidenceWindow { window ->
            val problem = diagnostic("PATCH_BASE_REJECTED", "Use the registered base package.")
            nativeReply("prepareDelivery", plan.copy(diagnostics = listOf(problem)))
            withReview({ error("A rejected plan requested submit approval: $it") }) {
                interact { delivery.contextual(deliveryChoice()) }
            }
            val text = evidenceText(window, "Delivery Review")
            assertTrue(text.contains(problem.description()))
            assertTrue(text.contains(manifest.digest))
        }

    fun testDeliveryAcceptanceKeepsOneExactNativeJournalRecordAndItsProviderEvidence() =
        withEvidenceWindow { window ->
            val consoles = consoles()
            val published = ref("staged-course", "unreal.game.archive")
            val notice =
                diagnostic(
                    "ARCHIVE_REUSED",
                    "The archive already had the approved digest.",
                ).copy(severity = "warning")
            val error = diagnostic("OPTIONAL_LOG_MISSING", "The provider did not retain the optional log.")
            val receipt =
                DeliveryReceipt(
                    plan,
                    "published",
                    published,
                    listOf(published),
                    listOf(notice, error),
                    NativeDeliveryReceipt("journal-9", "submission-9", "provider-9", channel.destination),
                )
            nativeReply("prepareDelivery", plan)
            nativeReply("submitDelivery", receipt) { body ->
                val review = decode<WorkflowInput<Confirmed<DeliveryPlan>>>(body).input
                assertEquals(plan, review.selection)
                assertEquals("delivery.submit", review.grant.action)
                assertEquals(plan.approvalFingerprint, review.grant.selectionFingerprint)
            }
            withReview({ Messages.YES }) { interact { delivery.contextual(deliveryChoice()) } }
            assertTrue(evidenceText(window, "Delivery Review").contains(manifest.digest))
            val shown = consoles.single()
            assertEquals("Sarga Delivery Receipt", shown.displayName)
            val console = shown.executionConsole as ConsoleViewImpl
            console.flushDeferredText()
            val lines = checkNotNull(console.editor).document.text.lines()
            assertEquals(1, lines.count { it.endsWith(published.uri.toString()) })
            assertTrue(
                lines.containsAll(
                    listOf(
                        "published",
                        "journal-9",
                        "provider-9",
                        "${notice.code} · ${notice.message}",
                        "${error.code} · ${error.message}",
                    ),
                ),
            )
            val retained = checkNotNull(PropertiesComponent.getInstance(project).getValue("sarga.deliveryReceipts"))
            assertEquals(
                listOf(receipt),
                decode<List<DeliveryReceipt>>(
                    com.google.gson.JsonParser
                        .parseString(retained),
                ),
            )
        }

    private fun selectTest() {
        nativeReply("testsForBuild", listOf(test)) { body ->
            assertEquals(TestBuildSelection(target, build), decode<TestBuildSelection>(body))
        }
        select("Review Sarga Test Cell") { options ->
            options.single().also { label ->
                assertEquals("unreal · assertions · client · desktop-packaged · arm64", label)
            }
        }
    }

    private fun assertTestSelection(request: TestRunRequest) {
        assertEquals(listOf(test), request.cases)
        assertEquals(build, request.build)
        assertEquals(listOf(desktop), request.destinations)
        assertEquals(listOf(choice.choiceId), request.choiceIds)
        assertEquals(listOf("client"), request.roleIds)
        assertEquals("assertions", request.mode)
        assertEquals("testing.run", request.grant.action)
    }

    private fun result(status: String) =
        TestRunResult(
            "matrix-9",
            TestRunRequest(
                listOf(test),
                build,
                listOf(desktop),
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant(
                    workspace,
                    "testing.run",
                    true,
                    target.graphFingerprint,
                    "test-review",
                ),
            ),
            listOf(cell.copy(status = status)),
            emptyList(),
        )

    private fun selectMatrixPeer(other: ArtefactRef) {
        val foreign = other.copy(target = target.copy(module = ":foreign"))
        val stale = other.copy(receiptId = "stale-peer")
        nativeReply(
            "artefacts",
            Page(listOf(row(matrix), row(foreign), row(stale, "superseded"), row(other)), null, "matrix-results"),
        ) { body ->
            assertEquals(matrix.format, decode<ArtefactQuery>(body).format)
        }
        select("Compare Sarga Test Results") { options ->
            options.single().also { assertEquals("${other.receiptId} · ${other.uri}", it) }
        }
    }

    private fun cellCandidate(
        selection: IntellijContextTestSelection? = null,
        result: TestCaseResult? = null,
    ) = IntellijActionCandidate(
        "Test Case",
        target,
        null,
        desktop,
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

    private fun deliveryChoice() =
        IntellijEvidenceChoice(build, null, null, null, null, null, null, null, deliver, channel)

    private fun consoles(): MutableList<RunContentDescriptor> =
        mutableListOf<RunContentDescriptor>().also { list -> captureRunConsoles { list.add(it) } }

    private fun tests(console: List<RunContentDescriptor>) =
        (console.single().executionConsole as SMTRunnerConsoleView).resultsViewer.testsRootNode

    private fun ref(
        id: String,
        format: String,
    ) = ArtefactRef(workspace.root.resolve("receipts/$id"), format, "$id-digest", target, "course", null, id)

    private fun row(
        ref: ArtefactRef,
        availability: String = "current",
    ) = ArtefactView(ref, mapOf("availability" to availability), emptyList(), emptyList(), null, false, emptyList())

    private fun diagnostic(
        code: String,
        message: String,
    ) = Diagnostic(code, "error", message, null, null, null)
}
