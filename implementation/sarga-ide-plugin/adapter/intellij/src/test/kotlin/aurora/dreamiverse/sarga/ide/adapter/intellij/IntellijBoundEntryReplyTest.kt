package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.intellij.execution.RunManager
import com.intellij.execution.filters.TextConsoleBuilderFactory
import com.intellij.execution.ui.ConsoleView
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import javax.swing.JButton

internal class IntellijBoundEntryReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijNativeEntries>()
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            capabilities,
            launchFormats = listOf("unreal.game.archive"),
        )
    private val native =
        NativeBuildAction("unreal", "unreal-registered", "client", "tool-r9", listOf(":course-play"), emptyList())
    private val action =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("client"),
            "macos",
            "arm64",
            "installed",
            "unreal",
            "inputs-r9",
            listOf("package"),
            emptyList(),
            "native-build-r9",
            native,
        )

    fun testPackageBuildRenewsAStaleApprovalAndKeepsThePrimaryReceipt() =
        withEntry { fixture ->
            // The current SDK does not advertise an executable package for this headless fixture.
            val target = fixture.target
            val fresh =
                action.copy(
                    inputRevision = "course-new-inputs",
                    selectionFingerprint = "course-new-fingerprint",
                )
            val stale =
                Diagnostic("sdk.build-selection-stale", "error", "The package inputs changed.", null, null, null)
            nativeRead("buildActions", listOf(action)) { assertEquals(target, decode<TargetRef>(it)) }
            nativeExchange("validateBuild") {
                assertEquals(action, decode<BuildRequest>(it).declaredAction)
                CompletableFuture.completedFuture(SargaReply<List<Diagnostic>>(null, listOf(stale)))
            }
            nativeRead("buildActions", listOf(fresh)) { assertEquals(target, decode<TargetRef>(it)) }
            nativeRead("validateBuild", emptyList<Diagnostic>()) {
                val request = decode<BuildRequest>(it)
                assertEquals(fresh, request.declaredAction)
                assertEquals(request.approvalFingerprint, request.grant.selectionFingerprint)
            }
            packageReceipt(target, fresh)
            val editors = FileEditorManager.getInstance(project)
            interact { openGameBuildView(project, target, "Course", ":course-play") }
            val file = editors.selectedFiles.filterIsInstance<SargaEditorFile>().single { it.name == "Sarga Run" }
            val form = file.view
            val button = UIUtil.findComponentsOfType(form, JButton::class.java).single { it.text == "Build" }
            try {
                withReview({ note ->
                    assertTrue(note.contains(action.inputRevision))
                    Messages.YES
                }) {
                    button.doClick()
                    awaitPackageDetails(form, "Review the current SDK selection")
                }
                withReview({ note ->
                    assertTrue(note.contains(fresh.inputRevision))
                    Messages.YES
                }) {
                    button.doClick()
                    awaitPackageDetails(form, "Primary · unreal.game.archive · current-course-package")
                }
                selectPackageStage(form, "compile · Reused", "compile.log")
                assertFalse(
                    UIUtil
                        .findComponentsOfType(
                            form,
                            JButton::class.java,
                        ).any { it.text.contains("current-course-package") },
                )
                selectPackageStage(form, "package · Completed", "current-course-package")
            } finally {
                editors.closeFile(file)
            }
        }

    private fun selectPackageStage(
        form: javax.swing.JComponent,
        label: String,
        evidence: String,
    ) {
        val button = UIUtil.findComponentsOfType(form, JButton::class.java).single { it.text == label }
        button.doClick()
        awaitPackageDetails(form, evidence)
    }

    private fun packageReceipt(
        target: TargetRef,
        fresh: BuildAction,
    ) {
        nativeExchange("build") {
            val sent = decode<WorkflowInput<BuildRequest>>(it)
            val request = sent.input
            assertEquals(fresh, request.declaredAction)
            val receipt =
                ArtefactRef(
                    target.workspace.root.resolve("build/Course"),
                    "unreal.game.archive",
                    "e".repeat(64),
                    target,
                    "native-course-build",
                    null,
                    receiptId = "current-course-package",
                )
            val token = checkNotNull(sent.progressToken)
            val reported =
                Diagnostic("REUSED", "info", "Current binary", null, null, null, logReferences = listOf("compile.log"))
            requests.progress(
                token,
                SargaProgress(
                    "compilation/compile",
                    null,
                    emptyList(),
                    listOf(reported),
                    null,
                    OperationPhase.REUSED,
                    "sdk-package",
                    1,
                ),
            )
            requests.progress(
                token,
                SargaProgress(
                    "game/package",
                    100,
                    listOf(receipt),
                    emptyList(),
                    null,
                    OperationPhase.COMPLETED,
                    "sdk-package",
                    2,
                ),
            )
            CompletableFuture.completedFuture(
                reply(BuildOutput(request, receipt, listOf(receipt), false, emptyList())),
            )
        }
    }

    private fun awaitPackageDetails(
        form: javax.swing.JComponent,
        expected: String,
    ) = interact {
        withTimeout(12_000) {
            while (!withContext(Dispatchers.EDT) {
                    UIUtil.findComponentsOfType(form, JBTextArea::class.java).any { expected in it.text } ||
                        UIUtil.findComponentsOfType(form, JButton::class.java).any { expected in it.text }
                }
            ) {
                delay(25)
            }
        }
    }

    fun testSuccessfulSavedEntryPersistsReviewsAndLaunchesTheExactSelection() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options()
            fixture.context(fixture.current)
            fixture.run(OperationPhase.COMPLETED)
            assertTrue(withReview(::approve) { fixture.execute() })
            val saved = fixture.configuration.options.selection()
            assertEquals(fixture.binding.copy(debugEligible = true), saved.binding)
            assertEquals(action.id, saved.action)
            assertEquals(destination.id, saved.destination)
            assertEquals("client", saved.role)
            assertEquals(":course-play", saved.entry)
            assertEquals("[]", saved.argumentText)
            assertNotNull(saved.revisions)
        }

    fun testSdkFailureAndCancellationAreNotReportedAsASuccessfulRun() =
        withEntry { fixture ->
            for (phase in listOf(OperationPhase.FAILED, OperationPhase.CANCELLED)) {
                fixture.resolve()
                fixture.options()
                fixture.context(fixture.current)
                fixture.run(phase)
                assertFalse(phase.name, withReview(::approve) { fixture.execute() })
            }
        }

    fun testSavedEntryRejectsChangedConfigurationTargetModuleAndDeclarationBeforeDiscovery() =
        withEntry { fixture ->
            val options = fixture.configuration.options
            val change: List<() -> Unit> =
                listOf(
                    { options.module = ":utility" },
                    { options.target = "dedicated-server" },
                    { options.entry = ":server-play" },
                )
            for (edit in change) {
                options.bind(fixture.binding)
                edit()
                assertEquals(
                    "Select the current Sarga entry. " +
                        "The saved configuration belongs to a different target or declaration.",
                    fixture.failure(),
                )
            }
        }

    fun testFreshProjectMustStillContainTheExactTargetAndRoot() =
        withEntry { fixture ->
            val snapshot = fixture.snapshot
            val foreign =
                fixture.target.workspace.copy(
                    root =
                        fixture.target.workspace.root
                            .resolve("elsewhere/"),
                )
            val wrongTarget = snapshot.targets.single().copy(ref = fixture.target.copy(workspace = foreign))
            val returned =
                listOf(
                    snapshot.copy(targets = emptyList(), active = null),
                    snapshot.copy(
                        targets = snapshot.targets.map { it.copy(ref = it.ref.copy(module = ":editor")) },
                        active = null,
                    ),
                    snapshot.copy(
                        targets = snapshot.targets.map { it.copy(ref = it.ref.copy(target = "server")) },
                        active = null,
                    ),
                    snapshot.copy(workspace = foreign, targets = listOf(wrongTarget), active = null),
                )
            for (replacement in returned) {
                fixture.projectReply(replacement)
                assertEquals("The saved Sarga target is no longer available.", fixture.failure())
            }
        }

    fun testSavedEntryRequiresASingleEligibleNativeRouteAndCandidate() =
        withEntry { fixture ->
            val candidate = fixture.candidate
            val ineligible =
                listOf(
                    candidate.copy(target = null),
                    candidate.copy(entryId = null),
                    candidate.copy(entryId = ":server-play"),
                    candidate.copy(role = "server"),
                    candidate.copy(target = fixture.target.copy(module = ":utilities")),
                    candidate.copy(target = fixture.target.copy(target = "server")),
                    candidate.copy(buildAction = action.copy(id = "package-experimental")),
                    candidate.copy(buildAction = action.copy(variant = "shipping")),
                    candidate.copy(buildAction = action.copy(platform = "windows")),
                    candidate.copy(buildAction = action.copy(architecture = "x64")),
                    candidate.copy(buildAction = action.copy(profile = "another-profile")),
                )
            val routes =
                ineligible.map { listOf(fixture.route.copy(candidates = listOf(it))) } +
                    listOf(
                        emptyList(),
                        listOf(fixture.route.copy(id = "source.build-run-entry")),
                        listOf(fixture.route.copy(candidates = emptyList())),
                        listOf(
                            fixture.route.copy(candidates = listOf(candidate, candidate.copy(label = "Second Course"))),
                        ),
                        listOf(fixture.route, fixture.route),
                    )
            for (actions in routes) {
                fixture.resolve(fixture.current.copy(actions = actions))
                assertEquals(
                    actions.toString(),
                    "The SDK could not identify the same eligible entry. Select it again in the editor.",
                    fixture.failure(),
                )
            }
        }

    fun testEntryRouteAndExactCandidateKeepTheirOwnSdkDiagnostics() =
        withEntry { fixture ->
            val prerequisite = Diagnostic("PROFILE_MISSING", "error", "Register the Course profile.", null, null, null)
            val build = Diagnostic("ENTRY_NOT_PACKAGED", "error", "Course needs a client package.", null, null, null)
            val route = fixture.route.copy(candidates = listOf(fixture.candidate.copy(diagnostic = build)))
            fixture.resolve(fixture.current.copy(actions = listOf(route.copy(diagnostic = prerequisite))))
            assertEquals(prerequisite.description(), fixture.failure())
            fixture.resolve(fixture.current.copy(actions = listOf(route)))
            assertEquals(build.description(), fixture.failure())
        }

    fun testMissingBlockedAndNonManagedDestinationsCannotStartTheBuild() =
        withEntry { fixture ->
            val blocked = Diagnostic("DESTINATION_NOT_VERIFIED", "error", "Verify the macOS profile.", null, null, null)
            fixture.resolve()
            fixture.destinations(listOf(destination.copy(id = "other-desktop")))
            assertEquals("The configured Sarga run destination is unavailable.", fixture.failure())
            fixture.resolve()
            fixture.destinations(listOf(destination.copy(prerequisites = listOf(blocked))))
            assertEquals(blocked.message, fixture.failure())
            fixture.resolve()
            fixture.destinations(listOf(destination.copy(launchFormats = emptyList())))
            assertEquals("The configured Sarga run destination is unavailable.", fixture.failure(debug = true))
        }

    fun testDestinationBuildDiscoveryRejectsEachIncompatibleSdkAction() =
        withEntry { fixture ->
            val incompatible =
                listOf(
                    action.copy(id = "other-package"),
                    action.copy(variant = "shipping"),
                    action.copy(roles = listOf("server")),
                    action.copy(native = native.copy(role = "server")),
                    action.copy(native = native.copy(entryIds = listOf(":server-play"))),
                    action.copy(native = native.copy(engine = "another-engine")),
                    action.copy(native = null),
                )
            for (replacement in incompatible) {
                fixture.resolve()
                fixture.options(listOf(replacement))
                assertEquals(
                    replacement.toString(),
                    "The selected Sarga entry and role have no matching build for ${destination.id}.",
                    fixture.failure(),
                )
            }
        }

    fun testDecliningTheAmbiguousBuildChooserStopsBeforeReview() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options(listOf(action, action.copy(inputRevision = "inputs-r10")))
            select("Sarga Build Action", DialogWrapper.CANCEL_EXIT_CODE) { options ->
                assertEquals(2, options.size)
                options.first()
            }
            assertFalse(withReview({ error("Unexpected approval: $it") }) { fixture.execute() })
        }

    fun testSavedActionCannotBeSilentlyReplacedByAnotherBuildAction() =
        withEntry { fixture ->
            fixture.configuration.options.buildAction = "retired-client-package"
            fixture.resolve()
            fixture.options()
            assertEquals(
                "The saved SDK build action is no longer available for that entry, role and destination.",
                fixture.failure(),
            )
        }

    fun testMalformedOrUnsupportedSavedArgumentsAreRejectedBeforeApproval() =
        withEntry { fixture ->
            val cases =
                mapOf(
                    """{"headless":true}""" to "Enter a JSON array of Sarga launch arguments.",
                    """[9]""" to "Enter a JSON array of Sarga launch arguments.",
                    """[null]""" to "Enter a JSON array of Sarga launch arguments.",
                    """["--map","Course"]""" to "This SDK destination does not accept the saved launch arguments.",
                )
            for ((input, expected) in cases) {
                fixture.configuration.options.argumentText = input
                fixture.resolve()
                fixture.options()
                assertEquals(input, expected, fixture.failure())
            }
        }

    fun testReviewedArgumentsArePassedVerbatimToAnAdmittedDestination() =
        withEntry { fixture ->
            val accepting = destination.copy(acceptsArguments = true)
            fixture.configuration.options.bind(fixture.binding, fixture.prepared(accepting))
            val args = listOf("--map", "Course Main", "--")
            fixture.configuration.options.argumentText = wireJson.toJson(args)
            fixture.resolve()
            fixture.options(offered = accepting)
            fixture.context(fixture.current)
            fixture.run(OperationPhase.COMPLETED, args, accepting)
            assertTrue(withReview(::approve) { fixture.execute() })
            assertEquals("available", fixture.configuration.options.argumentSupport)
        }

    fun testSavedReviewListsChangedInputsBeforeReusingTheConfiguration() =
        withEntry { fixture ->
            val previous = action.copy(inputRevision = "inputs-r8", native = native.copy(toolchainRevision = "tool-r8"))
            fixture.configuration.options.bind(fixture.binding, fixture.prepared().copy(action = previous))
            val reviewed = fixture.configuration.options.selection()
            fixture.resolve()
            fixture.options()
            assertFalse(
                withReview({ note ->
                    assertTrue(note.startsWith("Review changes to the Sarga configuration"))
                    assertTrue(
                        note.contains("changed") && note.contains(":course-play") && note.contains(destination.id),
                    )
                    Messages.NO
                }) { fixture.execute() },
            )
            assertEquals(reviewed, fixture.configuration.options.selection())
        }

    fun testBuildAndLaunchReviewCanEachBeDeclinedWithoutChangingSavedPins() =
        withEntry { fixture ->
            for (approveBuild in listOf(false, true)) {
                fixture.resolve()
                fixture.options()
                val saved = fixture.configuration.options.selection()
                val prompts = mutableListOf<String>()
                assertFalse(
                    withReview({ prompt ->
                        prompts += prompt
                        if (prompt.startsWith("Run this Sarga selection?") ||
                            !approveBuild
                        ) {
                            Messages.NO
                        } else {
                            approve(prompt)
                        }
                    }) { fixture.execute() },
                )
                assertEquals(if (approveBuild) 2 else 1, prompts.size)
                assertEquals(saved, fixture.configuration.options.selection())
            }
        }

    fun testCheckingExactSdkContextAfterApprovalRejectsChangedRoutesAndCandidates() =
        withEntry { fixture ->
            val issue = Diagnostic("ACTION_CHANGED", "error", "Review the new build inputs.", null, null, null)
            val route = fixture.route
            val revisions =
                listOf(
                    emptyList(),
                    listOf(route, route),
                    listOf(route.copy(diagnostic = issue)),
                    listOf(route.copy(candidates = emptyList())),
                    listOf(route.copy(candidates = listOf(fixture.candidate.copy(diagnostic = issue)))),
                    listOf(route.copy(candidates = listOf(fixture.candidate.copy(entryId = ":server-play")))),
                    listOf(route.copy(candidates = listOf(fixture.candidate.copy(role = "server")))),
                    listOf(
                        route.copy(
                            candidates =
                                listOf(
                                    fixture.candidate.copy(buildAction = action.copy(inputRevision = "r10")),
                                ),
                        ),
                    ),
                )
            for (actions in revisions) {
                fixture.resolve()
                fixture.options()
                fixture.context(fixture.current.copy(actions = actions))
                assertEquals(
                    actions.toString(),
                    "The SDK entry changed during review. Select it again before running.",
                    withReview(::approve) { fixture.failure() },
                )
            }
        }

    fun testConcurrentRunConfigurationEditCannotBeOverwrittenByTheReviewedSelection() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options()
            fixture.context(fixture.current)
            val failure =
                withReview({ prompt ->
                    if (prompt.startsWith("Run this Sarga selection?")) {
                        fixture.configuration.options.argumentText = """["--new"]"""
                    }
                    approve(prompt)
                }) { fixture.failure() }
            assertEquals("The run configuration changed. Review it again.", failure)
            assertEquals("""["--new"]""", fixture.configuration.options.argumentText)
            assertNull(fixture.configuration.options.reviewedRevisions)
        }

    fun testDecliningDebugStartupKeepsTheConfigurationWithoutADebuggerOrBuild() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options()
            select("Sarga Debugger Startup", DialogWrapper.CANCEL_EXIT_CODE) { options ->
                assertEquals(DebugStartup.entries.map(DebugStartup::label), options)
                options.last()
            }
            assertFalse(withReview(::approve) { fixture.execute(debug = true) })
            assertNull(fixture.configuration.options.debuggerStartup)
            assertNull(fixture.configuration.options.reviewedRevisions)
        }

    fun testUnboundConfigurationChoosesAnExactTargetBeforeResolvingAnyBuild() =
        withEntry { fixture ->
            val sameModule =
                fixture.snapshot.targets
                    .single()
                    .copy(ref = fixture.target.copy(target = "server"))
            val another = sameModule.copy(ref = sameModule.ref.copy(module = ":tools"))
            val multiple =
                fixture.snapshot.copy(
                    targets = fixture.snapshot.targets + listOf(sameModule, another),
                    active = null,
                )
            fixture.configuration.options.entryBinding = null
            fixture.configuration.options.target = ""
            fixture.configuration.options.entry = ""
            nativeRead("openProject", multiple)
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { options ->
                assertEquals(listOf(":course · course", ":course · server"), options)
                options.first()
            }
            assertFalse(withReview({ error("Unexpected review: $it") }) { fixture.execute() })
        }

    fun testUnboundConfigurationFailsWhenItsModuleOrTargetWasRemoved() =
        withEntry { fixture ->
            val options = fixture.configuration.options
            options.entryBinding = null
            options.entry = ""
            val changes: List<() -> Unit> =
                listOf(
                    { options.module = ":gone" },
                    { options.target = "gone" },
                )
            for (edit in changes) {
                options.module = fixture.target.module
                options.target = fixture.target.target
                edit()
                nativeRead("openProject", fixture.snapshot)
                assertEquals("The configured Sarga module and target are unavailable.", fixture.failure())
            }
            nativeRead("openProject", fixture.snapshot.copy(active = null, targets = emptyList()))
            assertEquals("The configured Sarga module and target are unavailable.", fixture.failure())
        }

    fun testUnboundConfigurationPrefersTheActiveMatchingTargetAndCanDeclineNativeReview() =
        withEntry { fixture ->
            val sibling =
                fixture.snapshot.targets
                    .single()
                    .copy(ref = fixture.target.copy(target = "server"))
            val multiple = fixture.snapshot.copy(targets = fixture.snapshot.targets + sibling)
            fixture.configuration.options.entryBinding = null
            fixture.configuration.options.target = ""
            fixture.configuration.options.entry = ":course-play"
            nativeRead("openProject", multiple)
            fixture.options()
            select("Sarga Build Action") { it.single() }
            assertFalse(
                withReview({ note ->
                    approve(note)
                    Messages.NO
                }) { fixture.execute() },
            )
            assertNull(fixture.configuration.options.entryBinding)
        }

    fun testFirstArgumentReviewAcceptsExactQuotedStringsAndPersistsSupportedInput() =
        withEntry { fixture ->
            val accepting = destination.copy(acceptsArguments = true)
            fixture.resolve()
            fixture.options(offered = accepting)
            fixture.context(fixture.current)
            val arguments = listOf("--map", "Course Main", "--open=quoted value")
            fixture.run(OperationPhase.COMPLETED, arguments, accepting)
            val old =
                TestDialogManager.setTestInputDialog { note ->
                    assertTrue(note.contains("Enter a JSON array of strings."))
                    wireJson.toJson(arguments)
                }
            try {
                assertTrue(withReview(::approve) { fixture.execute() })
            } finally {
                TestDialogManager.setTestInputDialog(old)
            }
            assertEquals(wireJson.toJson(arguments), fixture.configuration.options.argumentText)
            assertEquals("available", fixture.configuration.options.argumentSupport)
        }

    fun testCancellingFirstArgumentReviewDoesNotPinTheDestinationOrConfirmTheBuild() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options(offered = destination.copy(acceptsArguments = true))
            val old = TestDialogManager.setTestInputDialog { null }
            try {
                assertFalse(
                    withReview({ note -> error("Abandoned arguments reached review: $note") }) { fixture.execute() },
                )
            } finally {
                TestDialogManager.setTestInputDialog(old)
            }
            assertNull(fixture.configuration.options.reviewedRevisions)
            assertNull(fixture.configuration.options.argumentSupport)
        }

    fun testAbsentExplicitDestinationUsesTheCurrentSdkPreselectionForBuildAndRun() =
        withEntry { fixture ->
            fixture.configuration.options.destination = ""
            fixture.resolve()
            val other = destination.copy(id = "tablet-emulator", platform = "android", kind = "emulator")
            fixture.destinations(listOf(other, destination))
            select("Sarga Run Destination") { labels ->
                assertTrue(labels.first().startsWith("desktop-packaged ·"))
                labels.first()
            }
            nativeRead("destinationBuildActions", listOf(action)) {
                assertEquals(DestinationBuildQuery(fixture.target, destination.id), decode<DestinationBuildQuery>(it))
            }
            fixture.context(fixture.current)
            fixture.run(OperationPhase.COMPLETED)
            assertTrue(withReview(::approve) { fixture.execute() })
            assertEquals(destination.id, fixture.configuration.options.destination)
        }

    fun testUnavailableDebuggerChoiceCannotBindARegularRunAsADebugAction() =
        withEntry { fixture ->
            fixture.resolve(fixture.current.copy(actions = listOf(fixture.route)))
            assertEquals(
                "The SDK could not identify the same eligible entry. Select it again in the editor.",
                fixture.failure(debug = true),
            )
            val issue =
                Diagnostic("DEBUG_PROFILE_MISSING", "error", "Register the Course debug profile.", null, null, null)
            fixture.resolve(
                fixture.current.copy(
                    actions =
                        fixture.current.actions.map {
                            if (it.id == "game.debug") it.copy(diagnostic = issue) else it
                        },
                ),
            )
            assertEquals(issue.description(), fixture.failure(debug = true))
        }

    fun testAcceptedDebuggerModeIsStoredOnlyAfterCurrentRoleAndDestinationAreReviewed() =
        withEntry { fixture ->
            val failure =
                Diagnostic(
                    "DEBUG_ADMISSION_REVIEW",
                    "error",
                    "The debugger profile is being refreshed.",
                    null,
                    null,
                    null,
                )
            val roster = mutableListOf<RunContentDescriptor>()
            captureRunConsoles { roster += it }
            for (mode in DebugStartup.entries) {
                fixture.configuration.options.debuggerStartup = mode.id
                fixture.resolve()
                fixture.options()
                fixture.context(fixture.current)
                if (mode == DebugStartup.STOP_BEFORE_START) {
                    nativeReject("launchDebug", failure) {
                        val input = decode<WorkflowInput<Map<String, JsonElement>>>(it).input
                        assertEquals("client", input.getValue("role").asString)
                        assertDebugRequest(decode<BuildRunRequest>(input.getValue("request")), mode)
                    }
                } else {
                    nativeReject("buildAndRun", failure) {
                        assertDebugRequest(decode<WorkflowInput<BuildRunRequest>>(it).input, mode)
                    }
                }
                assertEquals(failure.description(), withReview(::approve) { fixture.failure(debug = true) })
                assertEquals(mode.id, fixture.configuration.options.debuggerStartup)
                assertEquals(destination.id, fixture.configuration.options.destination)
                assertEquals("client", fixture.configuration.options.role)
                assertNotNull(fixture.configuration.options.reviewedRevisions)
            }
            assertEquals(
                List(DebugStartup.entries.size) { "Start Sarga Game for Debugging" },
                roster.map { it.displayName },
            )
        }

    fun testDecliningTheFinalDebuggerApprovalKeepsTheOriginalConfiguration() =
        withEntry { fixture ->
            fixture.configuration.options.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
            val original = fixture.configuration.options.selection()
            fixture.resolve()
            fixture.options()
            assertFalse(
                withReview({ note ->
                    if (note.startsWith("Stop before game starts?")) Messages.NO else approve(note)
                }) { fixture.execute(debug = true) },
            )
            assertEquals(original, fixture.configuration.options.selection())
        }

    fun testDecliningSavedEntryGradlePreparationNeverSelectsABuildOrDestination() =
        withEntry { fixture ->
            val old = fixture.configuration.options.selection()
            val required = fixture.candidate.copy(requiresGradlePreparation = true, preparationFingerprint = "prep-9")
            fixture.resolve(fixture.current.copy(actions = listOf(fixture.route.copy(candidates = listOf(required)))))
            assertFalse(
                withReview({ message ->
                    assertTrue(message.startsWith("Prepare Gradle for Run Game?"))
                    assertTrue(message.contains(fixture.target.module))
                    Messages.NO
                }) { fixture.execute() },
            )
            assertEquals(old, fixture.configuration.options.selection())
        }

    fun testSavedEntryUsesTheRefreshedGradleTargetBeforeOfferingAnyBuildOrDestination() =
        withEntry { fixture ->
            val newWorkspace = fixture.target.workspace.copy(revision = 10)
            val prepared = fixture.target.copy(workspace = newWorkspace, graphFingerprint = "course-r10")
            val preparedCandidate = fixture.candidate.copy(target = prepared)
            val preparedRoute = fixture.route.copy(candidates = listOf(preparedCandidate))
            val preparedScope = fixture.current.scope.copy(workspace = newWorkspace, preferredTarget = prepared)
            val preparedContext = IntellijActionContext(preparedScope, listOf(preparedRoute))
            val model =
                fixture.snapshot.targets
                    .single()
                    .copy(ref = prepared)
            val snapshot = fixture.snapshot.copy(workspace = newWorkspace, active = prepared, targets = listOf(model))
            val required = fixture.candidate.copy(requiresGradlePreparation = true, preparationFingerprint = "prep-9")
            fixture.resolve(fixture.current.copy(actions = listOf(fixture.route.copy(candidates = listOf(required)))))
            nativeReply(
                "prepareAction",
                mapOf(
                    "project" to snapshot,
                    "target" to model,
                    "context" to preparedContext,
                    "diagnostics" to emptyList<Diagnostic>(),
                    "reviewRequired" to true,
                ),
            ) {
                val input = it.asJsonObject.getAsJsonObject("input")
                val selection = input.getAsJsonObject("selection")
                assertEquals(fixture.route.id, selection.get("actionId").asString)
                assertEquals(required, decode<IntellijActionCandidate>(selection.get("candidate")))
                assertEquals("prep-9", input.getAsJsonObject("grant").get("selectionFingerprint").asString)
            }
            nativeRead("destinationOptions", emptyList<RunDestination>()) {
                assertEquals(
                    RunDestinationQuery(prepared, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(it),
                )
            }
            val failure =
                withReview({ note ->
                    assertTrue(note.startsWith("Prepare Gradle for Run Game?"))
                    Messages.YES
                }) { fixture.failure() }
            assertEquals("The configured Sarga run destination is unavailable.", failure)
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testSavedEntryWithoutAStoredRoleUsesOnlyTheRoleReportedByItsCurrentSdkAction() =
        withEntry { fixture ->
            fixture.configuration.options.role = ""
            fixture.resolve()
            fixture.options()
            fixture.context(fixture.current)
            fixture.run(OperationPhase.COMPLETED)
            assertTrue(withReview(::approve) { fixture.execute() })
            assertEquals(
                "client",
                fixture.configuration.options
                    .selection()
                    .role,
            )
        }

    fun testBlankRoleAndAProviderWithoutARoleCanChooseFromTheOwnedBuildRoles() =
        withEntry { fixture ->
            fixture.configuration.options.role = " "
            assertTrue(
                fixture.configuration.options
                    .selection()
                    .role
                    .isBlank(),
            )
            val available = action.copy(roles = listOf("client", "server"))
            val current = fixture.candidate.copy(role = null, buildAction = available)
            fixture.resolve(fixture.current.copy(actions = listOf(fixture.route.copy(candidates = listOf(current)))))
            select("Runtime Role", DialogWrapper.CANCEL_EXIT_CODE) { options ->
                assertEquals(listOf("client", "server"), options)
                "server"
            }
            assertFalse(withReview({ note -> error("A dismissed role reached approval: $note") }) { fixture.execute() })
        }

    fun testAnUnrelatedAuthoredScopeAtFinalReviewCannotBindTheSavedEntry() =
        withEntry { fixture ->
            fixture.resolve()
            fixture.options()
            val foreign =
                fixture.current.scope.copy(
                    source =
                        aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan(
                            fixture.target.workspace.root
                                .resolve("Different.sarga"),
                            1,
                            aurora.dreamiverse.sarga.ide.contract.shared.contracts
                                .Range(7, 7),
                            "new-source",
                        ),
                )
            fixture.context(fixture.current.copy(scope = foreign))
            assertEquals(
                "The SDK entry changed during review. Select it again before running.",
                withReview(::approve) { fixture.failure() },
            )
            assertNull(
                fixture.configuration.options
                    .selection()
                    .revisions,
            )
        }

    fun testRegularRunDoesNotPersistDebugEligibilityForADiagnosticOnTheMatchingDebuggerRoute() =
        withEntry { fixture ->
            val incomplete =
                Diagnostic("DEBUG_PROFILE_MISSING", "error", "Register the Course debug profile.", null, null, null)
            fixture.runWithoutDebuggerEligibility(
                listOf(fixture.route.copy(id = "game.debug", diagnostic = incomplete)),
            )
        }

    fun testRegularRunDoesNotPersistDebugEligibilityForAnIneligibleDebuggerCandidate() =
        withEntry { fixture ->
            val incomplete =
                Diagnostic("DEBUG_SOURCE_STALE", "error", "Select the current Course source.", null, null, null)
            val debugger = fixture.route.copy(id = "game.debug")
            for (ineligible in listOf(
                fixture.candidate.copy(diagnostic = incomplete),
                fixture.candidate.copy(target = null),
                fixture.candidate.copy(entryId = null),
                fixture.candidate.copy(entryId = ":course-preview"),
                fixture.candidate.copy(target = fixture.target.copy(target = "preview")),
                fixture.candidate.copy(role = "server"),
                fixture.candidate.copy(buildAction = action.copy(variant = "another-profile")),
            )) {
                fixture.runWithoutDebuggerEligibility(listOf(debugger.copy(candidates = listOf(ineligible))))
            }
        }

    fun testRuntimeFromATargetWithoutDebuggerSupportStillPersistsItsExactBuildAndDestination() =
        withEntry { fixture ->
            fixture.runWithoutDebuggerEligibility(emptyList())
            assertEquals(action.id, fixture.configuration.options.buildAction)
            assertEquals(destination.id, fixture.configuration.options.destination)
            assertEquals("client", fixture.configuration.options.role)
        }

    fun testBlankSavedBuildActionAdmitsTheExactNewBuildWhenTheReviewsSucceed() =
        withEntry { fixture ->
            fixture.configuration.options.buildAction = "  "
            assertTrue(
                fixture.configuration.options
                    .selection()
                    .action
                    .isBlank(),
            )
            fixture.resolve()
            fixture.options()
            fixture.context(fixture.current)
            fixture.run(OperationPhase.COMPLETED)
            assertTrue(withReview(::approve) { fixture.execute() })
            assertEquals(action.id, fixture.configuration.options.buildAction)
            assertEquals(destination.id, fixture.configuration.options.destination)
        }

    private fun assertDebugRequest(
        request: BuildRunRequest,
        mode: DebugStartup,
    ) {
        assertEquals(mode.id, request.debugGrant?.action)
        assertEquals(destination.id, request.build.destinationId)
        assertEquals(destination.id, request.launch.destinationId)
        assertEquals(":course-play", request.launch.entry)
        assertEquals(listOf("client"), request.launch.roles)
    }

    private fun approve(note: String): Int {
        assertTrue(note, note.contains(destination.id) && note.contains("client"))
        return Messages.YES
    }

    private fun withEntry(test: (EntryFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-bound-course-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        val fixture = EntryFixture(root)
        adapter.projectChanged(ProjectChange(fixture.target.workspace.root, fixture.snapshot, false))
        UIUtil.dispatchAllInvocationEvents()
        try {
            test(fixture)
        } finally {
            adapter.projectChanged(ProjectChange(fixture.target.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            Disposer.dispose(fixture.console)
            Files.delete(root)
        }
    }

    private inner class EntryFixture(
        root: Path,
    ) {
        val target =
            TargetRef(
                WorkspaceRef("course", root.toUri(), 9),
                ":course",
                "course",
                "installed",
                "course-r9",
                SourceDialect.KOTLIN,
            )
        val snapshot =
            ProjectSnapshot(
                target.workspace,
                target.dialect,
                listOf(
                    TargetModel(
                        target,
                        listOf(target.workspace.root),
                        emptyList(),
                        emptyList(),
                        emptyList(),
                        capabilities,
                    ),
                ),
                target,
                emptyList(),
            )
        val candidate =
            IntellijActionCandidate(
                "Run Course",
                target,
                action,
                destination,
                ":course-play",
                null,
                "client",
                false,
                null,
                null,
                null,
                null,
                null,
            )
        val route = IntellijContextualAction("game.run", "Run Game", listOf(candidate), null)
        val current =
            IntellijActionContext(
                IntellijActionScope(target.workspace, null, null, target.module, target),
                listOf(route, route.copy(id = "game.debug", label = "Debug Game")),
            )
        val binding = checkNotNull(IntellijRunEntry.from(candidate, route.id, null))
        val console: ConsoleView = TextConsoleBuilderFactory.getInstance().createBuilder(project).console
        val configuration =
            (
                RunManager
                    .getInstance(
                        project,
                    ).createConfiguration("Saved Course", SargaRunConfigurationType::class.java)
                    .configuration as SargaRunConfiguration
            ).apply {
                options.bind(binding)
                options.destination = destination.id
            }

        fun runWithoutDebuggerEligibility(debugRoutes: List<IntellijContextualAction>) {
            configuration.options.bind(binding.copy(debugEligible = true))
            val selected = current.copy(actions = listOf(route) + debugRoutes)
            resolve(selected)
            options()
            context(selected)
            run(OperationPhase.COMPLETED)
            assertTrue(withReview(::approve) { execute() })
            assertEquals(binding.copy(debugEligible = false), configuration.options.selection().binding)
        }

        fun execute(debug: Boolean = false): Boolean = interact { controls.execute(configuration, debug, console) }

        fun failure(debug: Boolean = false): String? =
            interact { runCatching { controls.execute(configuration, debug, console) }.exceptionOrNull()?.message }

        fun projectReply(value: ProjectSnapshot = snapshot) {
            nativeRead("openProject", value) { body ->
                assertEquals(target.workspace.root.toString(), body.asJsonObject.get("root").asString)
            }
        }

        fun resolve(resolved: IntellijActionContext = current) {
            projectReply()
            context(resolved)
        }

        fun context(context: IntellijActionContext) {
            nativeReply("actionContext", context) { body ->
                assertEquals(
                    IntellijActionSelection(IntellijActionSubject(target = target), target.workspace),
                    decode<IntellijActionSelection>(body),
                )
            }
        }

        fun destinations(offered: List<RunDestination>) {
            nativeRead("destinationOptions", offered) { body ->
                assertEquals(
                    RunDestinationQuery(target, null, entry = ":course-play", role = "client"),
                    decode<RunDestinationQuery>(body),
                )
            }
        }

        fun options(
            actions: List<BuildAction> = listOf(action),
            offered: RunDestination = destination,
        ) {
            destinations(listOf(offered))
            nativeRead("destinationBuildActions", actions) { body ->
                assertEquals(DestinationBuildQuery(target, offered.id), decode<DestinationBuildQuery>(body))
            }
        }

        fun prepared(offered: RunDestination = destination) =
            IntellijPreparedEntry(target, action, offered, IntellijRunSelection.LaunchInputs("client", ":course-play"))

        fun run(
            phase: OperationPhase,
            args: List<String> = emptyList(),
            chosen: RunDestination = destination,
        ) {
            nativeExchange("buildAndRun") { body ->
                val request = decode<WorkflowInput<BuildRunRequest>>(body).input
                assertEquals(target, request.build.target)
                assertEquals(action.id, request.build.action)
                assertEquals("client", request.build.role)
                assertEquals(chosen.id, request.build.destinationId)
                assertEquals(chosen.id, request.launch.destinationId)
                assertEquals(":course-play", request.launch.entry)
                assertEquals(listOf("client"), request.launch.roles)
                assertEquals(args, request.launch.arguments)
                val session =
                    RunSession(
                        "course-run-$phase",
                        LaunchPlan(request.launch, chosen, null, emptyList()),
                        emptyList(),
                        phase,
                        emptyList(),
                    )
                java.util.concurrent.CompletableFuture
                    .completedFuture(reply(session))
            }
        }
    }
}
