package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.net.URI
import java.util.concurrent.CompletableFuture

internal class IntellijNativeExecutionReplyTest : IntellijNativeReplyTestCase() {
    private val controls by lazy { IntellijRunDebugViews(project) }
    private val workspace = WorkspaceRef("course", URI("file:///retained-course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "installed", "course-r9", SourceDialect.KOTLIN)
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            launchFormats = listOf("unreal.game.archive"),
        )
    private val action =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("client", "server"),
            "macos",
            "arm64",
            "installed",
            "unreal",
            "inputs-r9",
            listOf("package"),
            emptyList(),
            "native-build-r9",
            NativeBuildAction("unreal", "unreal-registered", "client", "tool-r9", listOf(":course-play"), emptyList()),
        )
    private val archive =
        ArtefactRef(
            workspace.root.resolve("receipts/Course.app"),
            "unreal.game.archive",
            "package-9",
            target,
            "Course",
            null,
            "course-package-9",
            launch = LaunchArtefact(listOf(":course-play"), listOf("client"), action.variant, action.profile),
        )
    private val run =
        RunRef("run-client", archive, destination.id, "client", "54", "native-client", "launch-9", ":course-play")
    private val companion =
        run.copy(
            id = "run-server",
            nativeRunId = "native-server",
            role = "server",
            processId = "55",
        )
    private val build =
        BuildRequest(
            target,
            action.variant,
            "client",
            action.platform,
            action.architecture,
            action.profile,
            action.id,
            ActionGrant(workspace, action.id, true, action.selectionFingerprint, "build-review"),
            action,
            emptyMap(),
            destination.id,
        )
    private val launch =
        LaunchRequest(
            target,
            archive,
            destination.id,
            action.variant,
            ":course-play",
            null,
            emptyList(),
            listOf("client"),
            false,
            ActionGrant(workspace, "run", true, target.graphFingerprint, "launch-review"),
        )
    private val request = BuildRunRequest(build, launch)
    private val log =
        archive.copy(
            format = "log",
            receiptId = "launch-log",
            uri = workspace.root.resolve("receipts/launch.log"),
            launch = null,
        )
    private val warning = Diagnostic("RUN_WAITING", "warning", "Wait for the game world.", null, null, null)
    private val scope = IntellijActionScope(workspace, null, null, target.module, target)
    private val anchor = IntellijActionAnchor(null, null, workspace)

    fun testPreparedLaunchTracksTheOperationAndPreservesRuntimeEvidenceUntilCompletion() =
        withConsole { console ->
            val ready = CompletableDeferred<String>()
            val response = CompletableFuture<com.google.gson.JsonObject>()
            nativeExchange("buildAndRun") { body ->
                val reviewed = decode<WorkflowInput<BuildRunRequest>>(body)
                assertEquals(request, reviewed.input)
                ready.complete(reviewed.progressToken)
                response
            }
            interact {
                coroutineScope {
                    val started = async { controls.runPrepared(request, console) }
                    val token = ready.await()
                    assertFalse(requests.progress("another-operation", event("launch-9", OperationPhase.RUNNING)))
                    assertTrue(
                        requests.progress(
                            token,
                            event("launch-9", OperationPhase.RUNNING, session(OperationPhase.RUNNING)),
                        ),
                    )
                    assertEquals(
                        listOf(IntellijActiveExecution("launch-9", target, "Build and run course")),
                        controls.activeOperations(target),
                    )
                    assertEquals(listOf(run), controls.activeRuns(target))
                    assertTrue(controls.activeOperations(target.copy(target = "preview")).isEmpty())
                    assertTrue(requests.progress(token, event("changed-provider-event", OperationPhase.RUNNING)))
                    assertEquals(listOf("launch-9"), controls.activeOperations(target).map { it.id })
                    response.complete(reply(session(OperationPhase.COMPLETED)))
                    assertTrue(started.await())
                    assertFalse(requests.progress(token, event("late", OperationPhase.RUNNING)))
                }
            }
            assertEmpty(controls.activeOperations(target))
            assertEmpty(controls.activeRuns(target))
            val lines = consoleLines(console)
            assertEquals(1, lines.count { it.startsWith("Process started · client") })
            assertTrue(lines.contains("RUN_WAITING · Wait for the game world."))
            assertTrue(lines.any { it.contains(log.uri.toString()) })
        }

