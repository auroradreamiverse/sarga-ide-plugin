package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijRunControlsTest : IntellijSdkPlatformTestCase() {
    private val controls get() = project.service<IntellijRunDebugViews>()
    private val root = URI("file:///course/")
    private val target =
        TargetRef(
            WorkspaceRef("course", root, 6),
            ":course",
            "course",
            "sarga-main",
            "course-graph",
            SourceDialect.KOTLIN,
        )
    private val errorDiagnostic by lazy {
        Diagnostic("UNREAL_BUILD_FAILED", "error", "Cooking Beacon failed.", null, null, null)
    }

    fun testOperationWithNoEventExplainsWhatItIsWaitingFor() {
        val console = presentProgress()
        assertEquals("Sarga operation course-build", console.displayName)
        assertEquals("Waiting for the first SDK progress event.", console.output().trim())
    }

    fun testOperationProgressShowsTheReportedStageAndPercent() {
        val console = presentProgress("cook", OperationPhase.RUNNING, 64)
        assertEquals("cook · 64%", console.output().trim())
    }

    fun testCompletedBuildStageShowsThePublishedReceiptAndDiagnostic() {
        val output = receipt("Course.uproject", "course-descriptor", "sarga.unreal.project")
        val warning =
            errorDiagnostic.copy(
                code = "UNREAL_PLUGIN_OPTIONAL",
                severity = "warning",
                message = "Geometry Script is optional.",
            )
        val console = presentProgress("build-output", OperationPhase.COMPLETED, 100, listOf(output), listOf(warning))
        assertEquals(
            listOf(
                "Build completed · 100%",
                "${output.format} · ${output.identity} · ${output.uri}",
                "${warning.code} · ${warning.message}",
            ),
            console.output().trim().lines(),
        )
    }

    fun testReusedBuildStageUsesReuseLabelAndKeepsTheExactReceipt() {
        val retained = receipt("Course.uproject", "retained-course-descriptor", "sarga.unreal.project")
        val console = presentProgress("build-output", OperationPhase.REUSED, outputs = listOf(retained))
        assertEquals(
            listOf("Build reused", "${retained.format} · ${retained.identity} · ${retained.uri}"),
            console.output().trim().lines(),
        )
    }

    fun testFailedOperationKeepsTheSdkDiagnosticCodeAndMessage() {
        val console = presentProgress("cook", OperationPhase.FAILED, diagnostics = listOf(errorDiagnostic))
        assertEquals(
            listOf("cook", "${errorDiagnostic.code} · ${errorDiagnostic.message}"),
            console.output().trim().lines(),
        )
    }

    fun testCancelledOperationKeepsPreviousOutputWithoutClaimingTheBuildCompleted() {
        val partial = receipt("Cook.log", "partial-cook-log", "text")
        val console =
            presentProgress(
                "cancelled",
                OperationPhase.CANCELLED,
                outputs = listOf(partial),
                diagnostics = listOf(errorDiagnostic),
            )
        assertEquals(
            listOf(
                "cancelled",
                "text · ${partial.identity} · ${partial.uri}",
                "${errorDiagnostic.code} · ${errorDiagnostic.message}",
            ),
            console.output().trim().lines(),
        )
    }

    fun testOperationLogsDeduplicateTheSameUriAcrossLiveLogsAndReceipts() {
        val archive = receipt("Cook.log", "cook-log", "text")
        val live = URI("sarga://operations/course-build/streams/cook")
        val consoles = captureConsoles()
        val active = IntellijActiveWorkflow("course-build", target.workspace, null)
        invoke(
            IntellijExecutionAction.OPERATION_LOGS,
            candidate(
                workflow =
                    workflow(
                        active = active,
                        logs = listOf(live, archive.uri, live),
                        artefacts = listOf(archive),
                    ),
            ),
        )
        val console = consoles.single()
        assertEquals("Sarga logs · course-build", console.displayName)
        assertEquals(listOf(live.toString(), archive.uri.toString()), console.output().trim().lines())
    }

    fun testUnpreparedTargetCannotCancelAnOperationOrOpenAConsole() {
        val consoles = captureConsoles()
        val choice =
            candidate(workflow = workflow(active = IntellijActiveWorkflow("course-build", target.workspace, null)))
        assertEquals(
            "Prepare the selected Sarga target before continuing.",
            failure(IntellijExecutionAction.CANCEL, choice.copy(requiresGradlePreparation = true)),
        )
        assertEmpty(consoles)
    }

    fun testSdkActionDiagnosticIsShownBeforeOpeningOperationLogs() {
        val consoles = captureConsoles()
        val problem =
            errorDiagnostic.copy(
                code = "IDE_OPERATION_EXPIRED",
                message = "The selected build no longer has live logs.",
            )
        assertEquals(
            problem.description(),
            failure(IntellijExecutionAction.OPERATION_LOGS, candidate().copy(diagnostic = problem)),
        )
        assertEmpty(consoles)
    }

    fun testRunControlRequiresAnExactRoleAndOwningTarget() {
        val active = reviewedRun()
        assertEquals(
            "Select the target that owns this Sarga action.",
            failure(IntellijExecutionAction.STOP, candidate(owner = null)),
        )
        assertEquals(
            "Select the exact Sarga run and role for this action.",
            failure(IntellijExecutionAction.ATTACH, candidate()),
        )
        assertEquals(
            "The selected run belongs to a different Sarga target.",
            failure(IntellijExecutionAction.DETACH, candidate(target.copy(target = "server"), workflow(run = active))),
        )
        assertEmpty(controls.activeRuns(target))
    }

    fun testDeclinedAttachShowsTheNativeRoleWorldAndProcessWithoutStartingDebugging() {
        val active =
            reviewedRun().copy(
                nativeBinding = SdkRuntimeBinding("course-build", "desktop-packaged", "client", "BeaconCourse"),
            )
        val consoles = captureConsoles()
        val messages =
            review(Messages.NO) { invoke(IntellijExecutionAction.ATTACH, candidate(workflow = workflow(run = active))) }
        assertEquals(listOf("Attach to client · desktop-packaged · BeaconCourse · process 542?"), messages)
        assertEmpty(consoles)
    }

    fun testDeclinedRestartShowsTheExactSavedBuildAndDoesNotStartIt() {
        val active = reviewedRun()
        val consoles = captureConsoles()
        val messages =
            review(
                Messages.NO,
            ) { invoke(IntellijExecutionAction.RESTART, candidate(workflow = workflow(run = active))) }
        assertEquals(listOf("Rerun ${active.build.identity} on editor · desktop-packaged · process 542?"), messages)
        assertEmpty(consoles)
        assertEmpty(controls.activeRuns(target))
    }

    fun testDeclinedStopBeforeStartupDoesNotStartOrRevalidateThePreparedEntry() {
        declineDebugReview(DebugStartup.STOP_BEFORE_START, "Stop before game starts")
    }

    fun testDeclinedAttachAfterStartupDoesNotStartOrRevalidateThePreparedEntry() {
        declineDebugReview(DebugStartup.ATTACH_AFTER_START, "Attach after startup")
    }

    fun testSdkDestinationPreferenceStaysWithTheOwningWorkspaceModuleAndTarget() {
        val owner = declaredCourseTarget()
        val choice = candidate(owner).copy(role = "editor", entryId = ":course-play")
        select("Sarga Run Destination") { labels -> labels.single { it.startsWith("desktop-packaged ·") } }
        val messages = review(Messages.OK) { invoke(IntellijExecutionAction.DESTINATION, choice) }
        assertEquals(listOf("Selected desktop-packaged for ${owner.module} · ${owner.target}."), messages)
        assertEquals("desktop-packaged", controls.configuredDestination(owner))
        assertEquals("", controls.configuredDestination(owner.copy(target = "server")))
        assertEquals("", controls.configuredDestination(owner.copy(module = ":other-module")))
        val otherWorkspace = owner.workspace.copy(root = root.resolve("other/"))
        assertEquals("", controls.configuredDestination(owner.copy(workspace = otherWorkspace)))
    }

    fun testCancellingDestinationReviewPreservesTheCurrentPreference() {
        val owner = declaredCourseTarget()
        val before = controls.configuredDestination(owner)
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("desktop-packaged ·") }
        }
        val messages =
            review(Messages.OK) {
                invoke(
                    IntellijExecutionAction.DESTINATION,
                    candidate(owner).copy(role = "editor", entryId = ":course-play"),
                )
            }
        assertEmpty(messages)
        assertEquals(before, controls.configuredDestination(owner))
    }

    fun testBuildRejectsAnEditedSourceAfterReviewBeforePublishingADescriptor() =
        withCourse { owner ->
            val action =
                interact { requests.read { it.buildActions(owner) } }.single {
                    it.id ==
                        "unreal-generate-course"
                }
            val source = owner.workspace.root.resolve("src/main/sarga/Course.sarga")
            val document = EditorFactory.getInstance().createDocument("course(\"Changed\")")
            val range = Range(0, 0)
            val snapshot = SourceSpan(source, 1, range)
            val anchor =
                IntellijActionAnchor(
                    null,
                    null,
                    owner.workspace,
                    IntellijActionSource(
                        document,
                        document.modificationStamp - 1,
                        range,
                    ),
                )
            val scope = IntellijActionScope(owner.workspace, source, snapshot, owner.module, owner)
            val choice = candidate(owner).copy(buildAction = action)
            val consoles = captureConsoles()
            val before = interact { readSavedArtefacts(requests, owner) }.map { it.ref }.toSet()
            val messages =
                review(Messages.YES) {
                    val error =
                        interact {
                            runCatching {
                                controls.contextual(
                                    IntellijExecutionAction.BUILD,
                                    scope,
                                    choice,
                                    anchor,
                                )
                            }
                        }
                    assertEquals(
                        "The authored entry or SDK action changed. Review the current Sarga action again.",
                        error.exceptionOrNull()?.message,
                    )
                }
            assertTrue(messages.single().contains(action.inputRevision))
            assertEmpty(consoles)
            assertEquals(before, interact { readSavedArtefacts(requests, owner) }.map { it.ref }.toSet())
        }

    fun testApprovedBuildShowsTheExactPublishedDescriptorWithoutLaunchingAnything() =
        withCourse { owner ->
            val action =
                interact { requests.read { it.buildActions(owner) } }.single {
                    it.id ==
                        "unreal-generate-course"
                }
            val consoles = captureConsoles()
            val role = action.roles.first()
            val before = interact { readSavedArtefacts(requests, owner) }.map { it.ref }.toSet()
            val messages = review(Messages.YES) { interact(180_000) { controls.build(owner, action, role) } }
            val produced = interact { readSavedArtefacts(requests, owner) }.map { it.ref }.filterNot(before::contains)
            val descriptor = produced.single { it.uri.path.endsWith("/Course.uproject") }
            assertTrue(messages.single().contains("Role · $role"))
            assertTrue(Files.isRegularFile(Path.of(descriptor.uri)))
            assertNotNull(descriptor.receiptId)
            val console = consoles.single()
            assertEquals("Build course", console.displayName)
            val lines = console.output().trim().lines()
            assertEquals(1, lines.count { it == "${descriptor.format} · ${descriptor.identity} · ${descriptor.uri}" })
            assertTrue(lines.any { it == "Build output without a launch entry · completed · $role · ${action.id}" })
            assertEmpty(controls.activeOperations(owner))
            assertEmpty(controls.activeRuns(owner))
        }

    fun testCancellingAnExpiredOperationReportsTheSdkSessionScope() {
        val consoles = captureConsoles()
        val expired = IntellijActiveWorkflow("expired-course-build", target.workspace, null)
        val issue = failure(IntellijExecutionAction.CANCEL, candidate(workflow = workflow(active = expired)))
        assertEquals("operation.unavailable: Select an active operation from this editor session.", issue)
        assertEmpty(consoles)
    }

    fun testOperationProgressUsesItsOwnOperationIdWithoutAnOwningTarget() {
        val consoles = captureConsoles()
        val stage = IntellijActiveProgress(8, "resolving plan", OperationPhase.RUNNING, 0, emptyList(), emptyList())
        val active = IntellijActiveWorkflow("course-plan-resolution", target.workspace, stage)
        invoke(IntellijExecutionAction.PROGRESS, candidate(owner = null, workflow = workflow(active = active)))
        val console = consoles.single()
        assertEquals("Sarga operation course-plan-resolution", console.displayName)
        assertEquals("resolving plan · 0%", console.output().trim())
    }

    fun testProgressCannotOpenAConsoleForAnUnboundActiveOperation() {
        val consoles = captureConsoles()
        assertNotNull(failure(IntellijExecutionAction.PROGRESS, candidate(workflow = workflow())))
        assertEmpty(consoles)
    }

    fun testLogsWithoutASelectedRunRetainOnlyTheSelectedOperationsLocations() {
        val consoles = captureConsoles()
        val live = URI("sarga://operations/course-build/streams/compile")
        val exported = receipt("beacon-build.txt", "compile-log", "text")
        val active = IntellijActiveWorkflow("course-build", target.workspace, null)
        invoke(
            IntellijExecutionAction.OPERATION_LOGS,
            candidate(
                owner = null,
                workflow = workflow(active = active, logs = listOf(live), artefacts = listOf(exported)),
            ),
        )
        val console = consoles.single()
        assertEquals("Sarga logs · course-build", console.displayName)
        assertEquals(listOf(live.toString(), exported.uri.toString()), console.output().trim().lines())
    }

    fun testUnboundArchivedRunCannotStartAnAttachReview() {
        val run = reviewedRun().let { it.copy(build = it.build.copy(target = null)) }
        val messages =
            review(Messages.NO) {
                assertEquals(
                    "The selected run belongs to a different Sarga target.",
                    failure(IntellijExecutionAction.ATTACH, candidate(workflow = workflow(run = run))),
                )
            }
        assertEmpty(messages)
        assertEmpty(controls.activeRuns(target))
    }

    fun testRunSelectionKeepsLegacyCompileAndReviewedGradleTasksDistinct() {
        val input = IntellijRunSelection(requests)
        val device =
            RunDestination(
                "local-desktop",
                "macos",
                "local",
                "current",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "course-capabilities"),
            )
        for ((configured, action, platform, abi) in listOf(
            listOf("", "compile", "jvm", "any"),
            listOf("compile", "compile", "jvm", "any"),
            listOf(":course:prepare", ":course:prepare", "macos", "arm64"),
            listOf(":course:verify", ":course:verify", "macos", "arm64"),
        )) {
            var pending: BuildRequest? = null
            val prompts =
                review(Messages.YES) {
                    pending = interact { input.buildRequest(target, device, configured) }
                }
            val reviewed = checkNotNull(pending)
            assertEquals(action, reviewed.action)
            assertEquals(platform, reviewed.platform)
            assertEquals(abi, reviewed.architecture)
            assertEquals(target, reviewed.target)
            assertTrue(prompts.single().contains("$action for $platform · $abi?"))
        }
        for (invalid in listOf("assemble", "run :course", "./gradlew test", " Compile")) {
            val failure = interact { runCatching { input.buildRequest(target, device, invalid) }.exceptionOrNull() }
            assertEquals(invalid, "Enter compile or a declared Gradle task path.", failure?.message)
        }
    }

    fun testRunSelectionValidatesTheRoleAndEntryFromAMultiEntryArchive() {
        val selection = IntellijRunSelection(requests)
        val archive = courseLaunchArchive()
        for (role in listOf("editor", "client", "dedicated-server")) {
            for (entry in listOf(":course-play", ":course-review")) {
                assertEquals(
                    IntellijRunSelection.LaunchInputs(role, entry),
                    interact { selection.launchInputs(archive, role, selectedEntry = entry) },
                )
            }
        }
        for (role in listOf("console", "server", "editor-outdated")) {
            val failure =
                interact {
                    runCatching {
                        selection.launchInputs(
                            archive,
                            role,
                            selectedEntry = ":course-play",
                        )
                    }.exceptionOrNull()
                }
            assertEquals(role, "Choose a role offered by the SDK build.", failure?.message)
        }
        for (entry in listOf(":removed-entry", ":untested", ":course-play/alternate")) {
            val failure =
                interact {
                    runCatching {
                        selection.launchInputs(
                            archive,
                            "editor",
                            selectedEntry = entry,
                        )
                    }.exceptionOrNull()
                }
            assertEquals(entry, "Choose an entry offered by the saved SDK build.", failure?.message)
        }
    }

    fun testRunSelectionKeepsRoleAndEntryPickerCancellationIndependent() {
        val selection = IntellijRunSelection(requests)
        val archive = courseLaunchArchive()
        for (role in listOf("editor", "client", "dedicated-server")) {
            select("Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single { it == role } }
            assertNull(interact { selection.launchInputs(archive) })
            select("Launch Entry", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
            assertNull(interact { selection.launchInputs(archive, role) })
        }
    }

    fun testReviewedLaunchRequestKeepsItsArchiveAndExactArgumentsWithoutStartingIt() {
        val selection = IntellijRunSelection(requests)
        val archive = courseLaunchArchive()
        val destination =
            RunDestination(
                "desktop-packaged",
                "macos",
                "local",
                "5.8.4",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "course-capabilities"),
                acceptsArguments = true,
            )
        val args = listOf("-log", "-windowed", "-Name=Course Preview")
        for (role in listOf("editor", "client", "dedicated-server")) {
            for (entry in listOf(":course-play", ":course-review")) {
                var reviewed: LaunchRequest? = null
                val approvals =
                    review(Messages.YES) {
                        reviewed =
                            interact {
                                selection.launch(
                                    target,
                                    destination,
                                    archive,
                                    inputs = IntellijRunSelection.LaunchInputs(role, entry),
                                    arguments = args,
                                )
                            }
                    }
                val request = checkNotNull(reviewed)
                assertEquals(archive, request.build)
                assertEquals(destination.id, request.destinationId)
                assertEquals(entry, request.entry)
                assertEquals(listOf(role), request.roles)
                assertEquals(args, request.arguments)
                val lines = approvals.single().lines()
                assertTrue(lines.containsAll(listOf(entry, role, destination.id, archive.identity)))
            }
        }
    }

    fun testTypedLaunchWithoutASavedReceiptUsesTheSelectedTargetVariantAndDefaultRole() {
        val destination =
            RunDestination(
                "local-desktop",
                "macos",
                "local",
                "current",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "course"),
            )
        val selection = IntellijRunSelection(requests)
        val old = TestDialogManager.setTestInputDialog { "  client  " }
        try {
            var pending: LaunchRequest? = null
            val approvals = review(Messages.YES) { pending = interact { selection.launch(target, destination) } }
            val reviewed = checkNotNull(pending)
            assertEquals(target.target, reviewed.variant)
            assertEquals(listOf("client"), reviewed.roles)
            assertEquals(destination.id, reviewed.destinationId)
            assertNull(reviewed.build)
            assertNull(reviewed.entry)
            assertTrue(approvals.single().lines().contains("client"))
        } finally {
            TestDialogManager.setTestInputDialog(old)
        }
    }

    private fun courseLaunchArchive(): ArtefactRef =
        receipt("Course.app", "saved-course", "sarga.unreal.package").copy(
            launch =
                LaunchArtefact(
                    listOf(":course-play", ":course-review"),
                    listOf("editor", "client", "dedicated-server"),
                    "development",
                    "unreal-editor",
                ),
        )

    private val snapshotControls by lazy { IntellijRunDebugViews(project) }

    fun testRuntimeSnapshotPinsNativeProcessesAndReportsReadinessOnTheExistingConsole() {
        val console = snapshotConsole()
        val native =
            reviewedRun().copy(
                nativeBinding = SdkRuntimeBinding("signed-build", "desktop-packaged", "client", "BeaconCourse"),
            )
        val running = runtimeSnapshot(listOf(native)).copy(nativeState = "launched", readiness = "world-ready")
        record(console, running)
        assertEquals(listOf(native), snapshotControls.activeRuns(target))
        val text = console.output()
        assertTrue(text.contains("Process started · client · desktop-packaged · BeaconCourse · process 542"))
        assertTrue(text.contains("Runtime state · launched"))
        assertTrue(text.contains("Runtime readiness · world-ready"))
        assertTrue(text.contains("View Run Results · editor"))
    }

    fun testRepeatedRuntimeSnapshotsDoNotDuplicateAlreadyKnownProcessAndInstallReceipt() {
        val console = snapshotConsole()
        val live = reviewedRun()
        val install =
            InstallReceipt(
                "course-install",
                checkNotNull(live.build.receiptId),
                live.build.identity,
                ":course-play",
                live.role,
                live.destinationId,
                "com.aurora.course",
                "desktop-host",
            )
        val running = runtimeSnapshot(listOf(live)).copy(installReceiptId = install.receiptId, installation = install)
        repeat(3) { record(console, running) }
        val text = console.output()
        assertEquals(1, text.lineSequence().count { it.startsWith("Process started") })
        assertEquals(1, text.lineSequence().count { it.startsWith("Install receipt") })
        assertTrue(
            text.contains("Install receipt · course-install · com.aurora.course · desktop-host · desktop-packaged"),
        )
    }

    fun testASeparateRuntimeInstallationDoesNotReplaceThePreviousConsoleEvidence() {
        val console = snapshotConsole()
        val running = runtimeSnapshot(listOf(reviewedRun()))
        for (receipt in listOf("first-install", "reinstall-after-device-restart")) {
            record(console, running.copy(installReceiptId = receipt))
        }
        val text = console.output()
        assertTrue(
            text.lines().containsAll(
                listOf("Install receipt · first-install", "Install receipt · reinstall-after-device-restart"),
            ),
        )
        assertEquals(1, text.lineSequence().count { it.startsWith("Process started") })
    }

    fun testRuntimeSnapshotDistinguishesOneRolesLogFromSharedSessionLogs() {
        val client = reviewedRun().copy(role = "client")
        val server = reviewedRun().copy(role = "dedicated-server", processId = "543")
        val nativeLog = receipt("Course.log", "retained-course-log", "sarga-unreal-log")
        val liveLog = URI("file:///course/logs/live.log")
        val console = snapshotConsole()
        record(console, runtimeSnapshot(listOf(client)).copy(logs = listOf(nativeLog)))
        val single = console.output()
        assertTrue(single.contains("Runtime logs · client"))
        assertFalse(single.contains("Shared runtime logs"))
        assertTrue(single.contains(nativeLog.identity))
        record(console, runtimeSnapshot(listOf(client, server)).copy(liveLogs = listOf(liveLog)))
        val shared = console.output()
        assertTrue(shared.contains("Shared runtime logs · client, dedicated-server"))
        assertTrue(shared.contains(liveLog.toString()))
        assertEquals(listOf(client, server), snapshotControls.activeRuns(target))
    }

    fun testActiveRuntimeRolesAreScopedByWorkspaceModuleAndTargetAfterRefreshingTheOwner() {
        val console = snapshotConsole()
        val expected = reviewedRun()
        val otherWorkspace = target.copy(workspace = target.workspace.copy(root = URI("file:///course-variant/")))
        val otherModule = target.copy(module = ":tools")
        val otherTarget = target.copy(target = "preview")
        val distinct =
            listOf(otherWorkspace, otherModule, otherTarget).mapIndexed { index, owner ->
                expected.copy(
                    id = "sibling-$index",
                    build = expected.build.copy(target = owner),
                    processId = "external-$index",
                )
            }
        val unbound = expected.copy(id = "unknown", build = expected.build.copy(target = null))
        record(console, runtimeSnapshot(listOf(expected, unbound) + distinct))
        val refreshed =
            target.copy(
                workspace = target.workspace.copy(revision = target.workspace.revision + 1),
                graphFingerprint = "r7",
            )
        assertEquals(listOf(expected), snapshotControls.activeRuns(refreshed))
        for (run in distinct) assertEquals(listOf(run), snapshotControls.activeRuns(checkNotNull(run.build.target)))
    }

    fun testCompletedCancelledAndFailedRoleSnapshotsRemoveOnlyTheirExactActiveKey() {
        val console = snapshotConsole()
        val base = reviewedRun()
        val surviving = base.copy(role = "dedicated-server", processId = "624")
        val notices = mutableListOf<TargetRef>()
        project.messageBus.connect(testRootDisposable).subscribe(
            IntellijInventoryListener.TOPIC,
            object : IntellijInventoryListener {
                override fun activeRunsChanged(target: TargetRef) {
                    notices += target
                }
            },
        )
        record(console, runtimeSnapshot(listOf(surviving)))
        for (phase in listOf(OperationPhase.COMPLETED, OperationPhase.CANCELLED, OperationPhase.FAILED)) {
            record(console, runtimeSnapshot(listOf(base)))
            assertEquals(setOf(base, surviving), snapshotControls.activeRuns(target).toSet())
            record(console, runtimeSnapshot(listOf(base)).copy(phase = phase))
            assertEquals(listOf(surviving), snapshotControls.activeRuns(target))
            val notifications = notices.size
            record(console, runtimeSnapshot(listOf(base)).copy(phase = phase))
            assertEquals(notifications, notices.size)
        }
        assertEquals(7, notices.size)
        assertTrue(notices.all { it == target })
    }

    fun testRunInventoryShowsTheExactNativeEntryAndFallsBackToTheReportedRole() {
        val console = snapshotConsole()
        val withEntry = reviewedRun().copy(entryId = ":course-play", role = "client")
        val server = reviewedRun().copy(role = "dedicated-server", processId = "611")
        record(console, runtimeSnapshot(listOf(withEntry, server)))
        val inventory = IntellijProjectInventory(requests, snapshotControls)
        val rows = interact { inventory.entries(IntellijInventorySection.RUNS, target) }
        assertEquals(listOf(":course-play", "dedicated-server"), rows.map { it.title })
        assertEquals(listOf(withEntry, server), rows.map { (it.selection as IntellijInventorySelection.Run).run })
        assertTrue(rows[0].detail.orEmpty().contains("process 542"))
        assertTrue(rows[1].detail.orEmpty().contains("process 611"))
    }

    fun testGlobalAttachWithoutASelectedRunReportsNoEligibleRuntime() {
        val prompts = review(Messages.NO) { interact { controls.attach() } }
        assertEquals(listOf("Sarga returned no eligible selections."), prompts)
    }

    fun testGlobalStopWithoutASelectedRunDoesNotSendAnSdkStop() {
        val prompts = review(Messages.NO) { interact { controls.stop() } }
        assertEquals(listOf("Sarga returned no eligible selections."), prompts)
    }

    fun testGlobalRerunWithoutASelectedRunDoesNotAskForApproval() {
        val prompts = review(Messages.NO) { interact { controls.rerun() } }
        assertEquals(listOf("Sarga returned no eligible selections."), prompts)
    }

    fun testGlobalRuntimeCaptureRequiresSelectingAReportedRun() {
        val consoles = captureConsoles()
        val prompts = review(Messages.NO) { interact { controls.inspect(null, capture = true) } }
        assertEquals(listOf("Sarga returned no eligible selections."), prompts)
        assertEmpty(consoles)
    }

    fun testGlobalAttachOffersTheSelectedRolesAndStopsWithoutApprovalWhenDismissed() {
        val first = reviewedRun()
        val second = first.copy(id = "course-server", role = "server", processId = "543")
        val console = snapshotConsole()
        val initial = runtimeSnapshot(listOf(first, second))
        record(console, initial)
        val consoles = captureConsoles()
        select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(
                listOf("editor · desktop-packaged · process 542", "server · desktop-packaged · process 543"),
                labels,
            )
            labels.last()
        }
        val prompts = review(Messages.NO) { interact { snapshotControls.attach() } }
        assertEmpty(prompts)
        assertEquals(setOf(first, second), snapshotControls.activeRuns(target).toSet())
        assertEmpty(consoles)
    }

    fun testGlobalRerunApprovesOnlyTheSelectedArchivedRole() {
        val first = reviewedRun()
        val second = first.copy(id = "course-server", role = "server", processId = "543")
        val console = snapshotConsole()
        record(console, runtimeSnapshot(listOf(first, second)))
        select("Sarga Runtime Role") { labels ->
            labels.single { it.startsWith("server ·") }
        }
        val prompts = review(Messages.NO) { interact { snapshotControls.rerun() } }
        assertEquals(listOf("Rerun ${second.build.identity} on server · desktop-packaged · process 543?"), prompts)
        assertEquals(setOf(first, second), snapshotControls.activeRuns(target).toSet())
    }

    fun testGlobalStopLeavesTheOtherRuntimeRolesAvailableWhenSelectionIsCancelled() {
        val first = reviewedRun()
        val second = first.copy(id = "course-server", role = "server", processId = "543")
        val console = snapshotConsole()
        record(console, runtimeSnapshot(listOf(first, second)))
        select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("editor ·") }
        }
        val prompts = review(Messages.NO) { interact { snapshotControls.stop() } }
        assertEmpty(prompts)
        assertEquals(setOf(first, second), snapshotControls.activeRuns(target).toSet())
    }

    fun testGlobalInspectionDoesNotOpenViewsForAnUnselectedActiveRole() {
        val run = reviewedRun()
        val console = snapshotConsole()
        record(console, runtimeSnapshot(listOf(run)))
        val consoles = captureConsoles()
        select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("editor ·") }
        }
        val prompts = review(Messages.NO) { interact { snapshotControls.inspect(null, capture = false) } }
        assertEmpty(prompts)
        assertEmpty(consoles)
    }

    fun testResultsRequiresAnExactRoleAndItsSdkEvidence() {
        val consoles = captureConsoles()
        val candidates =
            listOf(
                workflow() to "Select the exact Sarga run role.",
                workflow(run = reviewedRun()) to "Sarga did not report Results for this run role.",
            )
        for ((request, message) in candidates) {
            val issue = interact { runCatching { controls.results(request) }.exceptionOrNull() }
            assertEquals(message, issue?.message)
        }
        assertEmpty(consoles)
    }

    fun testRuntimeCaptureRejectsAnUnboundActionBeforeInspectingOrPrompting() {
        val consoles = captureConsoles()
        val invalid = candidate()
        val prompts =
            review(Messages.NO) {
                val issue =
                    interact {
                        runCatching { controls.runtime("game.capture", invalid) }.exceptionOrNull()
                    }
                assertEquals("Select the exact Sarga runtime action.", issue?.message)
            }
        assertEmpty(prompts)
        assertEmpty(consoles)
    }

    private fun snapshotConsole(): RunContentDescriptor {
        val consoles = captureConsoles()
        interact { project.service<IntellijEvidenceViews>().console("Archived Course Runtime") }
        return consoles.single()
    }

    private fun record(
        console: RunContentDescriptor,
        event: RunSession,
    ) {
        val view = console.executionConsole as ConsoleViewImpl
        snapshotControls.recordSession(view, event)
    }

    private fun runtimeSnapshot(roles: List<RunRef>): RunSession {
        val run = roles.first()
        val destination =
            RunDestination(
                run.destinationId,
                "macos",
                "local",
                "5.8.4",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "course"),
            )
        val launch =
            LaunchRequest(
                target,
                run.build,
                run.destinationId,
                "development",
                run.entryId,
                null,
                emptyList(),
                roles.map { it.role },
                false,
                ActionGrant(target.workspace, "run", true, target.graphFingerprint, "reviewed course launch"),
            )
        val plan = LaunchPlan(launch, destination, run.build, emptyList())
        return RunSession(run.id, plan, roles, OperationPhase.RUNNING, emptyList())
    }

    private fun declineDebugReview(
        mode: DebugStartup,
        label: String,
    ) {
        val consoles = captureConsoles()
        val buildGrant =
            ActionGrant(target.workspace, "unreal-package-course", true, target.graphFingerprint, "reviewed-build")
        val launchGrant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "reviewed-launch")
        val build =
            BuildRequest(target, "development", "editor", "macos", "arm64", null, "unreal-package-course", buildGrant)
        val launch =
            LaunchRequest(
                target,
                null,
                "desktop-packaged",
                "development",
                ":course-play",
                null,
                emptyList(),
                listOf("editor"),
                true,
                launchGrant,
            )
        val messages =
            review(Messages.NO) {
                val started =
                    interact {
                        controls.debugEntry(
                            BuildRunRequest(build, launch),
                            mode,
                        ) { error("Unapproved action revalidated") }
                    }
                assertFalse(started)
            }
        assertEquals(
            listOf("$label?\ncourse · desktop-packaged · editor · :course-play · unreal-package-course"),
            messages,
        )
        assertEmpty(consoles)
        assertEmpty(controls.activeRuns(target))
    }

    private fun declaredCourseTarget(): TargetRef {
        val root = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        return snapshot.targets.single { it.ref.target == "course" }.ref
    }

    private fun withCourse(exercise: (TargetRef) -> Unit) {
        val inputs = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-course-build-").toRealPath()
        try {
            copyCourseFixtureWithPlans(inputs, scratch)
            val course = importedProject(scratch, "course").targets.single { it.ref.target == "course" }.ref
            exercise(course)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun captureConsoles(): List<RunContentDescriptor> =
        mutableListOf<RunContentDescriptor>().also { consoles -> captureRunConsoles { consoles.add(it) } }

    private fun presentProgress(
        stage: String? = null,
        phase: OperationPhase = OperationPhase.QUEUED,
        percent: Int? = null,
        outputs: List<ArtefactRef> = emptyList(),
        diagnostics: List<Diagnostic> = emptyList(),
    ): RunContentDescriptor {
        val consoles = captureConsoles()
        val progress = stage?.let { IntellijActiveProgress(4, it, phase, percent, outputs, diagnostics) }
        val active = IntellijActiveWorkflow("course-build", target.workspace, progress)
        invoke(IntellijExecutionAction.PROGRESS, candidate(workflow = workflow(active = active)))
        return consoles.single()
    }

    private fun RunContentDescriptor.output(): String =
        (executionConsole as ConsoleViewImpl).let { console ->
            console.flushDeferredText()
            checkNotNull(console.editor).document.text
        }

    private fun review(
        answer: Int,
        exercise: () -> Unit,
    ): List<String> {
        val messages = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                messages.add(message)
                answer
            }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        return messages
    }

    private fun failure(
        action: IntellijExecutionAction,
        choice: IntellijActionCandidate,
    ): String? = interact { runCatching { dispatch(action, choice) }.exceptionOrNull()?.message }

    private fun invoke(
        action: IntellijExecutionAction,
        choice: IntellijActionCandidate,
    ) {
        interact { dispatch(action, choice) }
    }

    private suspend fun dispatch(
        action: IntellijExecutionAction,
        choice: IntellijActionCandidate,
    ) {
        val workspace = choice.target?.workspace ?: target.workspace
        val scope = IntellijActionScope(workspace, null, null, choice.target?.module, choice.target)
        controls.contextual(action, scope, choice, IntellijActionAnchor(null, null, workspace))
    }

    private fun candidate(
        owner: TargetRef? = target,
        workflow: IntellijWorkflowChoice? = null,
    ): IntellijActionCandidate =
        IntellijActionCandidate(
            "Course workflow",
            owner,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            workflow,
            null,
        )

    private fun workflow(
        run: RunRef? = null,
        active: IntellijActiveWorkflow? = null,
        logs: List<URI> = emptyList(),
        artefacts: List<ArtefactRef> = emptyList(),
    ): IntellijWorkflowChoice =
        IntellijWorkflowChoice(
            null,
            null,
            null,
            null,
            null,
            null,
            run,
            null,
            null,
            active,
            artefacts,
            logs,
            null,
            null,
            null,
            null,
        )

    private fun receipt(
        name: String,
        id: String,
        format: String,
    ): ArtefactRef =
        ArtefactRef(root.resolve("build/$name"), format, "digest-$id", target, "Course", null, receiptId = id)

    private fun reviewedRun(): RunRef =
        RunRef(
            "course-run",
            receipt("Course.app", "course-package", "sarga.unreal.package"),
            "desktop-packaged",
            "editor",
            "542",
        )
}
