package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.ui.UiInterceptors
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JList

internal class IntellijGameSelectionTest : IntellijSdkPlatformTestCase() {
    fun testPackagedDesktopIsPreselectedAndCancellationKeepsTheCourseUnbuilt() {
        assertTrue(GraphicsEnvironment.isHeadless())
        val (_, target) = imported("SARGA_INTELLIJ_COURSE_PROJECT", "course")
        intercept("Sarga Run Destination") { list ->
            assertTrue(list.selectedValue.toString().startsWith("desktop-packaged ·"))
            DialogWrapper.OK_EXIT_CODE
        }
        intercept("Sarga Build Action") { list ->
            assertTrue(
                (0 until list.model.size).map(list.model::getElementAt).any {
                    it.toString().startsWith("unreal-package-course ·")
                },
            )
            DialogWrapper.CANCEL_EXIT_CODE
        }
        val choices = IntellijRunSelection(requests)
        assertNull(interact { choices.buildAndLaunch(target) })

        val unavailable =
            interact { runCatching { choices.destination(target, "retired-desktop-profile") }.exceptionOrNull() }
        assertEquals("The configured Sarga run destination is unavailable.", unavailable?.message)
    }

    fun testConfiguredGameReviewsTheDestinationBoundBuildAndExactLaunchEntry() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-course-build-review-").toRealPath()
        try {
            copyCourseFixtureWithPlans(source, scratch)
            val snapshot = importedProject(scratch, "course")
            verifyConfiguredGameReview(snapshot.targets.single { it.ref.target == "course" }.ref)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    fun testContextualCourseRunBindsTheExactSdkEntryAndPreselectedDesktopAcrossBothReviews() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-contextual-course-").toRealPath()
        try {
            copyCourseFixtureWithPlans(source, scratch)
            val snapshot = importedProject(scratch, "course")
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val selection = IntellijActionSelection(IntellijActionSubject(target = target), target.workspace)
            val context = interact { requests.actionContext(selection) }
            val run =
                context.actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single { it.entryId == ":course-play" }
            val pack =
                context.actions
                    .single { it.id == "game.build" }
                    .candidates
                    .single { it.buildAction?.id == "unreal-package-course" }
            val role = checkNotNull(run.role)
            assertEquals("unreal-package-course", run.buildAction?.id)
            assertEquals("unreal-package-course", pack.buildAction?.id)
            assertNull(pack.entryId)
            val descriptor = generateCourseDescriptor(target)
            val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
            intercept("Sarga Run Destination") { list ->
                assertTrue(list.selectedValue.toString().startsWith("desktop-packaged ·"))
                DialogWrapper.OK_EXIT_CODE
            }
            select("Sarga Build Input · project") { labels ->
                labels.single { it.startsWith("${descriptor.receiptId} ·") && it.endsWith(descriptor.uri.toString()) }
            }
            val reviews = mutableListOf<String>()
            val previous =
                TestDialogManager.setTestDialog { text ->
                    reviews += text
                    Messages.YES
                }
            val request =
                try {
                    checkNotNull(
                        interact { IntellijRunSelection(requests).contextualBuildAndLaunch(target, run, "", false) },
                    )
                } finally {
                    TestDialogManager.setTestDialog(previous)
                }
            assertEquals(2, reviews.size)
            assertTrue(reviews[0].contains("Destination · desktop-packaged"))
            assertTrue(reviews[0].contains("Role · $role"))
            assertTrue(reviews[1].contains(":course-play"))
            assertEquals("desktop-packaged", request.build.destinationId)
            assertEquals(request.build.destinationId, request.launch.destinationId)
            assertEquals(listOf(role), request.launch.roles)
            assertEquals(":course-play", request.launch.entry)
            val reviewedDescriptor = checkNotNull(request.build.inputReceipts?.get("project"))
            assertEquals(descriptor.receiptId, reviewedDescriptor.receiptId)
            assertEquals(descriptor.identity, reviewedDescriptor.identity)
            assertEquals(descriptor.uri, reviewedDescriptor.uri)
            assertEquals(descriptor.target, reviewedDescriptor.target)
            assertEquals(request.build.approvalFingerprint, request.build.grant.selectionFingerprint)
            assertEquals(before, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun verifyConfiguredGameReview(target: TargetRef) {
        val descriptor = generateCourseDescriptor(target)
        val destination = "desktop-packaged"
        val action =
            interact {
                requests.read { it.destinationBuildActions(DestinationBuildQuery(target, destination)) }
            }.single { it.id == "unreal-package-course" }
        val role = action.roles.first()
        val entry = ":course-play"
        val configured = ConfiguredRun(target.module, target.target, destination, role, action.id, entry)
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        select("Sarga Build Action") { labels -> labels.single { it.startsWith(action.id + " ·") } }
        select("Sarga Build Input · project") { labels ->
            labels.single { it.startsWith("${descriptor.receiptId} ·") && it.endsWith(descriptor.uri.toString()) }
        }

        val reviews = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                reviews += message
                Messages.YES
            }
        val selection =
            try {
                checkNotNull(interact { IntellijRunSelection(requests).buildAndLaunch(target, configured) })
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
        assertEquals(2, reviews.size)
        assertTrue(reviews[0].contains("Destination · $destination"))
        assertTrue(reviews[0].contains(action.inputRevision))
        assertTrue(reviews[0].contains("project · ${descriptor.receiptId} · ${descriptor.identity}"))
        assertTrue(reviews[1].lines().takeLast(4).containsAll(listOf(target.target, destination, role, entry)))
        assertEquals(action, selection.build.declaredAction)
        assertEquals(
            descriptor.receiptId,
            selection.build.inputReceipts
                ?.get("project")
                ?.receiptId,
        )
        assertEquals(
            descriptor.identity,
            selection.build.inputReceipts
                ?.get("project")
                ?.identity,
        )
        assertEquals(selection.build.approvalFingerprint, selection.build.grant.selectionFingerprint)
        assertEquals(destination, selection.build.destinationId)
        assertEquals(destination, selection.launch.destinationId)
        assertEquals(entry, selection.launch.entry)
        assertEquals(listOf(role), selection.launch.roles)
        assertEquals(action.variant, selection.launch.variant)
        val after = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        assertEquals(before, after)
    }

    fun testLocalBuildRejectsAnUnqualifiedTaskAndReviewsTheDeclaredGradlePath() {
        val (_, target) = imported("SARGA_LSP_DISTANCE_PROJECT", "smoke")
        val choices = IntellijRunSelection(requests)
        val invalid = interact { runCatching { choices.buildRequest(target, null, "test") }.exceptionOrNull() }
        assertEquals("Enter compile or a declared Gradle task path.", invalid?.message)

        var reviewed = false
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains(target.target))
                assertTrue(message.contains("with :test for jvm · any"))
                reviewed = true
                Messages.YES
            }
        try {
            val selection = checkNotNull(interact { choices.buildRequest(target, null, ":test") })
            assertTrue(reviewed)
            assertEquals(target, selection.target)
            assertEquals(":test", selection.action)
            assertEquals("jvm", selection.platform)
            assertEquals("any", selection.architecture)
            assertEquals(target.graphFingerprint, selection.grant.selectionFingerprint)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
        assertEquals(before, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
    }

    fun testSavedEditorEntryRejectsAChangedBuildVariantAtDestinationDiscovery() {
        val (target, offered) = courseEntry()
        val previous = checkNotNull(offered.buildAction)
        val candidate = offered.copy(buildAction = previous.copy(variant = "older-editor-variant"))
        val failure =
            interact {
                runCatching {
                    IntellijRunSelection(
                        requests,
                    ).prepareEntry(target, candidate, "desktop-packaged", debug = false)
                }.exceptionOrNull()
            }
        assertEquals(
            "The selected Sarga entry and role have no matching build for desktop-packaged.",
            failure?.message,
        )
    }

    fun testSavedEditorEntryRejectsASupersededActionIdAtDestinationDiscovery() {
        val (target, offered) = courseEntry()
        val previous = checkNotNull(offered.buildAction)
        val candidate = offered.copy(buildAction = previous.copy(id = "retired-course-package"))
        val failure =
            interact {
                runCatching {
                    IntellijRunSelection(
                        requests,
                    ).prepareEntry(target, candidate, "desktop-packaged", debug = false)
                }.exceptionOrNull()
            }
        assertEquals(
            "The selected Sarga entry and role have no matching build for desktop-packaged.",
            failure?.message,
        )
    }

    fun testCancellingTheManagedDestinationPickerLeavesNoDebugBuildSelection() {
        val (target, offered) = courseEntry()
        intercept("Sarga Run Destination") { list ->
            val rows = (0 until list.model.size).map(list.model::getElementAt).map { it.toString() }
            assertTrue(rows.any { it.startsWith("desktop-packaged ·") })
            DialogWrapper.CANCEL_EXIT_CODE
        }
        assertNull(interact { IntellijRunSelection(requests).prepareEntry(target, offered, "", debug = true) })
    }

    fun testRunSavedEntryWithoutLaunchableReceiptsOffersAnExplicitBuildFirstDiagnostic() {
        val (target, offered) = courseEntry()
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        assertTrue(before.none { it.launch != null && offered.entryId in checkNotNull(it.launch).entries })
        val failure =
            interact {
                runCatching {
                    IntellijRunSelection(
                        requests,
                    ).contextualSavedLaunch(target, offered, "desktop-packaged")
                }.exceptionOrNull()
            }
        assertEquals("Build a launchable Sarga archive for the selected entry and role first.", failure?.message)
        assertEquals(before, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
    }

    private fun courseEntry(): Pair<TargetRef, IntellijActionCandidate> {
        val (_, target) = imported("SARGA_INTELLIJ_COURSE_PROJECT", "course")
        val selection = IntellijActionSelection(IntellijActionSubject(target = target), target.workspace)
        val context = interact { requests.actionContext(selection) }
        val entry =
            context.actions
                .single { it.id == "game.run" }
                .candidates
                .single { it.entryId == ":course-play" }
        return target to entry
    }

    private fun generateCourseDescriptor(target: TargetRef): ArtefactRef {
        val action = "unreal-generate-course"
        select("Sarga Build Action") { labels -> labels.single { it.startsWith("$action ·") } }
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains(action))
                Messages.YES
            }
        try {
            val selection =
                checkNotNull(interact { IntellijBuildChoices(requests).choose(target, actionId = action) { null } })
            val output =
                interact(180_000) {
                    requests.run<BuildOutput>(
                        "Generate Course descriptor",
                        selection,
                        send = SargaWorkflowServer::build,
                    )
                }
            val descriptor = checkNotNull(output.primary)
            assertNotNull(descriptor.receiptId)
            val file = Path.of(descriptor.uri)
            assertEquals("Course.uproject", file.fileName.toString())
            assertTrue(Files.isRegularFile(file))
            return descriptor
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun intercept(
        title: String,
        selection: (JList<*>) -> Int,
    ) {
        UiInterceptors.register(
            object : UiInterceptors.UiInterceptor<DialogWrapper>(DialogWrapper::class.java) {
                override fun doIntercept(dialog: DialogWrapper) {
                    assertEquals(title, dialog.title)
                    dialog.close(selection(dialog.preferredFocusedComponent as JList<*>))
                }
            },
        )
    }
}