    fun testPreparedLaunchReportsFailedRunStateAndClearsTheActiveRole() =
        withConsole { console ->
            nativeExchange("buildAndRun") { body ->
                val token = decode<WorkflowInput<BuildRunRequest>>(body).progressToken
                assertTrue(
                    requests.progress(
                        token,
                        event("launch-9", OperationPhase.RUNNING, session(OperationPhase.RUNNING)),
                    ),
                )
                CompletableFuture.completedFuture(reply(session(OperationPhase.FAILED).copy(nativeState = "failed")))
            }
            assertFalse(interact { controls.runPrepared(request, console) })
            assertEmpty(controls.activeOperations(target))
            assertEmpty(controls.activeRuns(target))
            assertTrue(consoleLines(console).contains("Runtime state · failed"))
        }

    fun testCancelledLaunchKeepsTheReportedCancellationButReleasesTheOperation() =
        withConsole { console ->
            val problem = Diagnostic("RUN_CANCELLED", "error", "The selected launch was cancelled.", null, null, null)
            nativeExchange("buildAndRun") { body ->
                val token = decode<WorkflowInput<BuildRunRequest>>(body).progressToken
                assertTrue(
                    requests.progress(
                        token,
                        event("launch-9", OperationPhase.CANCELLED).copy(diagnostics = listOf(problem)),
                    ),
                )
                CompletableFuture.completedFuture(reply(null, listOf(problem), OperationPhase.CANCELLED))
            }
            val error = interact { runCatching { controls.runPrepared(request, console) }.exceptionOrNull() }
            assertTrue(error is kotlinx.coroutines.CancellationException)
            assertEquals("Sarga operation cancelled.", error?.message)
            assertEmpty(controls.activeOperations(target))
            assertTrue(consoleLines(console).contains("RUN_CANCELLED · The selected launch was cancelled."))
        }

    fun testApprovedBuildShowsReuseAndDoesNotDuplicateItsPublishedPrimaryReceipt() =
        withConsole { _ ->
            val captured = mutableListOf<RunContentDescriptor>()
            captureRunConsoles { captured.add(it) }
            select("Sarga Build Role") { labels ->
                assertEquals(listOf("client", "server"), labels)
                "client"
            }
            nativeExchange("build") { body ->
                val selection = decode<WorkflowInput<BuildRequest>>(body)
                assertEquals(destination.id, selection.input.destinationId)
                assertEquals(action, selection.input.declaredAction)
                assertEquals("client", selection.input.role)
                assertTrue(
                    requests.progress(
                        selection.progressToken,
                        event(
                            "native-build",
                            OperationPhase.REUSED,
                        ).copy(stage = "build-output", outputs = listOf(archive, archive)),
                    ),
                )
                CompletableFuture.completedFuture(
                    reply(BuildOutput(selection.input, archive, listOf(archive), true, emptyList())),
                )
            }
            withReview({ prompt ->
                assertTrue(prompt.contains("Destination · desktop-packaged"))
                assertTrue(prompt.contains("Role · client · unreal"))
                Messages.YES
            }) { interact { controls.build(target, action, null, destination.id) } }
            val console = captured.single().executionConsole as ConsoleViewImpl
            val lines = consoleLines(console)
            assertTrue(lines.any { it.startsWith("Build reused") })
            assertTrue(lines.contains("Launchable build · reused · client · ${action.id}"))
            assertEquals(1, lines.count { it.endsWith(archive.uri.toString()) })
        }

