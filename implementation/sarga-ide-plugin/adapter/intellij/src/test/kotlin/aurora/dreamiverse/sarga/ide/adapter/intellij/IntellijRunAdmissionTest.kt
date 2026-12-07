package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.ui.UIUtil
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijRunAdmissionTest : IntellijSdkPlatformTestCase() {
    private val selection get() = IntellijRunSelection(requests)

    fun testNativeRunnerReportsCancellationWhenTheDestinationPickerIsDismissed() {
        val course = course()
        val settings = configured(course)
        val before = receipts(course.target)
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertTrue(labels.first().startsWith("desktop-packaged ·"))
            labels.first()
        }
        rejectApprovals {
            val result = execute(settings)
            assertEquals(130, result.exitCode)
            assertTrue(result.stderr.isBlank())
        }
        assertEquals(before, receipts(course.target))
    }

    fun testNativeRunnerReportsCancellationWhenTheExactProjectReceiptPickerIsDismissed() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val projectReceipt = descriptor(course.target)
        select("Sarga Build Input · project", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("${projectReceipt.receiptId} ·") }
        }
        val before = receipts(course.target)
        rejectApprovals {
            val result = execute(settings)
            assertEquals(130, result.exitCode)
            assertTrue(result.stderr.isBlank())
        }
        assertEquals(before, receipts(course.target))
    }

    fun testNativeRunnerDeclinesTheReviewedBuildWithoutChangingTheConfiguration() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val configuration = settings.configuration as SargaRunConfiguration
        val pinned = configuration.options.selection()
        val projectReceipt = descriptor(course.target)
        selectDescriptor(projectReceipt)
        val before = receipts(course.target)

        val reviews =
            review({ Messages.NO }) {
                val result = execute(settings)
                assertEquals(130, result.exitCode)
                assertTrue(result.stderr.isBlank())
            }

        assertTrue(reviews.single().contains("${projectReceipt.receiptId} · ${projectReceipt.identity}"))
        assertTrue(reviews.single().contains("Destination · desktop-packaged"))
        assertEquals(pinned, configuration.options.selection())
        assertEquals(before, receipts(course.target))
    }

    fun testNativeRunnerReportsAnUnavailableSavedDestinationWithoutStartingBuild() {
        val course = course()
        val settings = configured(course) { it.destination = "removed-workstation-profile" }
        val before = receipts(course.target)
        rejectApprovals {
            val result = execute(settings)
            assertEquals(1, result.exitCode)
            assertTrue(result.stderr.contains("The configured Sarga run destination is unavailable."))
        }
        assertEquals(before, receipts(course.target))
    }

    fun testApprovedBuildAndDeclinedLaunchKeepTheExactDestinationAndSavedConfiguration() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val configuration = settings.configuration as SargaRunConfiguration
        val pinned = configuration.options.selection()
        val before = receipts(course.target)
        val projectReceipt = descriptor(course.target)
        selectDescriptor(projectReceipt)

        val reviews =
            review({ prompt -> if (prompt.startsWith("Run this Sarga selection?")) Messages.NO else Messages.YES }) {
                assertEquals(RunExit(130, ""), execute(settings))
            }

        assertEquals(2, reviews.size)
        assertTrue(reviews.first().contains("Destination · desktop-packaged"))
        assertTrue(reviews.first().contains(projectReceipt.identity))
        assertTrue(
            reviews.last().lines().containsAll(
                listOf("desktop-packaged", checkNotNull(course.entry.role), course.entry.entry),
            ),
        )
        assertEquals(pinned, configuration.options.selection())
        assertEquals(before, receipts(course.target))
    }

    fun testSavedArgumentsAreReviewedWithTheirExactQuotingBeforeAnyLaunch() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.argumentText = """["-log","--map=Beacon Course",""]"""
            }
        val projectReceipt = descriptor(course.target)
        selectDescriptor(projectReceipt)
        val reviews =
            review({ prompt -> if (prompt.startsWith("Run this Sarga selection?")) Messages.NO else Messages.YES }) {
                assertEquals(RunExit(130, ""), execute(settings))
            }
        assertEquals(2, reviews.size)
        val detail = reviews.last().lineSequence().single { it.startsWith("Arguments · ") }
        val arguments = detail.substringAfter("Arguments · ")
        assertEquals(listOf("-log", "--map=Beacon Course", ""), parseRunArguments(arguments))
    }

    fun testInvalidArgumentsInPersistedConfigurationFailBeforeOpeningAnyReview() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.argumentText = """["-log",17]"""
            }
        val before = receipts(course.target)
        rejectApprovals {
            val result = execute(settings)
            assertEquals(1, result.exitCode)
            assertTrue(result.stderr.contains("Enter a JSON array of Sarga launch arguments."))
        }
        assertEquals(before, receipts(course.target))
    }

    fun testRemovedSavedActionCannotUseTheCurrentlyOfferedActionSilently() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.buildAction = "removed-course-action"
            }
        rejectApprovals {
            val result = execute(settings)
            assertEquals(1, result.exitCode)
            assertTrue(
                result.stderr.contains(
                    "The saved SDK build action is no longer available for that entry, role and destination.",
                ),
            )
        }
    }

    fun testContextualSavedLaunchRejectsAPublishedDescriptorWithoutALaunchEntry() {
        val course = course()
        val descriptor = descriptor(course.target)
        assertNull(descriptor.launch)
        val evidence = IntellijEvidenceChoice(descriptor, null, null, null, null, null, null, null, null, null)
        rejectApprovals {
            failure("The saved receipt does not match the selected Sarga build, entry and role.") {
                selection.contextualSavedLaunch(
                    course.target,
                    course.candidate.copy(evidence = evidence),
                    "desktop-packaged",
                )
            }
        }
    }

    fun testEntryRoleThatIsNoLongerOfferedIsRejectedBeforeBuildDiscovery() {
        val course = course()
        val stale = course.candidate.copy(role = "retired-editor-role")
        rejectApprovals {
            failure("Choose a role offered by the SDK build.") {
                selection.prepareEntry(course.target, stale, "desktop-packaged", debug = false)
            }
        }
    }

    fun testDiscoveryFailsWhenDestinationHasNoActionMatchingTheSavedEngine() {
        val course = course()
        val current = checkNotNull(course.candidate.buildAction)
        val changed = current.copy(native = checkNotNull(current.native).copy(engine = "incompatible-toolchain"))
        rejectApprovals {
            failure("The selected Sarga entry and role have no matching build for desktop-packaged.") {
                selection.prepareEntry(
                    course.target,
                    course.candidate.copy(buildAction = changed),
                    "desktop-packaged",
                    debug = true,
                )
            }
        }
    }

    fun testConfiguredBuildActionMissingAtTheApprovedDestinationDoesNotOfferCompile() {
        val course = course()
        val target = course.target
        val destination = checkNotNull(interact { selection.destination(target, "desktop-packaged") })
        rejectApprovals {
            failure("Choose an SDK build action supported by the selected run destination.") {
                selection.buildRequest(target, destination, "removed-course-action")
            }
        }
    }

    fun testBeforeStartDebugPlanningRejectsABuildThatOnlyPublishesADescriptor() {
        val course = course()
        val descriptor = descriptor(course.target)
        select("Sarga Build Action") { labels -> labels.single { it.startsWith("unreal-generate-course ·") } }
        var executed = false
        val reviews =
            review({ Messages.YES }) {
                failure("The selected build did not publish a launchable Sarga receipt.") {
                    selection.buildForDebug(course.target) { request ->
                        assertEquals("unreal-generate-course", request.action)
                        executed = true
                        BuildOutput(request, descriptor, listOf(descriptor), true, emptyList())
                    }
                }
            }
        assertTrue(executed)
        assertTrue(reviews.single().contains("unreal-generate-course"))
    }

    fun testConfiguredPreparedEntryUsesTheCurrentSdkActionAndSelectedInputs() {
        val course = course()
        val actionId = checkNotNull(course.candidate.buildAction).id
        val destinationId = "desktop-packaged"
        val actual =
            interact {
                requests.read {
                    it.destinationBuildActions(
                        DestinationBuildQuery(course.target, destinationId),
                    )
                }
            }.single { it.id == actionId }
        val prepared =
            checkNotNull(
                interact { selection.prepareEntry(course.target, course.candidate, destinationId, debug = true) },
            )
        assertEquals(actual, prepared.action)
        assertEquals(destinationId, prepared.destination.id)
        assertEquals(course.candidate.entryId, prepared.inputs.entry)
        assertEquals(course.candidate.role, prepared.inputs.role)
        assertEquals(course.target, prepared.target)
    }

    fun testCancellingBeforeStartBuildSelectionDoesNotCallTheBuildExecutor() {
        val course = course()
        select("Sarga Build Action", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("unreal-generate-course ·") }
        }
        rejectApprovals {
            val result =
                interact {
                    selection.buildForDebug(course.target) {
                        error("A dismissed build selection must not execute a build.")
                    }
                }
            assertNull(result)
        }
    }

    fun testCancellingInitialLaunchArgumentsLeavesTheNativeOperationUnsubmitted() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.reviewedRevisions = null
            }
        var asked = false
        val input =
            TestDialogManager.setTestInputDialog { prompt ->
                assertEquals("Enter a JSON array of strings.", prompt)
                asked = true
                null
            }
        try {
            rejectApprovals { assertEquals(RunExit(130, ""), execute(settings)) }
        } finally {
            TestDialogManager.setTestInputDialog(input)
        }
        assertTrue(asked)
    }

    fun testDecliningAChangedDestinationRevisionLeavesTheSavedPinUntouched() {
        val course = course()
        val stale = IntellijEntryRevision.from(prepared(course), null).copy(destination = "retired-toolchain")
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.reviewedRevisions = wireJson.toJson(stale)
            }
        val configuration = settings.configuration as SargaRunConfiguration
        val before = configuration.options.selection()
        val reviews =
            review({ Messages.NO }) {
                assertEquals(RunExit(130, ""), execute(settings))
            }
        val prompt = reviews.single()
        assertTrue(prompt.contains("Review changes to the Sarga configuration"))
        assertTrue(prompt.lines().containsAll(listOf("Destination changed", ":course-play", "desktop-packaged")))
        assertEquals(before, configuration.options.selection())
    }

    fun testAcceptingAChangedBuildRevisionStillRequiresSeparateBuildApproval() {
        val course = course()
        val stale = IntellijEntryRevision.from(prepared(course), null).copy(build = "prior-native-action")
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.reviewedRevisions = wireJson.toJson(stale)
            }
        val configuration = settings.configuration as SargaRunConfiguration
        val before = configuration.options.selection()
        val projectReceipt = descriptor(course.target)
        selectDescriptor(projectReceipt)
        val reviews =
            review({ prompt -> if (prompt.startsWith("Review changes")) Messages.YES else Messages.NO }) {
                assertEquals(RunExit(130, ""), execute(settings))
            }
        assertEquals(2, reviews.size)
        assertTrue(reviews.first().contains("Build changed"))
        assertTrue(reviews.last().contains(projectReceipt.identity))
        assertEquals(before, configuration.options.selection())
    }

    fun testStoppingTheNativeRunProcessDuringThePickerReturnsCancelledStatus() {
        val course = course()
        val settings = configured(course)
        lateinit var launched: ProcessHandler
        val before = receipts(course.target)
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertNull(launched.processInput)
            assertFalse(launched.detachIsDefault())
            launched.destroyProcess()
            labels.first()
        }
        rejectApprovals {
            val result = execute(settings) { launched = it }
            assertEquals(RunExit(130, ""), result)
        }
        assertEquals(before, receipts(course.target))
    }

    fun testDetachingThePendingRunWhileItsDestinationPickerIsOpenLeavesNoNewReceipt() {
        val course = course()
        val settings = configured(course)
        lateinit var launched: ProcessHandler
        val before = receipts(course.target)
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            launched.detachProcess()
            labels.first()
        }
        rejectApprovals {
            assertEquals(RunExit(130, ""), execute(settings) { launched = it })
        }
        assertEquals(before, receipts(course.target))
    }

    fun testChangingTheSavedConfigurationAtFinalReviewCancelsBeforeSdkExecution() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val configuration = settings.configuration as SargaRunConfiguration
        val before = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        val prompts =
            review({ prompt ->
                if (prompt.startsWith("Run this Sarga selection?")) {
                    configuration.options.argumentText = """["-windowed"]"""
                }
                Messages.YES
            }) {
                val result = execute(settings)
                assertEquals(1, result.exitCode)
                assertTrue(result.stderr.contains("The run configuration changed. Review it again."))
            }
        assertEquals(2, prompts.size)
        assertEquals(listOf("-windowed"), parseRunArguments(configuration.options.selection().argumentText))
        assertEquals(before, receipts(course.target))
    }

    fun testAChangedTargetRevisionRequiresApprovalEvenWithTheSameEntryAndDestination() {
        val course = course()
        val selected = IntellijEntryRevision.from(prepared(course), null)
        val old = selected.copy(graph = "previous-course-graph")
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.reviewedRevisions = wireJson.toJson(old)
            }
        val prompts =
            review({ Messages.NO }) {
                assertEquals(RunExit(130, ""), execute(settings))
            }
        assertTrue(prompts.single().lines().contains("Project or SDK changed"))
        assertTrue(prompts.single().lines().contains(course.entry.entry))
    }

    fun testCancellingTheDebuggerStartupPickerPreservesTheReviewedRunConfiguration() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val configuration = settings.configuration as SargaRunConfiguration
        val before = configuration.options.selection()
        val existing = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        select("Sarga Debugger Startup", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(DebugStartup.entries.map(DebugStartup::label), labels)
            DebugStartup.ATTACH_AFTER_START.label
        }
        val prompts =
            review(::approveBuildAndLaunch) {
                assertFalse(executeDebug(configuration))
            }
        assertEquals(2, prompts.size)
        assertEquals(before, configuration.options.selection())
        assertEquals(existing, receipts(course.target))
    }

    fun testDecliningTheSelectedDebuggerStartupModePreservesTheBuildAndDestination() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        val configuration = settings.configuration as SargaRunConfiguration
        val original = configuration.options.selection()
        val existing = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        select("Sarga Debugger Startup") { labels ->
            assertTrue(labels.containsAll(DebugStartup.entries.map(DebugStartup::label)))
            DebugStartup.STOP_BEFORE_START.label
        }
        val prompts =
            review({ prompt ->
                if (prompt.startsWith(
                        "${DebugStartup.STOP_BEFORE_START.label}?",
                    )
                ) {
                    Messages.NO
                } else {
                    approveBuildAndLaunch(prompt)
                }
            }) {
                assertFalse(executeDebug(configuration))
            }
        assertEquals(3, prompts.size)
        assertDebuggerReview(prompts.last(), course, DebugStartup.STOP_BEFORE_START)
        assertEquals(original, configuration.options.selection())
        assertEquals(existing, receipts(course.target))
    }

    fun testSavedAttachAfterStartupStillRequiresASeparateDebuggerApproval() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.debuggerStartup = DebugStartup.ATTACH_AFTER_START.id
            }
        val configuration = settings.configuration as SargaRunConfiguration
        val original = configuration.options.selection()
        val existing = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        val prompts =
            review({ prompt ->
                if (prompt.startsWith(
                        "${DebugStartup.ATTACH_AFTER_START.label}?",
                    )
                ) {
                    Messages.NO
                } else {
                    approveBuildAndLaunch(prompt)
                }
            }) {
                assertFalse(executeDebug(configuration))
            }
        assertEquals(3, prompts.size)
        assertDebuggerReview(prompts.last(), course, DebugStartup.ATTACH_AFTER_START)
        assertEquals(original, configuration.options.selection())
        assertEquals(existing, receipts(course.target))
    }

    fun testMutatingTheRequestedRoleAtDebugApprovalDoesNotStartTheDebugger() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.debuggerStartup = DebugStartup.ATTACH_AFTER_START.id
            }
        val configuration = settings.configuration as SargaRunConfiguration
        val existing = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        val prompts =
            review({ prompt ->
                if (prompt.startsWith("${DebugStartup.ATTACH_AFTER_START.label}?")) {
                    configuration.options.role = "unreviewed-role"
                    Messages.YES
                } else {
                    approveBuildAndLaunch(prompt)
                }
            }) {
                failure("The run configuration changed. Review it again.") {
                    project.service<IntellijNativeEntries>().execute(configuration, debug = true, console = null)
                }
            }
        assertEquals(3, prompts.size)
        assertDebuggerReview(prompts.last(), course, DebugStartup.ATTACH_AFTER_START)
        assertEquals("unreviewed-role", configuration.options.role)
        assertEquals(existing, receipts(course.target))
    }

    fun testMutatingTheRequestedDestinationAtDebugApprovalDoesNotCreateRuntimeState() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
            }
        val configuration = settings.configuration as SargaRunConfiguration
        val existing = receipts(course.target)
        selectDescriptor(descriptor(course.target))
        val prompts =
            review({ prompt ->
                if (prompt.startsWith("${DebugStartup.STOP_BEFORE_START.label}?")) {
                    configuration.options.destination = "unreviewed-destination"
                    Messages.YES
                } else {
                    approveBuildAndLaunch(prompt)
                }
            }) {
                failure("The run configuration changed. Review it again.") {
                    project.service<IntellijNativeEntries>().execute(configuration, debug = true, console = null)
                }
            }
        assertEquals(3, prompts.size)
        assertDebuggerReview(prompts.last(), course, DebugStartup.STOP_BEFORE_START)
        assertEquals(existing, receipts(course.target))
        assertEmpty(project.service<IntellijRunDebugViews>().activeRuns(course.target))
    }

    fun testDecliningRunApprovalDoesNotPromptForTheSavedDebuggerMode() {
        val course = course()
        val settings =
            configured(course) {
                it.destination = "desktop-packaged"
                it.debuggerStartup = DebugStartup.STOP_BEFORE_START.id
            }
        selectDescriptor(descriptor(course.target))
        val prompts =
            review({ prompt ->
                if (prompt.startsWith("Run this Sarga selection?")) Messages.NO else approveBuildAndLaunch(prompt)
            }) {
                assertFalse(executeDebug(settings.configuration as SargaRunConfiguration))
            }
        assertEquals(2, prompts.size)
        assertTrue(prompts.last().startsWith("Run this Sarga selection?"))
        assertEmpty(project.service<IntellijRunDebugViews>().activeRuns(course.target))
    }

    fun testDecliningDebugBuildApprovalDoesNotOfferRunOrDebugApproval() {
        val course = course()
        val settings = configured(course) { it.destination = "desktop-packaged" }
        selectDescriptor(descriptor(course.target))
        val existing = receipts(course.target)
        val prompts =
            review({ Messages.NO }) {
                assertFalse(executeDebug(settings.configuration as SargaRunConfiguration))
            }
        assertTrue(prompts.single().contains("Destination · desktop-packaged"))
        assertEquals(existing, receipts(course.target))
    }

    fun testUnboundConfigurationCancelsBeforeTheBuildAndRolePickers() {
        val course = course()
        val configured = unboundSelection(course)
        val before = receipts(course.target)
        select("Sarga Run Destination", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it.startsWith("desktop-packaged ·") }
        }
        rejectApprovals {
            assertNull(interact { selection.buildAndLaunch(course.target, configured) })
        }
        assertEquals(before, receipts(course.target))
    }

    fun testUnboundConfigurationDoesNotSubstituteAnUnavailableDestination() {
        val course = course()
        val configured = unboundSelection(course).copy(destination = "retired-test-device")
        rejectApprovals {
            failure("The configured Sarga run destination is unavailable.") {
                selection.buildAndLaunch(course.target, configured)
            }
        }
    }

    fun testUnboundConfigurationKeepsTheExactDestinationAndBuildWhenApprovalIsDeclined() {
        val course = course()
        val plan = prepared(course)
        val configured = unboundSelection(course).copy(destination = plan.destination.id, action = plan.action.id)
        select("Sarga Build Action") { labels ->
            labels.single { it.startsWith("${plan.action.id} ·") }
        }
        val receipt = descriptor(course.target)
        selectDescriptor(receipt)
        val before = receipts(course.target)
        val prompts =
            review({ Messages.NO }) {
                assertNull(interact { selection.buildAndLaunch(course.target, configured) })
            }
        assertTrue(prompts.single().contains(receipt.identity))
        assertTrue(prompts.single().contains("Destination · ${plan.destination.id}"))
        assertEquals(before, receipts(course.target))
    }

    fun testUnboundConfigurationCannotReuseAnActionForAnUnrelatedDestination() {
        val course = course()
        val configured =
            unboundSelection(course).copy(
                destination = "desktop-packaged",
                action = "retired-android-build",
            )
        rejectApprovals {
            failure("Choose an SDK build action supported by the selected run destination.") {
                selection.buildAndLaunch(course.target, configured)
            }
        }
    }

    fun testUnboundConfigurationKeepsThePreparedBuildActionWhenLaunchIsDeclined() {
        val course = course()
        val plan = prepared(course)
        val configured = unboundSelection(course).copy(destination = plan.destination.id, action = plan.action.id)
        select("Sarga Build Action") { labels ->
            labels.single { it.startsWith("${plan.action.id} ·") }
        }
        val exact = descriptor(course.target)
        selectDescriptor(exact)
        val before = receipts(course.target)
        val prompts =
            review({ prompt ->
                if (prompt.startsWith("Run this Sarga selection?")) Messages.NO else approveBuildAndLaunch(prompt)
            }) {
                assertNull(interact { selection.buildAndLaunch(course.target, configured) })
            }
        assertEquals(2, prompts.size)
        assertTrue(prompts.first().contains(exact.identity))
        assertTrue(
            prompts.last().lines().containsAll(listOf(plan.destination.id, plan.inputs.role, course.entry.entry)),
        )
        assertEquals(before, receipts(course.target))
    }

    fun testManagedDebugAdmissionRejectsTheLocalCompatibilityAlias() {
        val course = course()
        failure("The configured Sarga run destination is unavailable.") {
            selection.prepareEntry(course.target, course.candidate, "local-desktop", debug = true)
        }
    }

    fun testConfiguredDestinationPreferenceIsFirstForTheSdkEntryAndRole() {
        val course = course()
        val available = prepared(course).destination
        select("Sarga Run Destination") { labels ->
            assertTrue(labels.first().startsWith("${available.id} ·"))
            labels.first()
        }
        val selected =
            interact {
                selection.destination(
                    course.target,
                    entry = course.entry.entry,
                    role = course.entry.role,
                    preferredId = available.id,
                )
            }
        assertEquals(available, selected)
    }

    private fun executeDebug(configuration: SargaRunConfiguration): Boolean =
        interact { project.service<IntellijNativeEntries>().execute(configuration, debug = true, console = null) }

    private fun assertDebuggerReview(
        prompt: String,
        course: CourseAdmission,
        mode: DebugStartup,
    ) {
        assertTrue(prompt.startsWith("${mode.label}?"))
        assertTrue(
            prompt.contains(
                "${course.target.target} · desktop-packaged · ${course.entry.role} · ${course.entry.entry} · ",
            ),
        )
    }

    private fun approveBuildAndLaunch(prompt: String): Int {
        check(prompt.startsWith("Run this Sarga selection?") || prompt.contains("Destination · desktop-packaged")) {
            "Unexpected review: $prompt"
        }
        return Messages.YES
    }

    private fun unboundSelection(course: CourseAdmission): ConfiguredRun =
        ConfiguredRun(
            course.target.module,
            course.target.target,
            "",
            checkNotNull(course.entry.role),
            "",
            course.entry.entry,
        )

    private fun course(): CourseAdmission {
        val root = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val action =
            interact {
                requests.actionContext(
                    IntellijActionSelection(IntellijActionSubject(target = target), target.workspace),
                )
            }
        val candidate =
            action.actions
                .single { it.id == "game.run" }
                .candidates
                .single { it.entryId == ":course-play" }
        val entry = checkNotNull(IntellijRunEntry.from(candidate, "game.run", null))
        assertNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        return CourseAdmission(target, candidate, entry)
    }

    private fun configured(
        course: CourseAdmission,
        edit: (SargaRunOptions) -> Unit = {},
    ): RunnerAndConfigurationSettings {
        val settings =
            RunManager
                .getInstance(
                    project,
                ).createConfiguration("Course admission", SargaRunConfigurationType::class.java)
        val configuration = settings.configuration as SargaRunConfiguration
        configuration.options.bind(course.entry)
        // These tests reopen a reviewed configuration and exercise the real Run process adapter.
        configuration.options.reviewedRevisions = wireJson.toJson(IntellijEntryRevision.from(prepared(course), null))
        edit(configuration.options)
        return settings
    }

    private fun prepared(course: CourseAdmission): IntellijPreparedEntry =
        checkNotNull(
            interact { selection.prepareEntry(course.target, course.candidate, "desktop-packaged", debug = false) },
        )

    private fun descriptor(target: TargetRef): ArtefactRef =
        interact { readSavedArtefacts(requests, target) }
            .first { it.isAvailable() && it.ref.launch == null && it.ref.receiptId != null }
            .ref

    private fun receipts(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()

    private fun selectDescriptor(descriptor: ArtefactRef) {
        select("Sarga Build Input · project") { labels ->
            labels.single { it.startsWith("${descriptor.receiptId} ·") }
        }
    }

    private fun execute(
        settings: RunnerAndConfigurationSettings,
        beforeStart: (ProcessHandler) -> Unit = {},
    ): RunExit {
        val configuration = settings.configuration as SargaRunConfiguration
        val executor = DefaultRunExecutor.getRunExecutorInstance()
        val environment = ExecutionEnvironmentBuilder.create(executor, settings).build()
        val state = configuration.getState(executor, environment)
        val result = checkNotNull(state.execute(executor, SargaProgramRunner()))
        val process = checkNotNull(result.processHandler)
        Disposer.register(testRootDisposable, checkNotNull(result.executionConsole))
        val exited = CompletableFuture<Int>()
        val stderr = StringBuffer()
        process.addProcessListener(
            object : ProcessAdapter() {
                override fun onTextAvailable(
                    event: ProcessEvent,
                    outputType: Key<*>,
                ) {
                    if (outputType == ProcessOutputTypes.STDERR) stderr.append(event.text)
                }

                override fun processTerminated(event: ProcessEvent) {
                    exited.complete(event.exitCode)
                }
            },
        )
        beforeStart(process)
        process.startNotify()
        val code = PlatformTestUtil.waitForFuture(exited, 25_000)
        assertTrue(process.isProcessTerminated)
        return RunExit(code, stderr.toString())
    }

    private fun rejectApprovals(action: () -> Unit) {
        review({ prompt -> error("Unexpected approval before run admission: $prompt") }, action)
    }

    private fun review(
        answer: (String) -> Int,
        action: () -> Unit,
    ): List<String> {
        val prompts = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { prompt ->
                prompts += prompt
                answer(prompt)
            }
        try {
            action()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        return prompts
    }

    private fun failure(
        expected: String,
        action: suspend () -> Any?,
    ) {
        val failure = interact { runCatching { action() }.exceptionOrNull() }
        assertEquals(expected, failure?.message)
    }

    private data class CourseAdmission(
        val target: TargetRef,
        val candidate: IntellijActionCandidate,
        val entry: IntellijRunEntry,
    )

    private data class RunExit(
        val exitCode: Int,
        val stderr: String,
    )
}
