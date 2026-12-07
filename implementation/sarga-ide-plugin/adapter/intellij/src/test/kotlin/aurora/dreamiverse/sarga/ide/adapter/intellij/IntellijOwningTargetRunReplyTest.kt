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
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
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