    fun testBuildWithoutLaunchMetadataReportsItsOwnCompletionAndRecordedReceipt() {
        val captured = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { captured.add(it) }
        val output = archive.copy(launch = null, format = "sarga.unreal.project")
        nativeExchange("build") { body ->
            val selection = decode<WorkflowInput<BuildRequest>>(body)
            val stage = event("native-build", OperationPhase.COMPLETED).copy(stage = "build-output", progress = null)
            assertTrue(requests.progress(selection.progressToken, stage))
            CompletableFuture.completedFuture(
                reply(BuildOutput(selection.input, output, listOf(output), false, emptyList())),
            )
        }
        withReview({ Messages.YES }) { interact { controls.build(target, action, "client") } }
        val lines = consoleLines(captured.single().executionConsole as ConsoleViewImpl)
        assertTrue(lines.contains("Build completed"))
        assertTrue(lines.contains("Build output without a launch entry · completed · client · ${action.id}"))
        assertTrue(lines.any { it.endsWith(output.uri.toString()) })
    }

    fun testStoppingTheSelectedNativeRoleRemovesOnlyItsActiveInventoryEntry() =
        withConsole { console ->
            controls.recordSession(console, session(OperationPhase.RUNNING).copy(roles = listOf(run, companion)))
            select("Sarga Runtime Role") { labels -> labels.single { it.startsWith("server ·") } }
            nativeReply("stop") { body -> assertEquals(companion, decode<RunRef>(body)) }
            interact { controls.stop() }
            assertEquals(listOf(run), controls.activeRuns(target))
            select("Sarga Runtime Role", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single().also { assertTrue(it.startsWith("client ·")) }
            }
            interact { controls.stop() }
            assertEquals(listOf(run), controls.activeRuns(target))
        }

    fun testRejectedNativeStopKeepsItsReviewedRoleActive() =
        withConsole { console ->
            controls.recordSession(console, session(OperationPhase.RUNNING))
            val denied = Diagnostic("RUN_OWNER_CHANGED", "error", "The runtime owner changed.", null, null, null)
            select("Sarga Runtime Role") { labels -> labels.single() }
            nativeReject("stop", denied) { body -> assertEquals(run, decode<RunRef>(body)) }
            val error = interact { runCatching { controls.stop() }.exceptionOrNull() }
            assertEquals("RUN_OWNER_CHANGED: The runtime owner changed.", error?.message)
            assertEquals(listOf(run), controls.activeRuns(target))
        }

    fun testContextualDetachUsesTheSdkWhenTheEditorHasNoMatchingDebugger() {
        nativeReply("detachDebug") { body -> assertEquals(run, decode<RunRef>(body)) }
        interact { controls.contextual(IntellijExecutionAction.DETACH, scope, candidate(run), anchor) }
        assertEmpty(controls.activeRuns(target))
    }

    fun testContextualRestartBindsTheGrantToTheOriginalRoleAndShowsTheNewOne() =
        withConsole { console ->
            controls.recordSession(console, session(OperationPhase.RUNNING))
            val restarted = run.copy(id = "rerun-client", nativeRunId = "native-rerun", processId = "57")
            val captured = mutableListOf<RunContentDescriptor>()
            captureRunConsoles { captured.add(it) }
            nativeReply("rerun", session(OperationPhase.COMPLETED).copy(roles = listOf(restarted))) { body ->
                val approved = decode<WorkflowInput<Confirmed<RunRef>>>(body).input
                assertEquals(run, approved.selection)
                assertEquals("run", approved.grant.action)
                assertEquals(target.graphFingerprint, approved.grant.selectionFingerprint)
            }
            withReview({ text ->
                assertTrue(text.contains(archive.identity))
                assertTrue(text.contains("process 54"))
                Messages.YES
            }) { interact { controls.contextual(IntellijExecutionAction.RESTART, scope, candidate(run), anchor) } }
            val result = captured.single()
            assertEquals("Rerun course", result.displayName)
            assertTrue(consoleLines(result.executionConsole as ConsoleViewImpl).any { it.endsWith("process 57") })
        }

