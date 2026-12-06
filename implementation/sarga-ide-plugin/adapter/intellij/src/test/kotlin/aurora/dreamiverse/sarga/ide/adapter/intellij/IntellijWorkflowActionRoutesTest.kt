package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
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
    fun testRefreshReviewsTheExactProjectBeforeImportingTheGradleGraph() =
        withCourse { course, _ ->
            val prompt = declineDialog("Sarga.Refresh", course.file)
            assertTrue(prompt.startsWith("Evaluate the Gradle graph for "))
            assertTrue(
                prompt.contains(
                    course.target.workspace.root
                        .toASCIIString(),
                ),
            )
        }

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
            for (id in listOf("Sarga.Attach", "Sarga.Stop", "Sarga.Rerun", "Sarga.CaptureRuntime")) {
                assertEquals(id, "Sarga returned no eligible selections.", declineDialog(id, course.file))
            }
        }

    fun testRuntimeInspectWithoutAnActiveRoleOffersSavedEvidence() =
        withCourse { course, _ ->
            val modes = dismissPicker("Sarga.InspectRuntime", course.file, "Sarga Runtime Inspection") { it.single() }
            assertEquals(listOf("Saved evidence"), modes)
        }

    fun testRuntimeInspectReportsNoCapturesForTheExactSelectedTarget() =
        withCourse { course, _ ->
            select("Sarga Runtime Inspection") { it.single { mode -> mode == "Saved evidence" } }
            val error = declineDialog("Sarga.InspectRuntime", course.file)
            assertEquals("No saved SDK runtime captures are available for this target.", error)
        }

    fun testTestsActionOffersProjectDiscoveryAndKeepsTheExactTargetWhenCancelled() =
        withCourse { course, _ ->
            val sources =
                dismissPicker("Sarga.Tests", course.file, "Sarga Test Discovery Source") {
                    it.single { row -> row == "Project tests" }
                }
            assertEquals("Project tests", sources.first())
        }

    fun testRetryFromRegistryReportsThatTheSelectedTargetHasNoSavedMatrix() =
        withCourse { course, _ ->
            assertEquals(
                "No retained test matrix is available for this target.",
                declineDialog("Sarga.RetryTest", course.file),
            )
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

    fun testAssetBrowseAndConvertCancelAtTheSameSearchBoundaryWithoutRequestingARecipe() =
        withCourse { course, _ ->
            for (id in listOf("Sarga.Asset", "Sarga.ConvertAsset")) {
                val prompt = CompletableDeferred<String>()
                val prior =
                    TestDialogManager.setTestInputDialog {
                        prompt.complete(it)
                        null
                    }
                try {
                    fire(id, course.file)
                    assertEquals("Asset name or path", interact(20_000) { prompt.await() })
                } finally {
                    TestDialogManager.setTestInputDialog(prior)
                }
            }
        }

    fun testMediaPreviewRenderAndNativeOpenEachSelectTheExactSavedSourceBeforeProceeding() =
        withCourse { course, _ ->
            val descriptor = course.descriptor()
            for ((id, picker) in listOf(
                "Sarga.Media" to "Sarga Media Source",
                "Sarga.Render" to "Sarga Media Source",
                "Sarga.OpenNative" to "Sarga Native Tool Output",
            )) {
                val candidates =
                    dismissPicker(id, course.file, picker) {
                        it.single { row -> row.contains(descriptor.identity) }
                    }
                assertTrue(id, candidates.any { it.contains(descriptor.identity) })
            }
        }

    fun testDeliveryStatusFromRegistryDoesNotOfferAnotherTargetsReceipts() =
        withCourse { course, _ ->
            assertEquals("Sarga returned no eligible selections.", declineDialog("Sarga.DeliveryStatus", course.file))
        }

    fun testRegisteredProjectAndInspectionActionsAreDisabledWithoutAnEditorProject() {
        for (id in listOf(
            "Sarga.NewProject",
            "Sarga.NewModule",
            "Sarga.NewSubmodule",
            "Sarga.ImportProject",
            "Sarga.SelectTarget",
            "Sarga.InspectTarget",
        )) {
            val action = checkNotNull(ActionManager.getInstance().getAction(id)) { id }
            val event =
                AnActionEvent.createFromDataContext(
                    ActionPlaces.PROJECT_VIEW_POPUP,
                    null,
                    DataContext.EMPTY_CONTEXT,
                )
            assertEquals(id, ActionUpdateThread.BGT, action.actionUpdateThread)
            action.update(event)
            assertFalse(id, event.presentation.isEnabled)
            action.actionPerformed(event)
        }
    }

    fun testRegisteredNewProjectOpensOnlyTheNativeDialectChoiceBeforeWriterAdmission() =
        withCourse { course, _ ->
            val dialects = dismissPicker("Sarga.NewProject", course.file, "Sarga Project Dialect") { it.first() }
            assertEquals(listOf("KOTLIN", "JAVA"), dialects)
        }

    fun testRegisteredNewModuleOffersOnlyProjectCompatibleStarterChoicesBeforeWriting() =
        withCourse { course, _ ->
            val starters = dismissPicker("Sarga.NewModule", course.file, "Sarga Starter") { it.first() }
            val query =
                ScaffoldStarterQuery(
                    course.target.workspace,
                    course.target.workspace.root,
                    "module",
                    course.target.sdk,
                    course.target.dialect,
                )
            val published =
                interact { requests.read { it.projectStarters(query) } }
                    .filter { it.wrapperMode == "preserve" }
            assertTrue(
                starters.toString(),
                starters.all { label ->
                    label == "Empty module" || published.any { label.startsWith("${it.id} ·") }
                },
            )
        }

    fun testRegisteredSelectTargetShowsTheActualDeclaredOwnerAndSdk() =
        withCourse { course, _ ->
            val choices =
                dismissPicker("Sarga.SelectTarget", course.file, "Sarga Target") { options ->
                    options.single { it == "${course.target.module} · ${course.target.target} · ${course.target.sdk}" }
                }
            assertTrue(choices.any { it.endsWith(" · ${course.target.sdk}") })
        }

    fun testRegisteredNewProjectRejectsSelectingAnArbitrarySourceFileAsADestination() =
        withCourse { course, _ ->
            val root = course.file.toNioPath()
            VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
            val path = root.resolve("course-artefacts.yaml")
            val file = checkNotNull(VfsUtil.findFile(path, true))
            select("Sarga Project Dialect") { it.single { name -> name == "KOTLIN" } }
            assertEquals("Select a folder for the new Sarga project.", declineDialog("Sarga.NewProject", file))
        }

    fun testRegisteredProjectStarterUsesTheChosenDialectAndCanBeDismissedWithoutCreatingFiles() =
        withCourse { course, _ ->
            val root = course.file.toNioPath()
            val before = Files.list(root).use { it.toList().toSet() }
            for (dialect in listOf("KOTLIN", "JAVA")) {
                select("Sarga Project Dialect") { it.single { name -> name == dialect } }
                val choices = dismissPicker("Sarga.NewProject", course.file, "Sarga Starter") { it.first() }
                assertTrue(dialect, choices.any { it == "Empty project" })
                assertEquals(before, Files.list(root).use { it.toList().toSet() })
            }
        }

    fun testRegisteredNewProjectValidatesTheDirectoryBeforeRequestingAWriteReview() =
        withCourse { course, _ ->
            val root = course.file.toNioPath()
            val before = Files.list(root).use { it.toList().toSet() }
            val input =
                TestDialogManager.setTestInputDialog { prompt ->
                    assertEquals("Directory name", prompt)
                    "../outside-review"
                }
            try {
                select("Sarga Project Dialect") { it.single { name -> name == "KOTLIN" } }
                select("Sarga Starter") { it.single { row -> row == "Empty project" } }
                val error = declineDialog("Sarga.NewProject", course.file)
                assertEquals("Use letters, digits, hyphens, or underscores in the directory name.", error)
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
            assertEquals(before, Files.list(root).use { it.toList().toSet() })
        }

    fun testRegisteredNewProjectAllowsCancellingTheDirectoryWithoutAnApplyReview() =
        withCourse { course, _ ->
            val received = CompletableDeferred<String>()
            val input =
                TestDialogManager.setTestInputDialog { prompt ->
                    received.complete(prompt)
                    null
                }
            try {
                select("Sarga Project Dialect") { it.single { name -> name == "KOTLIN" } }
                select("Sarga Starter") { it.single { row -> row == "Empty project" } }
                fire("Sarga.NewProject", course.file)
                assertEquals("Directory name", interact { received.await() })
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
        }

    fun testRegisteredNewProjectCanDeclineItsExactEmptyScaffoldWithoutWritingFiles() {
        val root = Files.createTempDirectory("sarga-intellij-scaffold-review-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        try {
            VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
            val file = checkNotNull(VfsUtil.findFile(root, true))
            val opened = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            adapter.projectChanged(ProjectChange(opened.workspace.root, opened, false))
            UIUtil.dispatchAllInvocationEvents()
            val old =
                TestDialogManager.setTestInputDialog { prompt ->
                    assertEquals("Directory name", prompt)
                    "course-preview"
                }
            try {
                select("Sarga Project Dialect") { it.single { name -> name == "KOTLIN" } }
                select("Sarga Starter") { it.single { row -> row == "Empty project" } }
                val review = declineDialog("Sarga.NewProject", file)
                assertTrue(review, review.contains(root.resolve("course-preview").toString()))
                assertTrue(review, review.contains("sarga.project.json"))
            } finally {
                TestDialogManager.setTestInputDialog(old)
            }
            assertFalse(Files.exists(root.resolve("course-preview")))
        } finally {
            adapter.projectChanged(ProjectChange(root.toUri(), null, false))
            root.toFile().deleteRecursively()
        }
    }

    fun testPipelineInventoryUsesTheSdkRegistrationIdentityAndRevision() =
        withCourse(useRunFixture = true) { course, _ ->
            val known =
                interact {
                    requests.query<Page<PipelineEntry>>(
                        BoardList(course.target, null),
                        SargaWorkflowServer::listedPipelines,
                    )
                }
            val exact = known.items.single { it.id == ":course-artefacts" }
            val children = inventory(IntellijInventorySection.PIPELINES, course.target)
            val row = children.single { it.selection == IntellijInventorySelection.Pipeline(exact) }
            assertEquals(exact.name, row.title)
            assertEquals(exact.id, row.detail)
            assertEquals(exact.ref, (row.selection as IntellijInventorySelection.Pipeline).registration.ref)
        }

    fun testAssetInventoryUsesTheExactSavedNativeAssetAndItsAvailability() =
        withCourse { course, _ ->
            val query = AssetQuery(course.target, null, null, null, null)
            val known = interact { requests.query<Page<AssetView>>(query, SargaWorkflowServer::assets) }
            val imported = known.items.first { it.asset.receiptId != null }
            val children = inventory(IntellijInventorySection.ASSETS, course.target)
            val row = children.single { it.selection == IntellijInventorySelection.Asset(imported.asset) }
            assertEquals(imported.metadata["availability"], row.detail)
            assertTrue(row.title.isNotBlank())
        }

    fun testResultInventoryDisplaysSavedPathsAndPreservesExactTargetAndReceipt() =
        withCourse { course, _ ->
            val saved = interact { readSavedArtefacts(requests, course.target) }
            val children = inventory(IntellijInventorySection.RESULTS, course.target)
            assertEquals(
                saved
                    .map {
                        it.ref
                    }.toSet(),
                children.map { (it.selection as IntellijInventorySelection.Result).ref }.toSet(),
            )
            for (row in children) {
                val ref = (row.selection as IntellijInventorySelection.Result).ref
                assertEquals(ref, saved.single { it.ref == ref }.ref)
                assertEquals(course.target, ref.target)
                assertEquals(
                    ref.uri.path
                        .trimEnd('/')
                        .substringAfterLast('/'),
                    row.title,
                )
            }
        }

    fun testUnstartedTargetHasNoRunningRolesOrPendingOperationsInItsInventory() =
        withCourse { course, _ ->
            assertEmpty(inventory(IntellijInventorySection.RUNS, course.target))
        }

    private fun inventory(
        section: IntellijInventorySection,
        target: TargetRef,
    ): List<IntellijInventoryEntry> =
        interact { IntellijProjectInventory(requests, project.service()).entries(section, target) }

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
