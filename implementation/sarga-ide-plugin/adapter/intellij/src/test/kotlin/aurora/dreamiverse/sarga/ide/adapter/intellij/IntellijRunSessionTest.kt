package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InstallReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRuntimeBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI
import java.nio.file.Files

internal class IntellijRunSessionTest : IntellijSdkPlatformTestCase() {
    private val controls by lazy { IntellijRunDebugViews(project) }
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
    private val destination =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered-desktop"),
        )
    private val build =
        ArtefactRef(
            root.resolve("build/Course.app"),
            "unreal.game.archive",
            "course-build-sha256",
            target,
            "Course",
            null,
            receiptId = "course-package-6",
        )
    private val editor =
        RunRef("course-editor", build, destination.id, "editor", "542", nativeOperationId = "course-run")
    private val server =
        RunRef("course-server", build, destination.id, "server", "543", nativeOperationId = "course-run")

    fun testRunningSdkSnapshotAddsOnlyItsLaunchedRolesInStableLabelOrder() =
        withConsole { console ->
            val notices = observedInventory()
            publish(console, session(listOf(server, editor)))
            assertEquals(listOf(editor, server), controls.activeRuns(target))
            assertEquals(listOf(target, target), notices)
            assertTrue(console.text().contains("Process started · editor · desktop-packaged · process 542"))
            assertTrue(console.text().contains("Process started · server · desktop-packaged · process 543"))
        }

    fun testRepeatedNativeSnapshotDoesNotAnnounceTheSameProcessesOrInventoryTwice() =
        withConsole { console ->
            val notices = observedInventory()
            val active = session(listOf(editor, server))
            publish(console, active)
            publish(console, active)
            val lines = console.text().lines()
            assertEquals(2, lines.count { it.startsWith("Process started ·") })
            assertEquals(1, lines.count { it == "View Run Results · editor" })
            assertEquals(1, lines.count { it == "View Run Results · server" })
            assertEquals(listOf(target, target), notices)
        }

    fun testTerminalRoleUpdateRemovesOnlyTheRoleReportedByTheSdk() =
        withConsole { console ->
            val notices = observedInventory()
            publish(console, session(listOf(editor, server)))
            val finished = session(listOf(editor), OperationPhase.COMPLETED).copy(nativeState = "exited")
            publish(console, finished)
            assertEquals(listOf(server), controls.activeRuns(target))
            assertEquals(3, notices.size)
            assertTrue(console.text().contains("Runtime state · exited"))
            publish(console, finished)
            assertEquals(3, notices.size)
            assertEquals(listOf(server), controls.activeRuns(target))
        }

    fun testFailedRunLeavesNoActiveRoleButRetainsItsReportedStateAndReadiness() =
        withConsole { console ->
            publish(console, session(listOf(editor)).copy(nativeState = "launching", readiness = "starting"))
            publish(
                console,
                session(listOf(editor), OperationPhase.FAILED).copy(nativeState = "failed", readiness = "unavailable"),
            )
            assertEmpty(controls.activeRuns(target))
            val lines = console.text().lines()
            assertTrue(
                lines.containsAll(
                    listOf(
                        "Runtime state · launching",
                        "Runtime readiness · starting",
                        "Runtime state · failed",
                        "Runtime readiness · unavailable",
                    ),
                ),
            )
            assertEquals(1, lines.count { it.startsWith("Process started ·") })
        }

    fun testRunInventoryMatchesOwnershipAcrossWorkspaceRevisionButExcludesOtherProjects() =
        withConsole { console ->
            publish(console, session(listOf(editor)))
            assertEquals(
                listOf(editor),
                controls.activeRuns(target.copy(workspace = target.workspace.copy(revision = 8))),
            )
            assertEmpty(
                controls.activeRuns(
                    target.copy(workspace = target.workspace.copy(root = URI("file:///other-course/"))),
                ),
            )
            assertEmpty(controls.activeRuns(target.copy(module = ":tools")))
            assertEmpty(controls.activeRuns(target.copy(target = "preview")))
        }

    fun testAnUnboundRuntimeRoleCanAppearInTheConsoleButNotInAnyTargetInventory() =
        withConsole { console ->
            val notices = observedInventory()
            val unbound = editor.copy(build = build.copy(target = null))
            publish(console, session(listOf(unbound)))
            assertEmpty(notices)
            assertEmpty(controls.activeRuns(target))
            assertTrue(console.text().contains("Process started · editor"))
        }

    fun testNativeRuntimeBindingReportsItsWorldAndDeviceInsteadOfThePlanningDestination() =
        withConsole { console ->
            val binding = SdkRuntimeBinding("runtime-build", "android:sarga-tablet", "client", "BeaconCourse")
            val launched = editor.copy(nativeBinding = binding)
            publish(console, session(listOf(launched)).copy(readiness = "ready"))
            assertTrue(
                console.text().lines().contains(
                    "Process started · client · android:sarga-tablet · BeaconCourse · process 542",
                ),
            )
            assertTrue(console.text().lines().contains("Runtime readiness · ready"))
            assertTrue(console.text().lines().contains("View Run Results · editor"))
            assertEquals(listOf(launched), controls.activeRuns(target))
        }

    fun testVerifiedInstallationIsPresentedOnceWithItsExactAppAndNativeDevice() =
        withConsole { console ->
            val install =
                InstallReceipt(
                    "course-tablet-install",
                    checkNotNull(build.receiptId),
                    build.identity,
                    ":course-play",
                    "client",
                    "android:sarga-tablet",
                    "com.course.beacon",
                    "emulator-5554",
                )
            val active = session(listOf(editor)).copy(installReceiptId = install.receiptId, installation = install)
            publish(console, active)
            publish(console, active)
            val line =
                listOf(
                    "Install receipt",
                    install.receiptId,
                    install.applicationId,
                    install.nativeDeviceId,
                    install.destinationId,
                ).joinToString(" · ")
            assertEquals(1, console.text().lines().count { it == line })
        }

    fun testInstallationWithNoOptionalNativeEvidenceShowsTheSdkReceiptWithoutInventingFields() =
        withConsole { console ->
            publish(console, session(listOf(editor)).copy(installReceiptId = "verified-course-install"))
            assertEquals(
                listOf("Install receipt · verified-course-install"),
                console.text().lines().filter {
                    it.startsWith("Install receipt")
                },
            )
            assertFalse(console.text().contains("Runtime readiness ·"))
        }

    fun testRunEvidenceShowsSharedLogsForBothRolesAndTheExactReceipt() =
        withConsole { console ->
            val local = Files.createTempFile("course-runtime-", ".log").toRealPath()
            try {
                Files.writeString(local, "Beacon session started")
                val log = build.copy(uri = local.toUri(), format = "log", receiptId = "course-run-log")
                val live = URI("sarga://runtime/course/live")
                publish(console, session(listOf(editor, server)).copy(logs = listOf(log), liveLogs = listOf(live)))
                val lines = console.text().lines()
                assertTrue(lines.contains("Shared runtime logs · editor, server"))
                assertTrue(lines.contains(live.toString()))
                assertTrue(lines.contains("${log.format} · ${log.identity} · ${log.uri}"))
                assertEquals("Beacon session started", Files.readString(local))
            } finally {
                Files.deleteIfExists(local)
            }
        }

    fun testSingleRoleLogsDoNotUseTheSharedLogLabel() =
        withConsole { console ->
            val live = URI("sarga://runtime/course/editor")
            publish(console, session(listOf(editor)).copy(liveLogs = listOf(live)))
            val lines = console.text().lines()
            assertTrue(lines.contains("Runtime logs · editor"))
            assertTrue(lines.contains(live.toString()))
            assertFalse(lines.any { it.startsWith("Shared runtime logs") })
        }

    fun testPublicAttachPromptsForTheSelectedSdkRoleAndKeepsItRunningWhenDeclined() =
        withConsole { console ->
            publish(console, session(listOf(server, editor)))
            select("Sarga Runtime Role") { labels ->
                assertEquals(
                    listOf("editor · desktop-packaged · process 542", "server · desktop-packaged · process 543"),
                    labels,
                )
                labels.last()
            }
            val reviewed = dialogMessages(Messages.NO) { interact { controls.attach() } }
            assertEquals(listOf("Attach to server · desktop-packaged · process 543?"), reviewed)
            assertEquals(listOf(editor, server), controls.activeRuns(target))
        }

    fun testPublicRerunKeepsTheOriginalRoleWhenTheExactSavedBuildReviewIsDeclined() =
        withConsole { console ->
            publish(console, session(listOf(editor, server)))
            select("Sarga Runtime Role") { labels -> labels.single { it.startsWith("editor ·") } }
            val reviewed = dialogMessages(Messages.NO) { interact { controls.rerun() } }
            assertEquals(listOf("Rerun ${build.identity} on editor · desktop-packaged · process 542?"), reviewed)
            assertEquals(listOf(editor, server), controls.activeRuns(target))
        }

    fun testCancellingRuntimeRolePickerDoesNotSendStopForAnotherRole() =
        withConsole { console ->
            publish(console, session(listOf(editor, server)))
            select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.startsWith("server ·") }
            }
            val messages = dialogMessages(Messages.NO) { interact { controls.stop() } }
            assertEmpty(messages)
            assertEquals(listOf(editor, server), controls.activeRuns(target))
        }

    fun testStopWithNoKnownRunReportsNoEligibleRole() {
        val messages = dialogMessages(Messages.OK) { interact { controls.stop() } }
        assertEquals(listOf("Sarga returned no eligible selections."), messages)
        assertEmpty(controls.activeRuns(target))
    }

    fun testCancellingRuntimeInspectionAtRoleSelectionPreservesTheCurrentConsole() =
        withConsole { console ->
            publish(console, session(listOf(editor)))
            select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
            val messages = dialogMessages(Messages.NO) { interact { controls.inspect(null, capture = true) } }
            assertEmpty(messages)
            assertEquals(listOf(editor), controls.activeRuns(target))
        }

    fun testCompletedRolesRemainReviewableInTheHistoryPickerWithoutReturningToActiveInventory() =
        withConsole { console ->
            publish(console, session(listOf(editor), OperationPhase.COMPLETED))
            assertEmpty(controls.activeRuns(target))
            select("Sarga Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("editor · desktop-packaged · process 542"), labels)
                labels.single()
            }
            val messages = dialogMessages(Messages.NO) { interact { controls.rerun() } }
            assertEmpty(messages)
            assertEmpty(controls.activeRuns(target))
        }

    private fun dialogMessages(
        response: Int,
        exercise: () -> Unit,
    ): List<String> {
        val messages = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                messages += message
                response
            }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        return messages
    }

    private fun session(
        roles: List<RunRef>,
        phase: OperationPhase = OperationPhase.RUNNING,
    ): RunSession {
        val grant = ActionGrant(target.workspace, "run", true, target.graphFingerprint, "Review runtime fixture")
        val request =
            LaunchRequest(
                target,
                build,
                destination.id,
                "development",
                ":course-play",
                null,
                emptyList(),
                roles.map { it.role },
                false,
                grant,
            )
        return RunSession("course-run", LaunchPlan(request, destination, build, emptyList()), roles, phase, emptyList())
    }

    private fun withConsole(exercise: (RunContentDescriptor) -> Unit) {
        val descriptors = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { descriptors.add(it) }
        interact { project.service<IntellijEvidenceViews>().console("Sarga Course Run") }
        exercise(descriptors.single())
    }

    private fun observedInventory(): List<TargetRef> {
        val changes = mutableListOf<TargetRef>()
        project.messageBus.connect(testRootDisposable).subscribe(
            IntellijInventoryListener.TOPIC,
            object : IntellijInventoryListener {
                override fun activeRunsChanged(target: TargetRef) {
                    changes += target
                }
            },
        )
        return changes
    }

    private fun publish(
        descriptor: RunContentDescriptor,
        update: RunSession,
    ) {
        interact { controls.recordSession(descriptor.executionConsole as ConsoleViewImpl, update) }
    }

    private fun RunContentDescriptor.text(): String {
        val console = executionConsole as ConsoleViewImpl
        console.flushDeferredText()
        return checkNotNull(console.editor).document.text
    }
}