    fun testContextualSavedLaunchKeepsTheExactReceiptAndDestinationThroughTheSdkCall() {
        val saved =
            ArtefactView(
                archive,
                mapOf("availability" to "current"),
                emptyList(),
                emptyList(),
                null,
                false,
                emptyList(),
            )
        val captured = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { captured.add(it) }
        nativeReply("artefact", saved) { body -> assertEquals(archive, decode<ArtefactRef>(body)) }
        nativeRead("destinationOptions", listOf(destination)) { body ->
            val request = decode<RunDestinationQuery>(body)
            assertEquals(archive, request.build)
            assertEquals("client", request.role)
            assertEquals(":course-play", request.entry)
        }
        nativeReply("runExisting", session(OperationPhase.COMPLETED)) { body ->
            val selected = decode<WorkflowInput<LaunchRequest>>(body).input
            assertEquals(archive, selected.build)
            assertEquals(destination.id, selected.destinationId)
            assertEquals(listOf("client"), selected.roles)
            assertEquals(":course-play", selected.entry)
        }
        withReview({ prompt ->
            assertTrue(prompt.contains(archive.identity))
            assertTrue(prompt.contains(destination.id))
            Messages.YES
        }) {
            interact {
                controls.contextual(
                    IntellijExecutionAction.RUN_SAVED_BUILD,
                    scope,
                    candidate(null, archive),
                    anchor,
                )
            }
        }
        assertEquals("Run saved course", captured.single().displayName)
    }

    fun testContextualSavedLaunchPickerOmitsForeignStaleAndUnlaunchableReceipts() {
        val available = row(archive)
        val someOtherRole = archive.copy(launch = checkNotNull(archive.launch).copy(roles = listOf("server")))
        val someOtherEntry = archive.copy(launch = checkNotNull(archive.launch).copy(entries = listOf(":course-menu")))
        val otherTarget = archive.copy(target = target.copy(module = ":other"))
        val noEntry = archive.copy(launch = null)
        val legacy = archive.copy(format = "jar", launch = null, receiptId = null)
        val stale = row(archive.copy(receiptId = "old-archive"), mapOf("availability" to "superseded"))
        nativeReply(
            "artefacts",
            Page(
                listOf(
                    row(someOtherRole),
                    row(someOtherEntry),
                    row(otherTarget),
                    row(noEntry),
                    row(legacy),
                    stale,
                    available,
                ),
                null,
                "retained-builds",
            ),
        ) { body -> assertEquals(target, decode<ArtefactQuery>(body).target) }
        select("Exact Saved Build", DialogWrapper.CANCEL_EXIT_CODE) { offered ->
            offered.single().also { assertTrue(it.contains(archive.identity) && it.contains(archive.uri.toString())) }
        }
        withReview({ error("Declining a saved archive unexpectedly reached review: $it") }) {
            interact { controls.contextual(IntellijExecutionAction.RUN_SAVED_BUILD, scope, candidate(null), anchor) }
        }
        assertEmpty(controls.activeOperations(target))
    }

    fun testOutdatedSavedArchiveCannotAdvanceToDestinationReview() {
        val current = archive.copy(identity = "replacement-package")
        nativeReply("artefact", row(current)) { body -> assertEquals(archive, decode<ArtefactRef>(body)) }
        val error =
            withReview({ error("Stale archive unexpectedly requested launch approval: $it") }) {
                interact {
                    runCatching {
                        controls.contextual(
                            IntellijExecutionAction.RUN_SAVED_BUILD,
                            scope,
                            candidate(null, archive),
                            anchor,
                        )
                    }.exceptionOrNull()
                }
            }
        assertEquals("The saved receipt does not match the selected Sarga build, entry and role.", error?.message)
    }

    fun testPreBuildLaunchUsesTheSelectedRoleForNativeActionDiscovery() {
        val offered = action.copy(roles = listOf("client"))
        val alternative = offered.copy(id = "package-experimental", variant = "unreviewed")
        nativeRead("destinationOptions", listOf(destination)) { body ->
            val query = decode<RunDestinationQuery>(body)
            assertNull(query.build)
            assertEquals(":course-play", query.entry)
            assertEquals("client", query.role)
        }
        nativeRead("destinationBuildActions", listOf(alternative, offered)) { body ->
            assertEquals(destination.id, decode<DestinationBuildQuery>(body).destinationId)
        }
        val picked =
            interact {
                IntellijRunSelection(
                    requests,
                ).prepareEntry(target, candidate(null).copy(buildAction = offered), destination.id, debug = true)
            }
        assertEquals(
            IntellijPreparedEntry(
                target,
                offered,
                destination,
                IntellijRunSelection.LaunchInputs("client", ":course-play"),
            ),
            picked,
        )
    }

