package aurora.dreamiverse.sarga.ide.adapter.intellij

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
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.impl.EditorHyperlinkSupport
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import java.net.URI
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijOwningTargetRunReplyTest : IntellijNativeReplyTestCase() {
    private val controls by lazy { IntellijRunDebugViews(project) }
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val caps = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            caps,
            launchFormats = listOf("unreal.game.archive"),
        )
    private val build =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("client"),
            "macos",
            "arm64",
            "desktop",
            "unreal",
            "inputs-r9",
            listOf("package"),
            emptyList(),
            "native-build-r9",
            NativeBuildAction("unreal", "unreal-registered", "client", "tool-r9", listOf(":course-play"), emptyList()),
        )
    private val candidate =
        IntellijActionCandidate(
            "Run Course",
            target,
            build,
            destination,
            null,
            null,
            "client",
            false,
            null,
            null,
            null,
            null,
            null,
        )
    private val scope = IntellijActionScope(workspace, null, null, target.module, target)
    private val anchor = IntellijActionAnchor(null, null, workspace)
    private val receipt =
        ArtefactRef(
            workspace.root.resolve("Course.app"),
            "unreal.game.archive",
            "course-package",
            target,
            null,
            null,
            receiptId = "package-9",
        )
    private val run = RunRef("client-run", receipt, destination.id, "client", "43")
    private val server = run.copy(id = "server-run", role = "server", processId = "44")

    fun testOwningTargetBuildAndRunKeepsTheExactDestinationAcrossTheTwoReviewsAndRunRequest() {
        val consoles = capture()
        options()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            CompletableFuture.completedFuture(reply(session(request, listOf(run, server))))
        }
        val prompts = mutableListOf<String>()
        withReview({ note ->
            prompts += note
            Messages.YES
        }) { invoke(IntellijExecutionAction.RUN_GAME) }
        assertEquals(2, prompts.size)
        assertTrue(prompts.first().contains("Destination · ${destination.id}"))
        assertTrue(prompts.last().startsWith("Run this Sarga selection?"))
        assertEquals(setOf(run, server), controls.activeRuns(target).toSet())
        assertEquals(listOf("Build and run course"), consoles.map { it.displayName })
    }

    fun testOwningTargetRunCanDeclineEitherReviewBeforeOpeningAnExecutionConsole() {
        val consoles = capture()
        for (declined in listOf(1, 2)) {
            options()
            var prompts = 0
            withReview({ if (++prompts == declined) Messages.NO else Messages.YES }) {
                invoke(IntellijExecutionAction.RUN_GAME)
            }
            assertEquals(declined, prompts)
            assertTrue(consoles.isEmpty())
        }
    }

    fun testOwningTargetDebuggerStartupCanBeDismissedAfterTheExactBuildAndRunReview() {
        val consoles = capture()
        options()
        select("Sarga Debugger Startup", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(DebugStartup.entries.map(DebugStartup::label), labels)
            labels.last()
        }
        val notes = mutableListOf<String>()
        withReview({ note ->
            notes += note
            Messages.YES
        }) { invoke(IntellijExecutionAction.DEBUG_GAME) }
        assertEquals(2, notes.size)
        assertTrue(consoles.isEmpty())
    }

    fun testDeclinedOwningTargetDebugRequestPreservesEachStartupModeAndOpensNoDebugger() {
        val consoles = capture()
        for (mode in DebugStartup.entries) {
            options()
            select("Sarga Debugger Startup") { labels -> labels.single { it == mode.label } }
            var described: String? = null
            withReview({ note ->
                if (note.startsWith(mode.label + "?")) {
                    described = note
                    Messages.NO
                } else {
                    Messages.YES
                }
            }) { invoke(IntellijExecutionAction.DEBUG_GAME) }
            val reviewed = checkNotNull(described)
            assertTrue(reviewed.lines().last().contains("${destination.id} · client · :course-play · ${build.id}"))
            assertTrue(consoles.isEmpty())
        }
    }

    fun testOwningTargetRunDoesNotUseAnOldVariantOrAnUnavailableDestination() {
        val changed = Diagnostic("DESTINATION_CHANGED", "error", "Readmit the desktop profile.", null, null, null)
        val cases =
            listOf(
                destination.copy(prerequisites = listOf(changed)) to changed.message,
                destination.copy(id = "another-host") to "The configured Sarga run destination is unavailable.",
            )
        for ((reported, expected) in cases) {
            nativeRead("destinationOptions", listOf(reported))
            assertEquals(expected, failed(IntellijExecutionAction.RUN_GAME))
        }
        options(listOf(build.copy(variant = "shipping")))
        assertEquals(
            "The selected Sarga entry and role have no matching build for ${destination.id}.",
            failed(IntellijExecutionAction.RUN_GAME),
        )
    }

    fun testContextualStopKeepsTheSiblingRoleActiveEvenWhenTheProcessSharesItsBuild() {
        val consoles = capture()
        options()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            CompletableFuture.completedFuture(reply(session(request, listOf(run, server))))
        }
        withReview({ Messages.YES }) { invoke(IntellijExecutionAction.RUN_GAME) }
        nativeReply("stop") { assertEquals(run, decode<RunRef>(it)) }
        invoke(IntellijExecutionAction.STOP, candidate.copy(workflow = workflow(run)))
        assertEquals(listOf(server), controls.activeRuns(target))
        assertEquals(listOf("Build and run course"), consoles.map { it.displayName })
    }

    fun testContextualStopWithAnSdkFailureLeavesBothActiveRolesVisible() {
        val consoles = capture()
        options()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            CompletableFuture.completedFuture(reply(session(request, listOf(run, server))))
        }
        withReview({ Messages.YES }) { invoke(IntellijExecutionAction.RUN_GAME) }
        val diagnostic = Diagnostic("STOP_UNAVAILABLE", "error", "The host is reconnecting.", null, null, null)
        nativeReject("stop", diagnostic) { assertEquals(run, decode<RunRef>(it)) }
        assertEquals(
            diagnostic.description(),
            failed(IntellijExecutionAction.STOP, candidate.copy(workflow = workflow(run))),
        )
        assertEquals(setOf(run, server), controls.activeRuns(target).toSet())
        assertEquals(listOf("Build and run course"), consoles.map { it.displayName })
    }

    fun testContextualRoleLogsReadOnlyTheExactCurrentRoleAfterOpeningItsRoute() {
        val consoles = capture()
        val picked = candidate.copy(workflow = workflow(run))
        val log = workspace.root.resolve("logs/live-client.log")
        val evidence =
            IntellijContextRunResults(null, OperationPhase.RUNNING, emptyList(), emptyList(), listOf(log), false)
        val resolved = picked.copy(workflow = checkNotNull(picked.workflow).copy(runResults = evidence))
        val action = IntellijContextualAction("run.results", "Run Results", listOf(resolved), null)
        nativeReply("actionContext", IntellijActionContext(scope, listOf(action))) {
            val selected = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
            assertEquals(IntellijActionSelection(selected, workspace), decode<IntellijActionSelection>(it))
        }
        invoke(IntellijExecutionAction.LOGS, picked)
        assertEquals(listOf("Sarga logs · client · desktop-packaged"), consoles.map { it.displayName })
    }

    fun testStandaloneRunFromTheProjectUsesItsOwnActiveTargetAndSelectedDestination() {
        val consoles = capture()
        currentProject()
        standaloneOptions()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            CompletableFuture.completedFuture(reply(session(request, listOf(run))))
        }
        withReview({ Messages.YES }) { interact { controls.buildAndRun(null, false) } }
        assertEquals(listOf(run), controls.activeRuns(target))
        assertEquals(listOf("Build and run course"), consoles.map { it.displayName })
    }

    fun testStandaloneDebugBeforeStartOnlyReviewsAnExactLaunchableProduct() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.STOP_BEFORE_START.label } }
        nativeRead("buildActions", listOf(build)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Sarga Build Action") { labels -> labels.first() }
        val playable =
            receipt.copy(
                launch = LaunchArtefact(listOf(":course-play"), listOf("client"), build.variant, build.profile),
            )
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            assertEquals(target, request.target)
            assertEquals(build, request.declaredAction)
            assertNull(request.destinationId)
            CompletableFuture.completedFuture(
                reply(BuildOutput(request, playable, listOf(playable), false, emptyList())),
            )
        }
        nativeRead("destinationOptions", listOf(destination)) {
            assertEquals(
                RunDestinationQuery(target, playable, entry = ":course-play", role = "client"),
                decode<RunDestinationQuery>(it),
            )
        }
        select("Sarga Run Destination") { labels -> labels.single().also { assertTrue(it.startsWith(destination.id)) } }
        val approvals = mutableListOf<String>()
        withReview({ note ->
            approvals += note
            if (note.startsWith("Stop before game starts?")) Messages.NO else Messages.YES
        }) { interact { controls.buildAndRun(null, true) } }
        assertEquals(3, approvals.size)
        assertTrue(approvals.last().contains(playable.identity))
        assertTrue(approvals.last().contains(":course-play"))
        assertTrue(controls.activeRuns(target).isEmpty())
        assertEquals(listOf("Build course"), consoles.map { it.displayName })
    }

    fun testStandaloneDebugAfterStartupPreservesTheExactAdmissionFailureWithoutAttaching() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.ATTACH_AFTER_START.label } }
        standaloneOptions()
        val failure = Diagnostic("RUN_NOT_ADMITTED", "error", "Review the prepared desktop target.", null, null, null)
        nativeReject("buildAndRun", failure) {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            assertEquals(DebugStartup.ATTACH_AFTER_START.id, request.debugGrant?.action)
        }
        val error =
            withReview({ Messages.YES }) {
                interact { runCatching { controls.buildAndRun(null, true) }.exceptionOrNull() }
            }
        assertEquals(failure.description(), error?.message)
        assertEquals(listOf("Start Sarga Game for Debugging"), consoles.map { it.displayName })
        assertTrue(controls.activeRuns(target).isEmpty())
    }

    fun testStandaloneInspectionWhenNoRunIsActiveUsesTheExactSelectedTargetAndRetainedOnlyMode() {
        currentProject()
        select("Sarga Runtime Inspection", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Saved evidence"), labels)
            labels.single()
        }
        interact { controls.inspect(null, capture = false) }
    }

    fun testStandaloneInspectionCanCancelTargetSelectionWithoutQueryingRuntimeEvidence() {
        currentProject(active = false)
        select("Sarga Target", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
        interact { controls.inspect(null, capture = false) }
    }

    fun testArchivedLaunchBindsTheExactSavedPackageAndDiscoveredDestinationBeforeAnyRuntimeAction() {
        val consoles = capture()
        currentProject()
        val saved =
            receipt.copy(
                launch = LaunchArtefact(listOf(":course-play"), listOf("client"), build.variant, build.profile),
            )
        val incompatible = receipt.copy(format = "sarga.unreal.project", receiptId = "descriptor")
        val verified = ArtefactView(saved, emptyMap(), emptyList(), emptyList(), null, false, emptyList())
        nativeReply("artefacts", Page(listOf(verified.copy(ref = incompatible), verified), null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
        select("Exact Saved Build") { labels ->
            assertEquals(listOf("${saved.format} · ${saved.identity} · ${saved.uri}"), labels)
            labels.single()
        }
        nativeRead("destinationOptions", listOf(destination)) {
            assertEquals(
                RunDestinationQuery(target, saved, entry = ":course-play", role = "client"),
                decode<RunDestinationQuery>(it),
            )
        }
        select("Sarga Run Destination") { labels -> labels.single() }
        nativeExchange("runExisting") {
            val request = decode<WorkflowInput<LaunchRequest>>(it).input
            assertEquals(saved, request.build)
            assertEquals(destination.id, request.destinationId)
            assertEquals(":course-play", request.entry)
            assertEquals(listOf("client"), request.roles)
            val snapshot =
                RunSession(
                    "course-session",
                    LaunchPlan(request, destination, saved, emptyList()),
                    listOf(run),
                    OperationPhase.RUNNING,
                    emptyList(),
                )
            CompletableFuture.completedFuture(reply(snapshot))
        }
        withReview({ note ->
            assertTrue(note.contains(saved.identity))
            assertTrue(note.contains(destination.id))
            Messages.YES
        }) { interact { controls.launchSaved(null) } }
        assertEquals(listOf("Run saved course"), consoles.map { it.displayName })
        assertEquals(listOf(run), controls.activeRuns(target))
    }

    fun testConfiguredRunWithAnUnrelatedActiveTargetRequiresASelectionWithinItsOwnModule() {
        val alternative = target.copy(target = "preview")
        val active = target.copy(module = ":tools", target = "preview")
        val entries =
            listOf(target, alternative, active).map {
                TargetModel(it, listOf(workspace.root), emptyList(), emptyList(), emptyList(), caps)
            }
        val snapshot = ProjectSnapshot(workspace, target.dialect, entries, active, emptyList())
        nativeRead("openProject", snapshot)
        select("Sarga Target", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(":course · course", ":course · preview"), labels)
            labels.last()
        }
        val settings = ConfiguredRun(target.module, "", destination.id, "client", build.id, "")
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        try {
            assertFalse(interact { controls.configured(settings, console) })
        } finally {
            Disposer.dispose(console)
        }
    }

    fun testMissingOrExpiredOperationContextDoesNotCancelAnotherOperationOrOpenProgress() {
        val consoles = capture()
        val noOperation = candidate.copy(workflow = workflow(run))
        for (command in listOf(IntellijExecutionAction.PROGRESS, IntellijExecutionAction.CANCEL)) {
            for (choice in listOf(candidate, noOperation)) {
                val failure =
                    interact {
                        runCatching { controls.contextual(command, scope, choice, anchor) }.exceptionOrNull()
                    }
                assertTrue(failure is IllegalStateException)
                assertTrue(consoles.isEmpty())
            }
        }
    }

    fun testEmptyProjectReportsNoTargetsForEachStandaloneEntryPoint() {
        val consoles = capture()
        val snapshot = ProjectSnapshot(workspace, target.dialect, emptyList(), null, emptyList())
        val actions: List<suspend () -> Unit> =
            listOf(
                { controls.build(null) },
                { controls.buildAndRun(null, false) },
                { controls.buildAndRun(null, true) },
                { controls.launchSaved(null) },
                { controls.inspect(null, false) },
            )
        for (action in actions) {
            nativeRead("openProject", snapshot) {
                assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
            }
            assertEquals(
                "Import a Sarga project with a declared Gradle target.",
                interact { runCatching { action() }.exceptionOrNull()?.message },
            )
            currentProject(active = false)
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("${target.module} · ${target.target} · ${target.sdk}"), labels)
                labels.single()
            }
            interact { action() }
        }
        assertEmpty(consoles)
        assertEmpty(controls.activeRuns(target))
    }

    fun testContextualBuildCanCancelAnExactRoleWithoutSendingAnyBuildRequest() {
        val consoles = capture()
        val joint = build.copy(roles = listOf("client", "server"))
        select("Sarga Build Role", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(joint.roles, labels)
            labels.last()
        }
        invoke(IntellijExecutionAction.PACKAGE_GAME, candidate.copy(buildAction = joint, role = null))
        assertEmpty(consoles)
    }

    fun testContextualBuildKeepsTheReviewedRoleAndNonlaunchablePrimaryReceipt() {
        val consoles = capture()
        val joint = build.copy(roles = listOf("client", "server"))
        select("Sarga Build Role") { labels ->
            assertEquals(joint.roles, labels)
            labels.last()
        }
        val descriptor = receipt.copy(uri = workspace.root.resolve("Course.uproject"), format = "unreal.project")
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            assertEquals(target, request.target)
            assertEquals(joint, request.declaredAction)
            assertEquals("server", request.role)
            assertEquals(destination.id, request.destinationId)
            CompletableFuture.completedFuture(
                reply(BuildOutput(request, descriptor, listOf(descriptor), false, emptyList())),
            )
        }
        withReview({ note ->
            assertTrue(note.contains("Role · server"))
            assertTrue(note.contains("Destination · ${destination.id}"))
            Messages.YES
        }) { invoke(IntellijExecutionAction.PACKAGE_GAME, candidate.copy(buildAction = joint, role = null)) }
        val output = consoleText(consoles.single())
        assertTrue(output.contains(descriptor.identity))
        assertTrue(output.contains("Build output without a launch entry · completed · server"))
        assertEmpty(controls.activeRuns(target))
    }

    fun testStandaloneBuildReportsAReusedLaunchableReceiptWithoutSelectingADestination() {
        val consoles = capture()
        currentProject()
        nativeRead("buildActions", listOf(build)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Sarga Build Action") { labels -> labels.first() }
        val playable =
            receipt.copy(
                launch = LaunchArtefact(listOf(":course-play"), listOf("client"), build.variant, build.profile),
            )
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            assertEquals(build, request.declaredAction)
            assertEquals("client", request.role)
            assertNull(request.destinationId)
            CompletableFuture.completedFuture(
                reply(BuildOutput(request, playable, listOf(playable), true, emptyList())),
            )
        }
        withReview({ Messages.YES }) { interact { controls.build(null) } }
        val output = consoleText(consoles.single())
        assertTrue(output.contains(playable.identity))
        assertTrue(output.contains("Launchable build · reused · client"))
        assertEmpty(controls.activeRuns(target))
    }

    fun testDebugBeforeStartDoesNotOfferLaunchOptionsForANonlaunchableBuild() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.STOP_BEFORE_START.label } }
        nativeRead("buildActions", listOf(build))
        select("Sarga Build Action") { labels -> labels.first() }
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            assertEquals(build, request.declaredAction)
            CompletableFuture.completedFuture(reply(BuildOutput(request, receipt, listOf(receipt), false, emptyList())))
        }
        val problem =
            withReview({ Messages.YES }) {
                interact { runCatching { controls.buildAndRun(null, true) }.exceptionOrNull()?.message }
            }
        assertEquals("The selected build did not publish a launchable Sarga receipt.", problem)
        assertEquals(listOf("Build course"), consoles.map { it.displayName })
        assertEmpty(controls.activeRuns(target))
    }

    fun testDebugBeforeStartRejectsAnUnmanagedDestinationBeforeTheDebuggerReview() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.STOP_BEFORE_START.label } }
        nativeRead("buildActions", listOf(build))
        select("Sarga Build Action") { labels -> labels.first() }
        val playable =
            receipt.copy(
                launch = LaunchArtefact(listOf(":course-play"), listOf("client"), build.variant, build.profile),
            )
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            CompletableFuture.completedFuture(
                reply(BuildOutput(request, playable, listOf(playable), false, emptyList())),
            )
        }
        nativeRead("destinationOptions", listOf(destination.copy(id = "local-desktop", launchFormats = emptyList()))) {
            assertEquals(
                RunDestinationQuery(target, playable, entry = ":course-play", role = "client"),
                decode<RunDestinationQuery>(it),
            )
        }
        val prompts = mutableListOf<String>()
        withReview({ note ->
            prompts += note
            Messages.YES
        }) { interact { controls.buildAndRun(null, true) } }
        assertEquals(2, prompts.size)
        assertEquals("Sarga returned no eligible selections.", prompts.last())
        assertEquals(listOf("Build course"), consoles.map { it.displayName })
        assertEmpty(controls.activeRuns(target))
    }

    fun testAttachAndRestartCanDeclineOnlyTheSelectedSiblingWithoutChangingEitherRun() {
        capture()
        recordTwoRoles()
        select("Sarga Runtime Role") { labels -> labels.single { it.contains("process 44") } }
        val notes = mutableListOf<String>()
        withReview({ note ->
            notes += note
            Messages.NO
        }) { interact { controls.attach() } }
        assertTrue(notes.single().contains("Attach to server · ${destination.id} · process 44"))
        val restarted = candidate.copy(workflow = workflow(run))
        withReview({ note ->
            notes += note
            Messages.NO
        }) { invoke(IntellijExecutionAction.RESTART, restarted) }
        assertTrue(notes.last().contains("Rerun ${receipt.identity} on client · ${destination.id} · process 43"))
        assertEquals(setOf(run, server), controls.activeRuns(target).toSet())
    }

    fun testReviewedRestartSendsOnlyTheSelectedRoleAndItsExactBuild() {
        val consoles = capture()
        recordTwoRoles()
        val selected = candidate.copy(workflow = workflow(server))
        val failure = Diagnostic("RUN_NOT_ADMITTED", "error", "Readmit the server profile.", null, null, null)
        nativeReject("rerun", failure) {
            val request = decode<WorkflowInput<Confirmed<RunRef>>>(it).input
            assertEquals(server, request.selection)
            assertEquals(workspace, request.grant.workspace)
            assertEquals("run", request.grant.action)
        }
        assertEquals(
            failure.description(),
            withReview({ Messages.YES }) { failed(IntellijExecutionAction.RESTART, selected) },
        )
        assertEquals(listOf("Build and run course", "Rerun course"), consoles.map { it.displayName })
        assertEquals(setOf(run, server), controls.activeRuns(target).toSet())
    }

    fun testInspectFromTheRunInventoryUsesTheSelectedOwnerAndRefusesToCaptureUnmanagedRuns() {
        capture()
        recordTwoRoles()
        select("Sarga Runtime Role") { labels -> labels.single { it.contains("process 44") } }
        select("Sarga Runtime Inspection", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("Saved evidence"), labels)
            labels.single()
        }
        interact { controls.inspect(null, false) }
        select("Sarga Runtime Role") { labels -> labels.single { it.contains("process 43") } }
        val failure = interact { runCatching { controls.inspect(null, true) }.exceptionOrNull()?.message }
        assertEquals("Select a managed SDK run to capture runtime evidence.", failure)
        assertEquals(setOf(run, server), controls.activeRuns(target).toSet())
    }

    fun testOperationLogsKeepUniqueLinksAndDoNotInferACachedRunRole() {
        val consoles = capture()
        val uri = workspace.root.resolve("logs/import.log")
        val archived = receipt.copy(uri = uri, format = "log")
        val operation = IntellijActiveWorkflow("import-r9", workspace, null)
        val scope =
            workflow(
                run,
            ).copy(run = null, active = operation, artefacts = listOf(archived), logUris = listOf(uri, uri))
        invoke(IntellijExecutionAction.OPERATION_LOGS, candidate.copy(workflow = scope))
        val console = consoles.single()
        assertEquals("Sarga logs · import-r9", console.displayName)
        assertEquals(1, consoleText(console).windowed(uri.toString().length).count { it == uri.toString() })
        assertEmpty(controls.activeRuns(target))
    }

    fun testDebuggerWaitStopsWhenTheApprovedRunCompletesBeforeItsRoleIsReady() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.ATTACH_AFTER_START.label } }
        standaloneOptions()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            assertEquals(DebugStartup.ATTACH_AFTER_START.id, request.debugGrant?.action)
            CompletableFuture.completedFuture(
                reply(session(request, emptyList()).copy(phase = OperationPhase.COMPLETED)),
            )
        }
        val error =
            withReview({ Messages.YES }) {
                interact { runCatching { controls.buildAndRun(null, true) }.exceptionOrNull()?.message }
            }
        assertEquals("The SDK did not start the reviewed debugger role.", error)
        assertEquals(listOf("Start Sarga Game for Debugging"), consoles.map { it.displayName })
        assertEmpty(controls.activeRuns(target))
    }

    fun testCancellingDebuggerAdmissionCancelsThePendingSdkRunWithoutAttaching() {
        val consoles = capture()
        currentProject()
        select("Sarga Debugger Startup") { labels -> labels.single { it == DebugStartup.ATTACH_AFTER_START.label } }
        standaloneOptions()
        val dispatched = CompletableDeferred<Unit>()
        val pending = CompletableFuture<com.google.gson.JsonObject>()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            assertEquals(DebugStartup.ATTACH_AFTER_START.id, request.debugGrant?.action)
            dispatched.complete(Unit)
            pending
        }
        withReview({ Messages.YES }) {
            interact(15_000) {
                withTimeout(12_000) {
                    coroutineScope {
                        val execution = async { controls.buildAndRun(null, true) }
                        dispatched.await()
                        execution.cancelAndJoin()
                        while (!pending.isCancelled) kotlinx.coroutines.delay(15)
                    }
                }
            }
        }
        assertTrue(pending.isCancelled)
        assertEquals(listOf("Start Sarga Game for Debugging"), consoles.map { it.displayName })
        assertEmpty(controls.activeRuns(target))
    }

    fun testConfiguredNativeBuildAndRunUsesItsOnlyMatchingTargetEvenWhenAnotherTargetIsActive() {
        val foreign = target.copy(module = ":tools", target = "review")
        val models =
            listOf(target, foreign).map {
                TargetModel(it, listOf(workspace.root), emptyList(), emptyList(), emptyList(), caps)
            }
        nativeRead("openProject", ProjectSnapshot(workspace, target.dialect, models, foreign, emptyList()))
        options()
        select("Sarga Build Action") { labels -> labels.single() }
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            checkRun(request)
            CompletableFuture.completedFuture(
                reply(session(request, listOf(run)).copy(phase = OperationPhase.COMPLETED)),
            )
        }
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        try {
            val configured =
                ConfiguredRun(target.module, target.target, destination.id, "client", build.id, ":course-play")
            assertTrue(withReview({ Messages.YES }) { interact { controls.configured(configured, console) } })
            assertEmpty(controls.activeRuns(foreign))
            assertEmpty(controls.activeRuns(target))
        } finally {
            Disposer.dispose(console)
        }
    }

    fun testStandaloneStopPicksTheReviewedProcessAndKeepsTheSiblingRunning() {
        capture()
        recordTwoRoles()
        select("Sarga Runtime Role") { labels -> labels.single { it.contains("process 44") } }
        nativeReply("stop") { assertEquals(server, decode<RunRef>(it)) }
        interact { controls.stop() }
        assertEquals(listOf(run), controls.activeRuns(target))
    }

    fun testUnboundPublishedRoleDoesNotAppearAsAValidRuntimeInventoryEntry() {
        val console = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        try {
            val runWithoutOwner = run.copy(id = "orphan-receipt", build = receipt.copy(target = null))
            val grant =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant(
                    workspace,
                    "run",
                    true,
                    target.graphFingerprint,
                    "selected",
                )
            val launch =
                LaunchRequest(
                    target,
                    receipt,
                    destination.id,
                    build.variant,
                    ":course-play",
                    null,
                    emptyList(),
                    listOf("client"),
                    false,
                    grant,
                )
            val snapshot =
                RunSession(
                    "course-session",
                    LaunchPlan(launch, destination, receipt, emptyList()),
                    listOf(runWithoutOwner),
                    OperationPhase.RUNNING,
                    emptyList(),
                )
            controls.recordSession(console, snapshot)
            assertEmpty(controls.activeRuns(target))
        } finally {
            Disposer.dispose(console)
        }
    }

    fun testRunConsoleLinksReopenTheSelectedSiblingResultsUsingItsCurrentSdkScope() =
        withEvidenceWindow { window ->
            val consoles = capture()
            recordTwoRoles()
            val log = workspace.root.resolve("logs/server.log")
            val result =
                IntellijContextRunResults(null, OperationPhase.COMPLETED, emptyList(), emptyList(), listOf(log), false)
            val client = candidate.copy(workflow = workflow(run))
            val sibling = candidate.copy(workflow = workflow(server).copy(runResults = result))
            resultRoute(
                server,
                listOf(IntellijContextualAction("run.results", "Run Results", listOf(client, sibling), null)),
            )
            val console = consoles.single().executionConsole as ConsoleViewImpl
            runResultLink(console, server)
            interact(10_000) {
                withTimeout(8_000) {
                    while (window.contentManager.selectedContent?.displayName != "Sarga Run Results · server") {
                        kotlinx.coroutines.delay(20)
                    }
                }
            }
            val shown = evidenceText(window, "Sarga Run Results · server")
            assertTrue(shown.contains(server.id))
            assertTrue(shown.contains(log.toString()))
            assertFalse(shown.contains(run.id))
        }

    fun testRunConsoleResultLinkRejectsRemovedAndAmbiguousActionsBeforeOpeningOldResults() {
        val consoleEntries = capture()
        recordTwoRoles()
        val console = consoleEntries.single().executionConsole as ConsoleViewImpl
        val matching = candidate.copy(workflow = workflow(run))
        val action = IntellijContextualAction("run.results", "Run Results", listOf(matching), null)
        for (offered in listOf(emptyList(), listOf(action, action))) {
            resultRoute(run, offered)
            assertEquals("Sarga no longer offers Results for this run role.", runResultLinkDiagnostic(console, run))
        }
    }

    fun testRunConsoleResultLinkCannotSubstituteASiblingOrAnAmbiguousRole() {
        val consoleEntries = capture()
        recordTwoRoles()
        val console = consoleEntries.single().executionConsole as ConsoleViewImpl
        val client = candidate.copy(workflow = workflow(run))
        val companion = candidate.copy(workflow = workflow(server))
        val unrelatedOwner =
            candidate.copy(
                workflow = workflow(run.copy(build = receipt.copy(target = target.copy(module = ":other")))),
            )
        for (offered in listOf(listOf(companion), listOf(client, client), listOf(unrelatedOwner))) {
            resultRoute(run, listOf(IntellijContextualAction("run.results", "Run Results", offered, null)))
            assertEquals("Sarga returned a different run selection.", runResultLinkDiagnostic(console, run))
        }
    }

    fun testRunConsoleResultLinkSurfacesTheExactActionOrRoleDiagnostic() {
        val consoleEntries = capture()
        recordTwoRoles()
        val console = consoleEntries.single().executionConsole as ConsoleViewImpl
        val actionIssue = Diagnostic("RUN_NOT_RETAINED", "error", "The operation expired.", null, null, null)
        val roleIssue = Diagnostic("ROLE_NOT_RETAINED", "error", "The client receipt expired.", null, null, null)
        val matching = candidate.copy(workflow = workflow(run), diagnostic = roleIssue)
        for ((whole, expected) in listOf(actionIssue to actionIssue, null to roleIssue)) {
            resultRoute(run, listOf(IntellijContextualAction("run.results", "Run Results", listOf(matching), whole)))
            assertEquals(expected.description(), runResultLinkDiagnostic(console, run))
        }
    }

    private fun resultRoute(
        selected: RunRef,
        actions: List<IntellijContextualAction>,
    ) {
        nativeReply("actionContext", IntellijActionContext(scope, actions)) {
            val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = selected))
            assertEquals(IntellijActionSelection(subject, workspace), decode<IntellijActionSelection>(it))
        }
    }

    private fun runResultLink(
        console: ConsoleViewImpl,
        run: RunRef,
    ) {
        console.flushDeferredText()
        val editor = checkNotNull(console.editor)
        val start = editor.document.text.indexOf("View Run Results · ${run.role}")
        assertTrue("The console contains a Results link for ${run.role}.", start >= 0)
        val links = checkNotNull(EditorHyperlinkSupport.get(editor))
        val link = checkNotNull(links.getHyperlinkAt(start + 1))
        link.navigate(project)
    }

    private fun runResultLinkDiagnostic(
        console: ConsoleViewImpl,
        run: RunRef,
    ): String {
        val diagnostic = CompletableDeferred<String>()
        return withReview({ note ->
            diagnostic.complete(note)
            Messages.OK
        }) {
            runResultLink(console, run)
            interact(10_000) { withTimeout(8_000) { diagnostic.await() } }
        }
    }

    fun testStandaloneBuildUsesExplicitLegacyCompileWhenTheSdkPublishesNoNativeAction() {
        val consoles = capture()
        currentProject()
        nativeRead("buildActions", emptyList<BuildAction>()) { assertEquals(target, decode<TargetRef>(it)) }
        val prompts = mutableListOf<String>()
        val restored =
            com.intellij.openapi.ui.TestDialogManager.setTestInputDialog { prompt ->
                assertTrue(prompt.contains("SDK compile"))
                "compile"
            }
        try {
            nativeExchange("build") {
                val request = decode<WorkflowInput<BuildRequest>>(it).input
                assertNull(request.declaredAction)
                assertEquals("compile", request.action)
                assertEquals("jvm", request.platform)
                assertEquals(target, request.target)
                CompletableFuture.completedFuture(reply(BuildOutput(request, null, emptyList(), false, emptyList())))
            }
            withReview({ note ->
                prompts.add(note)
                Messages.YES
            }) { interact { controls.build(null) } }
            assertTrue(
                consoleText(
                    consoles.single(),
                ).contains("Build output without a launch entry · completed · client · compile"),
            )
            assertTrue(prompts.single().contains("jvm · any"))
        } finally {
            com.intellij.openapi.ui.TestDialogManager
                .setTestInputDialog(restored)
        }
    }

    fun testCompatibilityDestinationCannotBeCopiedIntoANativeBuildOnlyRequest() {
        val consoles = capture()
        nativeExchange("build") {
            val request = decode<WorkflowInput<BuildRequest>>(it).input
            assertEquals(build, request.declaredAction)
            assertNull(request.destinationId)
            CompletableFuture.completedFuture(reply(BuildOutput(request, null, emptyList(), false, emptyList())))
        }
        val local = destination.copy(id = "local-desktop", kind = "local")
        withReview({ note ->
            assertFalse(note.contains("Destination · local-desktop"))
            Messages.YES
        }) { invoke(IntellijExecutionAction.PACKAGE_GAME, candidate.copy(destination = local)) }
        assertTrue(consoleText(consoles.single()).contains(build.id))
    }

    fun testReviewedBuildPrintsEachReceiptOnceWhenProgressAndCompletionRepeatIt() {
        val consoles = capture()
        nativeExchange("build") {
            val command = decode<WorkflowInput<BuildRequest>>(it)
            val requested = command.input
            assertEquals(build, requested.declaredAction)
            val repeated =
                SargaProgress(
                    "build-output",
                    90,
                    listOf(receipt, receipt),
                    emptyList(),
                    null,
                    OperationPhase.REUSED,
                    "receipt-progress",
                )
            assertTrue(requests.progress(command.progressToken, repeated))
            CompletableFuture.completedFuture(
                reply(BuildOutput(requested, null, listOf(receipt, receipt), true, emptyList())),
            )
        }
        withReview({ Messages.YES }) { invoke(IntellijExecutionAction.PACKAGE_GAME) }
        val text = consoleText(consoles.single())
        assertEquals(1, text.lines().count { it.endsWith(receipt.uri.toString()) })
        assertTrue(text.contains("Build reused · 90%"))
        assertTrue(text.contains("Build output without a launch entry · reused"))
    }

    fun testStopBeforeStartPassesTheExactReviewedSdkSnapshotToThePackagedDebugger() =
        withLocalDebugRequest { request, localRun ->
            val owner = request.launch.target
            val invalidStop =
                aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot(
                    localRun,
                    "running",
                    1,
                    caps,
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    "invalid-stop",
                )
            nativeReply("launchDebug", invalidStop) { body ->
                val input = body.asJsonObject.getAsJsonObject("input")
                val reviewed = decode<BuildRunRequest>(input.get("request"))
                assertEquals(request.build, reviewed.build)
                assertEquals(request.launch, reviewed.launch)
                assertEquals("debug.launch", reviewed.debugGrant?.action)
                assertEquals(localRun.role, input.get("role").asString)
            }
            val session = openReviewedDebug(request, DebugStartup.STOP_BEFORE_START)
            assertTrue(controls.activeRuns(owner).contains(localRun))
            awaitDebugDiagnostic(session, "Select the approved configuration stop.")
        }

    fun testAttachAfterStartUsesOnlyTheRequestedRoleFromTheAdmittedSdkOperation() =
        withLocalDebugRequest { request, localRun ->
            val owner = request.launch.target
            val other = localRun.copy(id = "sibling", role = "server")
            val reviewed =
                localRun.copy(
                    processId = "",
                    sdkReview =
                        aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview(
                            "headless-fixture",
                            "generation",
                            "sdk",
                            owner.graphFingerprint,
                            "build",
                            "review",
                            localRun.build.identity,
                        ),
                )
            nativeExchange("buildAndRun") { body ->
                val operation = decode<WorkflowInput<BuildRunRequest>>(body)
                assertEquals(request.launch, operation.input.launch)
                assertEquals("debug.attach", operation.input.debugGrant?.action)
                val ready = session(operation.input, listOf(other, reviewed))
                assertTrue(
                    requests.progress(
                        operation.progressToken,
                        SargaProgress(
                            "ready",
                            100,
                            emptyList(),
                            emptyList(),
                            wireJson.toJsonTree(ready),
                            OperationPhase.RUNNING,
                            "debug-ready",
                        ),
                    ),
                )
                CompletableFuture.completedFuture(reply(ready.copy(phase = OperationPhase.COMPLETED)))
            }
            val session = openReviewedDebug(request, DebugStartup.ATTACH_AFTER_START)
            assertTrue(session.sessionName.contains("client"))
            assertFalse(session.sessionName.contains("server"))
            awaitDebugDiagnostic(session, "Approve the exact run, build and debugger context.")
        }

    private fun withLocalDebugRequest(exercise: (BuildRunRequest, RunRef) -> Unit) {
        val consoles = capture()
        val scratch =
            java.nio.file.Files
                .createTempDirectory("sarga-intellij-debug-review-")
                .toRealPath()
        val manager =
            com.intellij.xdebugger.XDebuggerManager
                .getInstance(project)
        val before = manager.debugSessions.toSet()
        try {
            val owner = target.copy(workspace = workspace.copy(root = scratch.toUri()))
            val saved = receipt.copy(uri = scratch.resolve("Course.app").toUri(), target = owner)
            val access =
                IntellijPreparedEntry(
                    owner,
                    build,
                    destination,
                    IntellijRunSelection.LaunchInputs("client", ":course-play"),
                )
            val request =
                withReview({ Messages.YES }) {
                    checkNotNull(interact { IntellijRunSelection(requests).reviewEntry(access, emptyList()) })
                }
            exercise(request, run.copy(build = saved))
        } finally {
            manager.debugSessions.filter { it !in before }.forEach { it.stop() }
            consoles.forEach(Disposer::dispose)
            java.nio.file.Files
                .delete(scratch)
        }
    }

    private fun openReviewedDebug(
        request: BuildRunRequest,
        mode: DebugStartup,
    ): com.intellij.xdebugger.XDebugSession {
        val manager =
            com.intellij.xdebugger.XDebuggerManager
                .getInstance(project)
        val before = manager.debugSessions.toSet()
        return withReview({ Messages.YES }) {
            interact(18_000) {
                val started = controls.debugEntry(request, mode) {}
                assertTrue(started)
                manager.debugSessions.single { it !in before }
            }
        }
    }

    private fun awaitDebugDiagnostic(
        session: com.intellij.xdebugger.XDebugSession,
        diagnostic: String,
    ) {
        val manager =
            com.intellij.xdebugger.XDebuggerManager
                .getInstance(project)
        val native = session as com.intellij.xdebugger.impl.XDebugSessionImpl
        var tab: com.intellij.xdebugger.impl.ui.XDebugSessionTab? = null
        native.runWhenTabReady { tab = it }
        try {
            interact(20_000) {
                withTimeout(15_000) {
                    var complete = false
                    while (!complete) {
                        complete =
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.EDT) {
                                val console = session.consoleView as ConsoleViewImpl
                                console.flushDeferredText()
                                console.editor
                                    ?.document
                                    ?.text
                                    .orEmpty()
                                    .contains(diagnostic) &&
                                    session !in manager.debugSessions
                            }
                        if (!complete) kotlinx.coroutines.delay(20)
                    }
                }
            }
        } finally {
            tab?.let { current ->
                val executor =
                    com.intellij.execution.executors.DefaultDebugExecutor
                        .getDebugExecutorInstance()
                val contents =
                    com.intellij.execution.ui.RunContentManager
                        .getInstance(project)
                val removed = current.runContentDescriptor?.let { contents.removeRunContent(executor, it) }
                if (removed != true) Disposer.dispose(current)
            }
            val console = session.consoleView as? ConsoleViewImpl
            if (console?.editor != null) Disposer.dispose(console)
        }
    }

    private fun recordTwoRoles() {
        options()
        nativeExchange("buildAndRun") {
            val request = decode<WorkflowInput<BuildRunRequest>>(it).input
            CompletableFuture.completedFuture(reply(session(request, listOf(run, server))))
        }
        withReview({ Messages.YES }) { invoke(IntellijExecutionAction.RUN_GAME) }
    }

    private fun consoleText(descriptor: RunContentDescriptor): String {
        val console = descriptor.executionConsole as ConsoleViewImpl
        console.flushDeferredText()
        return checkNotNull(console.editor).document.text
    }

    private fun currentProject(active: Boolean = true) {
        val model = TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), caps)
        nativeRead(
            "openProject",
            ProjectSnapshot(
                workspace,
                target.dialect,
                listOf(model),
                target.takeIf {
                    active
                },
                emptyList(),
            ),
        ) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
    }

    private fun standaloneOptions() {
        nativeRead("destinationOptions", listOf(destination)) {
            assertEquals(RunDestinationQuery(target, null), decode<RunDestinationQuery>(it))
        }
        select("Sarga Run Destination") { labels -> labels.single().also { assertTrue(it.startsWith(destination.id)) } }
        nativeRead("destinationBuildActions", listOf(build)) {
            assertEquals(DestinationBuildQuery(target, destination.id), decode<DestinationBuildQuery>(it))
        }
        select("Sarga Build Action") { labels -> labels.single() }
    }

    private fun session(
        request: BuildRunRequest,
        roles: List<RunRef>,
    ) = RunSession(
        "course-session",
        LaunchPlan(request.launch, destination, receipt, emptyList()),
        roles,
        OperationPhase.RUNNING,
        emptyList(),
        readiness = "ready",
    )

    private fun workflow(run: RunRef): IntellijWorkflowChoice =
        decode(
            wireJson.toJsonTree(
                mapOf(
                    "run" to run,
                    "artefacts" to emptyList<ArtefactRef>(),
                    "logUris" to emptyList<URI>(),
                ),
            ),
        )

    private fun checkRun(request: BuildRunRequest) {
        assertEquals(target, request.build.target)
        assertEquals(build, request.build.declaredAction)
        assertEquals(build.id, request.build.grant.action)
        assertEquals("client", request.build.role)
        assertEquals(destination.id, request.build.destinationId)
        assertEquals(destination.id, request.launch.destinationId)
        assertEquals(":course-play", request.launch.entry)
        assertEquals(listOf("client"), request.launch.roles)
    }

    private fun options(actions: List<BuildAction> = listOf(build)) {
        nativeRead("destinationOptions", listOf(destination)) {
            assertEquals(
                RunDestinationQuery(target, null, entry = ":course-play", role = "client"),
                decode<RunDestinationQuery>(it),
            )
        }
        nativeRead("destinationBuildActions", actions) {
            assertEquals(DestinationBuildQuery(target, destination.id), decode<DestinationBuildQuery>(it))
        }
    }

    private fun capture(): MutableList<RunContentDescriptor> =
        mutableListOf<RunContentDescriptor>().also { consoles -> captureRunConsoles { consoles += it } }

    private fun invoke(
        action: IntellijExecutionAction,
        choice: IntellijActionCandidate = candidate,
    ) {
        interact { controls.contextual(action, scope, choice, anchor) }
    }

    private fun failed(
        action: IntellijExecutionAction,
        choice: IntellijActionCandidate = candidate,
    ): String? =
        interact { runCatching { controls.contextual(action, scope, choice, anchor) }.exceptionOrNull()?.message }
}
