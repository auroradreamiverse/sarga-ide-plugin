package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijWorkflowActionRoutesTest : IntellijSdkPlatformTestCase() {
    fun testTargetBuildOpensTheDeclaredBuildPickerBeforeAnySdkOperation() =
        withCourse(useRunFixture = true) { course, _ ->
            val builds = IntellijBuildChoices(requests)
            val expected = interact { builds.catalogue(course.target, null) }.map(builds::label)
            val packageAction = expected.single { it.startsWith("unreal-package-course ·") }
            val choices =
                dismissPicker("Sarga.Build", course.file, "Sarga Build Action") {
                    it.single { row -> row == packageAction }
                }
            assertEquals(expected + "SDK compile command or Gradle task", choices)
        }

    fun testRunFromActionRegistryOpensTheDefaultDesktopDestination() =
        withCourse(useRunFixture = true) { course, _ ->
            val destinations = dismissPicker("Sarga.BuildAndRun", course.file, "Sarga Run Destination") { it.first() }
            assertTrue(destinations.first().startsWith("desktop-packaged ·"))
        }

    fun testDebugFromActionRegistryReviewsStartupModeBeforeAnyBuildOrLaunch() =
        withCourse { course, _ ->
            val modes = dismissPicker("Sarga.Debug", course.file, "Sarga Debugger Startup") { it.first() }
            assertEquals(listOf("Stop before game starts", "Attach after startup"), modes)
        }

    fun testLaunchSavedDoesNotTreatAProjectDescriptorAsALaunchableBuild() =
        withCourse { course, _ ->
            val outputs = interact { readSavedArtefacts(requests, course.target) }
            assertTrue(outputs.isNotEmpty())
            assertTrue(
                outputs.none {
                    it.ref.launch != null ||
                        (it.ref.receiptId == null && it.ref.format in setOf("jar", "splan"))
                },
            )
            val error = declineDialog("Sarga.LaunchSaved", course.file)
            assertEquals("Build a launchable Sarga archive first.", error)
        }

    fun testAttachStopRerunAndCaptureWithNoManagedRoleStayInTheRolePicker() =
        withCourse { course, _ ->
            for (id in listOf("Sarga.Attach", "Sarga.Stop", "Sarga.Rerun")) {
                assertEquals(id, "Sarga returned no eligible selections.", declineDialog(id, course.file))
            }
        }

    fun testSavedArtefactsFromRegistryPreserveTheSelectedReceiptIdAndDigest() =
        withCourse { course, _ ->
            val descriptor = course.descriptor()
            val saved =
                dismissPicker("Sarga.Artefact", course.file, "Saved Artefact") { rows ->
                    rows.single { it.contains(checkNotNull(descriptor.receiptId)) }
                }
            assertTrue(saved.any { it.contains(checkNotNull(descriptor.receiptId)) })
        }

    fun testPipelineExaminationAndExecutionAskForDiscoveryBeforeResolvingAnyStages() =
        withCourse { course, _ ->
            for (id in listOf("Sarga.Pipeline", "Sarga.RunPipeline")) {
                val prompt = declineDialog(id, course.file)
                assertEquals("Discover the SDK pipelines for ${course.target.target}?", prompt)
            }
        }

    fun testExactPipelineLookupUsesTheSdkRegistrationIdentityAndRevision() =
        withCourse(useRunFixture = true) { course, _ ->
            val known =
                interact {
                    requests.query<Page<PipelineEntry>>(
                        BoardList(course.target, null),
                        SargaWorkflowServer::listedPipelines,
                    )
                }
            val exact = known.items.single { it.id == ":course-artefacts" }
            assertEquals(exact, interact { IntellijProjectInventory(requests).pipeline(course.target, exact.id) })
        }

    private fun withCourse(
        useRunFixture: Boolean = false,
        exercise: (Course, ToolWindow) -> Unit,
    ) {
        val root =
            if (useRunFixture) {
                environmentPath("SARGA_INTELLIJ_COURSE_PROJECT").toUri()
            } else {
                val evidence = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE")
                val archived =
                    decode<ProjectSnapshot>(
                        JsonParser
                            .parseString(Files.readString(evidence.resolve("current/course-project.json")))
                            .asJsonObject
                            .get("value"),
                    )
                archived.workspace.root
            }
        val snapshot = interact { requests.read { it.openProject(OpenProject(root)) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val file = checkNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        val adapter = project.service<IntellijAdapter>()
        adapter.projectChanged(ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false))
        UIUtil.dispatchAllInvocationEvents()
        val manager = ToolWindowManager.getInstance(project)
        val existing = manager.getToolWindow("Sarga")
        val window = existing ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        val before = interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()
        try {
            exercise(Course(target, file), window)
            assertEquals(before, interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet())
        } finally {
            if (existing == null) manager.unregisterToolWindow("Sarga")
        }
    }

    private fun declineDialog(
        id: String,
        file: VirtualFile,
    ): String {
        val prompt = CompletableDeferred<String>()
        val prior =
            TestDialogManager.setTestDialog {
                prompt.complete(it)
                Messages.NO
            }
        try {
            fire(id, file)
            return interact(20_000) { prompt.await() }
        } finally {
            TestDialogManager.setTestDialog(prior)
        }
    }

    private fun dismissPicker(
        id: String,
        file: VirtualFile,
        title: String,
        pick: (List<String>) -> String,
    ): List<String> {
        val options = CompletableDeferred<List<String>>()
        select(title, exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            pick(labels).also { options.complete(labels) }
        }
        fire(id, file)
        return interact(20_000) { options.await() }
    }

    private fun fire(
        id: String,
        file: VirtualFile,
    ) {
        val registered = checkNotNull(ActionManager.getInstance().getAction(id))
        val data =
            SimpleDataContext
                .builder()
                .add(
                    CommonDataKeys.PROJECT,
                    project,
                ).add(CommonDataKeys.VIRTUAL_FILE, file)
                .build()
        val event = AnActionEvent.createFromDataContext(ActionPlaces.PROJECT_VIEW_POPUP, null, data)
        registered.update(event)
        assertTrue("The adapter should offer $id for the retained target.", event.presentation.isEnabled)
        registered.actionPerformed(event)
    }

    private inner class Course(
        val target: TargetRef,
        val file: VirtualFile,
    ) {
        fun descriptor(): ArtefactRef =
            interact { readSavedArtefacts(requests, target) }.single { it.metadata["stageId"] == "descriptor" }.ref
    }
}