    fun testAttachAfterStartDoesNotAttachWhenTheSdkNeverReportsTheReviewedRole() {
        val captured = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { captured.add(it) }
        nativeReply("buildAndRun", session(OperationPhase.COMPLETED).copy(roles = listOf(companion))) { body ->
            val reviewed = decode<WorkflowInput<BuildRunRequest>>(body).input
            assertEquals("debug.attach", reviewed.debugGrant?.action)
            assertEquals(listOf("client"), reviewed.launch.roles)
        }
        val error =
            withReview({ prompt ->
                assertTrue(prompt.startsWith("Attach after startup?"))
                Messages.YES
            }) {
                interact {
                    runCatching {
                        controls.debugEntry(
                            request,
                            DebugStartup.ATTACH_AFTER_START,
                        ) {}
                    }.exceptionOrNull()
                }
            }
        assertEquals("The SDK did not start the reviewed debugger role.", error?.message)
        assertEquals("Start Sarga Game for Debugging", captured.single().displayName)
        assertEmpty(controls.activeOperations(target))
    }

    fun testStopBeforeStartupSurfacesNativeAdmissionRejectionBeforeCreatingADebugger() {
        val captured = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { captured.add(it) }
        val denied =
            Diagnostic("DEBUG_PROFILE_CHANGED", "error", "Select the registered debugger profile.", null, null, null)
        nativeReject("launchDebug", denied) { body ->
            val argument = decode<WorkflowInput<Map<String, JsonElement>>>(body).input
            assertEquals("client", argument.getValue("role").asString)
            assertEquals("debug.launch", decode<BuildRunRequest>(argument.getValue("request")).debugGrant?.action)
        }
        val problem =
            withReview({ prompt ->
                assertTrue(prompt.startsWith("Stop before game starts?"))
                Messages.YES
            }) {
                interact {
                    runCatching {
                        controls.debugEntry(
                            request,
                            DebugStartup.STOP_BEFORE_START,
                        ) {}
                    }.exceptionOrNull()
                }
            }
        assertEquals("DEBUG_PROFILE_CHANGED: Select the registered debugger profile.", problem?.message)
        assertEquals("Start Sarga Game for Debugging", captured.single().displayName)
        assertEmpty(controls.activeRuns(target))
    }

    private fun candidate(
        run: RunRef?,
        ref: ArtefactRef? = null,
    ) = IntellijActionCandidate(
        "Run Course",
        target,
        null,
        destination,
        ":course-play",
        null,
        "client",
        false,
        null,
        null,
        ref?.let { IntellijEvidenceChoice(it, null, null, null, null, null, null, null, null, null) },
        run?.let {
            IntellijWorkflowChoice(
                null,
                null,
                null,
                null,
                null,
                null,
                it,
                null,
                null,
                null,
                emptyList(),
                emptyList(),
                null,
                null,
                null,
                null,
            )
        },
        null,
    )

    private fun session(phase: OperationPhase) =
        RunSession(
            "course-session",
            LaunchPlan(launch, destination, archive, emptyList()),
            listOf(run),
            phase,
            listOf(log),
            readiness = "ready",
            nativeState = "started",
        )

    private fun event(
        id: String,
        phase: OperationPhase,
        snapshot: RunSession? = null,
    ) = SargaProgress("launch", 50, emptyList(), listOf(warning), snapshot?.let(wireJson::toJsonTree), phase, id)

    private fun row(
        ref: ArtefactRef,
        metadata: Map<String, String> = mapOf("availability" to "current"),
    ) = ArtefactView(ref, metadata, emptyList(), emptyList(), null, false, emptyList())

    private fun withConsole(verify: (ConsoleViewImpl) -> Unit) {
        val captured = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { captured.add(it) }
        val console =
            interact {
                project.service<IntellijEvidenceViews>().console(
                    "Run verification",
                )
            } as ConsoleViewImpl
        assertSame(console, captured.single().executionConsole)
        verify(console)
    }

    private fun consoleLines(console: ConsoleViewImpl): List<String> {
        console.flushDeferredText()
        return checkNotNull(console.editor).document.text.lines()
    }
}
