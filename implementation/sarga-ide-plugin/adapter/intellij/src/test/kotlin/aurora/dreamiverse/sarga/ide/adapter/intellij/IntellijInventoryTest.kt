package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

internal class IntellijInventoryTest : IntellijSdkPlatformTestCase() {
    fun testInspectTargetUsesTheSelectedOwnerAndOpensItsPublishedDeclaration() {
        val root = environmentPath("SARGA_GROUPED_ARRIVAL_PROJECT")
        VfsRootAccess.allowRootAccess(testRootDisposable, root.toString())
        val declaration = root.resolve("sarga.project.json")
        val original = Files.readAllBytes(declaration)
        val windows = ToolWindowManager.getInstance(project)
        val window = windows.getToolWindow("Sarga") ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "boards" }
        val selection = IntellijInventoryNode(target.ref.target, snapshot, target.ref.module, target.ref)
        assertTrue(ActionManager.getInstance().getAction("Sarga.InspectTarget") is InspectSargaTarget)
        select("Open Sarga Target Evidence") { choices ->
            assertTrue(choices.contains("Project declaration"))
            "Project declaration"
        }
        interact { project.service<IntellijProjectActions>().inspect(null, selection) }
        val report = window.contentManager.contents.single { it.displayName == "Sarga target · boards" }
        try {
            val text = checkNotNull(UIUtil.findComponentOfType(report.component, JBTextArea::class.java))
            assertFalse(text.isEditable)
            assertTrue(text.text.contains("Dialect · ${snapshot.dialect.id}"))
            assertTrue(text.text.contains("${target.ref.module} · ${target.ref.target}"))
            assertTrue(text.text.contains("SDK · ${target.ref.sdk} · ${target.capabilities.revision}"))
            assertEquals(
                declaration,
                FileEditorManager
                    .getInstance(project)
                    .selectedFiles
                    .single()
                    .toNioPath(),
            )
            assertTrue(original.contentEquals(Files.readAllBytes(declaration)))
        } finally {
            window.contentManager.removeContent(report, true)
        }
    }

    fun testToolWindowLoadsExactArrivalStoryboardUnderItsDeclaredTarget() {
        val root = environmentPath("SARGA_GROUPED_ARRIVAL_PROJECT")
        val windows = ToolWindowManager.getInstance(project)
        val window = windows.getToolWindow("Sarga") ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        val content =
            window.contentManager.contents.firstOrNull { it.displayName == "Projects" }
                ?: run {
                    SargaToolWindow().createToolWindowContent(project, window)
                    window.contentManager.contents.single { it.displayName == "Projects" }
                }
        try {
            val tree = checkNotNull(UIUtil.findComponentOfType(content.component, Tree::class.java))
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            val target = snapshot.targets.single { it.ref.target == "boards" }.ref
            val expected =
                interact {
                    requests
                        .query<Page<StoryboardView>>(BoardList(target, null), SargaWorkflowServer::storyboards)
                        .items
                        .single { it.title == "Arrival" }
                        .board
                }
            val section = awaitNode(tree) { it.target == target && it.section == IntellijInventorySection.STORYBOARDS }
            val owningTarget = (section.parent as DefaultMutableTreeNode).userObject as IntellijInventoryNode
            assertEquals(snapshot.workspace, owningTarget.project.workspace)
            assertEquals(snapshot.dialect, owningTarget.project.dialect)
            assertEquals(target.module, owningTarget.module)
            val sections =
                checkNotNull(section.parent as? DefaultMutableTreeNode)
                    .children()
                    .toList()
                    .map { ((it as DefaultMutableTreeNode).userObject as IntellijInventoryNode).section }
            assertEquals(IntellijInventorySection.entries.toList(), sections)
            tree.expandPath(TreePath(section.path))
            val arrived = awaitNode(tree) { it.entry?.selection == IntellijInventorySelection.Storyboard(expected) }
            val evidence = arrived.userObject as IntellijInventoryNode
            assertEquals(target, evidence.target)
            assertEquals("Arrival", evidence.entry?.title)

            project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, null, false))
            interact {
                withTimeout(15_000) {
                    while (withContext(
                            Dispatchers.EDT,
                        ) { nodes(tree).any { it.project.workspace == snapshot.workspace } }
                    ) {
                        delay(25)
                    }
                }
            }
        } finally {
            window.contentManager.removeContent(content, true)
        }
    }

    fun testProjectInspectionShowsAllTargetsInThePublishedWorkspace() {
        val snapshot = openDistanceProject()
        val node = IntellijInventoryNode(snapshot.workspace.id, snapshot)
        withInspectionWindow { window ->
            declineOpenEvidence()
            interact { project.service<IntellijProjectActions>().inspect(null, node) }
            val report = details(window, "Sarga targets · ${snapshot.workspace.id}")
            assertTrue(report.contains("Dialect · ${snapshot.dialect.id}"))
            assertTrue(report.contains("Project declaration ·"))
            assertTrue(report.contains(": · main"))
            assertTrue(report.contains(": · smoke"))
        }
    }

    fun testTargetInspectionReportsItsSdkCapabilitiesWithoutOpeningAnotherTarget() {
        val snapshot = openDistanceProject()
        val expected = snapshot.targets.single { it.ref.target == "smoke" }
        val selection = IntellijInventoryNode("smoke", snapshot, target = expected.ref)
        withInspectionWindow { window ->
            declineOpenEvidence()
            interact { project.service<IntellijProjectActions>().inspect(null, selection) }
            val report = details(window, "Sarga target · smoke")
            assertTrue(report.contains("SDK · ${expected.ref.sdk} · ${expected.capabilities.revision}"))
            assertTrue(report.contains("Available capabilities ·"))
            assertFalse(report.contains(": · main"))
        }
    }

    fun testTargetInspectionRejectsAnArchivedTargetRemovedFromItsModule() {
        val snapshot = openDistanceProject()
        val target =
            snapshot.targets
                .single { it.ref.target == "smoke" }
                .ref
                .copy(target = "retired-smoke")
        val node = IntellijInventoryNode(target.target, snapshot, target.module, target)
        val issue =
            interact {
                runCatching { project.service<IntellijProjectActions>().inspect(null, node) }.exceptionOrNull()
            }
        assertEquals("The selected Sarga target is no longer available.", issue?.message)
    }

    fun testTargetInspectionRejectsAnArchivedModuleBeforeOpeningEvidence() {
        val snapshot = openDistanceProject()
        val node = IntellijInventoryNode("Removed module", snapshot, module = ":retired")
        val issue =
            interact {
                runCatching { project.service<IntellijProjectActions>().inspect(null, node) }.exceptionOrNull()
            }
        assertEquals("The selected Sarga module is no longer available.", issue?.message)
    }

    fun testInspectionFromAFileUsesItsDeepestDeclaredTargetlessModule() =
        withEmptySubmodule { snapshot, file ->
            withInspectionWindow { window ->
                declineOpenEvidence()
                interact { IntellijTargetDetails(requests, project.service()).open(snapshot, null, file) }
                val report = details(window, "Sarga targets · :creative:notes")
                assertTrue(report.contains("No targets are declared for this selection."))
                assertTrue(report.contains(":creative:notes ·"))
                assertFalse(report.contains(": · smoke"))
            }
        }

    fun testContextualInspectionKeepsTheModulesScopeWhenTheNodeHasNoTarget() =
        withEmptySubmodule { snapshot, file ->
            val owner = ":creative:notes"
            val scope = IntellijActionScope(snapshot.workspace, null, null, owner, null)
            val anchor = IntellijActionAnchor(file, null, snapshot.workspace)
            withInspectionWindow { window ->
                declineOpenEvidence()
                interact { project.service<IntellijProjectActions>().inspectActionContext(anchor, scope, null) }
                val report = details(window, "Sarga targets · $owner")
                assertTrue(report.contains("No targets are declared for this selection."))
                assertFalse(report.contains(": · main"))
            }
        }

    fun testExpandingTheTestsSectionRetainsOneSuiteAndEveryExactSdkCase() {
        val snapshot = openDistanceProject()
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val expected = interact { requests.query<List<TestCaseRef>>(target, SargaWorkflowServer::tests) }
        assertTrue(expected.size >= 2)
        withTree(snapshot) { tree ->
            val section =
                awaitNode(tree) {
                    it.target == target && it.section == IntellijInventorySection.TESTS &&
                        it.entry == null
                }
            tree.expandPath(TreePath(section.path))
            awaitNode(tree) { node ->
                (node.entry?.selection as? IntellijInventorySelection.Test)?.let {
                    it.test.target == target && !it.suite
                } ==
                    true
            }
            val entries =
                section
                    .children()
                    .toList()
                    .map {
                        (it as DefaultMutableTreeNode).userObject as IntellijInventoryNode
                    }.map { checkNotNull(it.entry).selection as IntellijInventorySelection.Test }
            assertEquals(expected.map { it.suite }.distinct(), entries.filter { it.suite }.map { it.test.suite })
            assertEquals(expected.toSet(), entries.filterNot { it.suite }.map { it.test }.toSet())
        }
    }

    fun testExpandedRuntimeSectionTracksOnlyTheExactActiveRoleAndRemovesItOnCompletion() {
        val snapshot = openDistanceProject()
        val smoke = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val root = snapshot.targets.single { it.ref.target == "main" }.ref
        val archived = archivedBeaconRun(smoke)
        val server = archived.copy(role = "dedicated-server", processId = "882")
        val unrelated = archived.copy(id = "sibling-target", build = archived.build.copy(target = root))
        withTree(snapshot) { tree ->
            val smokeNode = runSection(tree, smoke)
            val rootNode = runSection(tree, root)
            tree.expandPath(TreePath(smokeNode.path))
            tree.expandPath(TreePath(rootNode.path))
            awaitChildren(smokeNode) { it.singleOrNull()?.toString() == "No active runs available" }
            awaitChildren(rootNode) { it.singleOrNull()?.toString() == "No active runs available" }
            withConsole { console ->
                val views = project.service<IntellijRunDebugViews>()
                try {
                    views.recordSession(
                        console,
                        recordedSession(smoke, listOf(archived, server), OperationPhase.RUNNING),
                    )
                    views.recordSession(console, recordedSession(root, listOf(unrelated), OperationPhase.RUNNING))
                    assertEquals(setOf(archived, server), awaitRoles(smokeNode, 2).toSet())
                    assertEquals(listOf(unrelated), awaitRoles(rootNode, 1))
                    views.recordSession(console, recordedSession(smoke, listOf(archived), OperationPhase.COMPLETED))
                    assertEquals(listOf(server), awaitRoles(smokeNode, 1))
                    assertEquals(listOf(unrelated), awaitRoles(rootNode, 1))
                    assertTrue(tree.isExpanded(TreePath(smokeNode.path)))
                } finally {
                    views.recordSession(
                        console,
                        recordedSession(smoke, listOf(archived, server), OperationPhase.COMPLETED),
                    )
                    views.recordSession(console, recordedSession(root, listOf(unrelated), OperationPhase.COMPLETED))
                }
            }
        }
    }

    fun testCollapsedRuntimeSectionReadsTheLatestRunOnlyWhenItIsExpandedAgain() {
        val snapshot = openDistanceProject()
        val owner = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val run = archivedBeaconRun(owner)
        withTree(snapshot) { tree ->
            val branch = runSection(tree, owner)
            val path = TreePath(branch.path)
            tree.expandPath(path)
            awaitChildren(branch) { it.singleOrNull()?.toString() == "No active runs available" }
            tree.collapsePath(path)
            withConsole { console ->
                val views = project.service<IntellijRunDebugViews>()
                try {
                    views.recordSession(
                        console,
                        recordedSession(owner, listOf(run), OperationPhase.RUNNING),
                    )
                    UIUtil.dispatchAllInvocationEvents()
                    assertFalse(tree.isExpanded(path))
                    assertEquals("No active runs available", branch.firstChild.toString())
                    tree.expandPath(path)
                    assertEquals(listOf(run), awaitRoles(branch, 1))
                } finally {
                    views.recordSession(console, recordedSession(owner, listOf(run), OperationPhase.COMPLETED))
                }
            }
        }
    }

    fun testReplacingTheTargetSnapshotRefreshesItsDeclaredRevisionInTheTree() {
        val snapshot = openDistanceProject()
        val target = snapshot.targets.single { it.ref.target == "smoke" }
        withTree(snapshot) { tree ->
            val first = awaitNode(tree) { it.target == target.ref && it.section == null }
            val revision = snapshot.workspace.copy(revision = snapshot.workspace.revision + 1)
            val nextTarget = target.ref.copy(workspace = revision, graphFingerprint = "reloaded-distance-graph")
            val revised =
                snapshot.copy(
                    workspace = revision,
                    targets =
                        snapshot.targets.map {
                            if (it.ref ==
                                target.ref
                            ) {
                                it.copy(ref = nextTarget)
                            } else {
                                it.copy(ref = it.ref.copy(workspace = revision))
                            }
                        },
                    active = nextTarget,
                )
            project.service<IntellijAdapter>().projectChanged(ProjectChange(revision.root, revised, false))
            val fresh = awaitNode(tree) { it.target == nextTarget && it.section == null }
            assertNotSame(first, fresh)
            assertFalse(nodes(tree).any { it.target == target.ref })
            assertTrue(nodes(tree).filter { it.target == nextTarget }.all { it.project.workspace == revision })
        }
    }

    private fun withTree(
        snapshot: ProjectSnapshot,
        exercise: (Tree) -> Unit,
    ) {
        val inventory = IntellijInventoryTree(project)
        try {
            val tree = checkNotNull(UIUtil.findComponentOfType(inventory.component, Tree::class.java))
            project.service<IntellijAdapter>().projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
            exercise(tree)
        } finally {
            Disposer.dispose(inventory)
        }
    }

    private fun runSection(
        tree: Tree,
        owner: TargetRef,
    ) = awaitNode(tree) { it.target == owner && it.section == IntellijInventorySection.RUNS && it.entry == null }

    private fun awaitChildren(
        branch: DefaultMutableTreeNode,
        completed: (List<Any?>) -> Boolean,
    ): List<Any?> =
        interact {
            withTimeout(12_000) {
                var entries: List<Any?>
                do {
                    entries =
                        withContext(Dispatchers.EDT) {
                            branch.children().toList().map { (it as DefaultMutableTreeNode).userObject }
                        }
                    if (!completed(entries)) delay(25)
                } while (!completed(entries))
                entries
            }
        }

    private fun awaitRoles(
        branch: DefaultMutableTreeNode,
        count: Int,
    ): List<RunRef> =
        awaitChildren(branch) { children ->
            children.size == count &&
                children.all { (it as? IntellijInventoryNode)?.entry?.selection is IntellijInventorySelection.Run }
        }.map { item ->
            val row = checkNotNull((item as IntellijInventoryNode).entry)
            val selection = row.selection as IntellijInventorySelection.Run
            assertTrue(row.detail.orEmpty().contains(selection.run.role))
            selection.run
        }

    private fun archivedBeaconRun(owner: TargetRef): RunRef {
        val evidence = environmentPath("SARGA_INTELLIJ_RESULTS_EVIDENCE")
        val response =
            JsonParser
                .parseString(
                    Files.readString(evidence.resolve("beacon-archived-run-actions.json")),
                ).asJsonObject
        val context = decode<IntellijActionContext>(response.get("value"))
        val run =
            checkNotNull(
                context.actions
                    .single { it.id == "run.results" }
                    .candidates
                    .single()
                    .workflow
                    ?.run,
            )
        return run.copy(build = run.build.copy(target = owner))
    }

    private fun recordedSession(
        owner: TargetRef,
        runs: List<RunRef>,
        phase: OperationPhase,
    ): RunSession {
        val run = runs.first()
        val destination =
            RunDestination(
                run.destinationId,
                "macos",
                "local",
                "5.8.4",
                "arm64",
                CapabilitySet(emptySet(), emptyMap(), "beacon"),
            )
        val launch =
            LaunchRequest(
                owner,
                run.build,
                run.destinationId,
                "development",
                run.entryId,
                null,
                emptyList(),
                runs.map { it.role },
                false,
                ActionGrant(owner.workspace, "run", true, owner.graphFingerprint, "Review recorded Beacon outcome"),
            )
        return RunSession(run.id, LaunchPlan(launch, destination, run.build, emptyList()), runs, phase, emptyList())
    }

    private fun withConsole(exercise: (com.intellij.execution.ui.ConsoleView) -> Unit) {
        captureRunConsoles {}
        val console = interact { project.service<IntellijEvidenceViews>().console("Archived Beacon Run") }
        exercise(console)
    }

    private fun openDistanceProject(): ProjectSnapshot {
        val root = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        return interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
    }

    private fun withEmptySubmodule(exercise: (ProjectSnapshot, VirtualFile) -> Unit) {
        val input = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val root = Files.createTempDirectory("sarga-intellij-target-details-").toRealPath()
        try {
            copyFixtureInputs(input, root)
            val file = Files.createDirectories(root.resolve("creative/notes")).resolve("Notes.sarga")
            Files.writeString(file, """val title = "Storyboard notes"""")
            val declaration = root.resolve("sarga.project.json")
            val json = JsonParser.parseString(Files.readString(declaration)).asJsonObject
            val modules = json.getAsJsonArray("projects")
            modules.add(declaredModule(":creative", "creative"))
            modules.add(declaredModule(":creative:notes", "creative/notes"))
            Files.writeString(declaration, wireJson.toJson(json))
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            assertEquals(
                root.resolve("creative/notes"),
                Path.of(checkNotNull(snapshot.declaredModules[":creative:notes"])),
            )
            assertTrue(snapshot.targets.none { it.ref.module == ":creative:notes" })
            exercise(snapshot, checkNotNull(VfsUtil.findFile(file, true)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun declaredModule(
        path: String,
        directory: String,
    ): JsonObject =
        JsonObject().apply {
            addProperty("projectPath", path)
            addProperty("directory", directory)
        }

    private fun declineOpenEvidence() =
        select("Open Sarga Target Evidence", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            labels.single { it == "Project declaration" }
        }

    private fun withInspectionWindow(exercise: (ToolWindow) -> Unit) {
        val windows = ToolWindowManager.getInstance(project)
        val existing = windows.getToolWindow("Sarga")
        val window = existing ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(window)
        } finally {
            if (existing == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun details(
        window: ToolWindow,
        heading: String,
    ): String {
        val tab = checkNotNull(window.contentManager.selectedContent)
        assertEquals(heading, tab.displayName)
        val text = checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java))
        assertFalse(text.isEditable)
        return text.text
    }

    private fun awaitNode(
        tree: Tree,
        match: (IntellijInventoryNode) -> Boolean,
    ): DefaultMutableTreeNode =
        interact {
            withTimeout(15_000) {
                var matching = withContext(Dispatchers.EDT) { find(tree, match) }
                while (matching == null) {
                    delay(25)
                    matching = withContext(Dispatchers.EDT) { find(tree, match) }
                }
                checkNotNull(matching)
            }
        }

    private fun find(
        tree: Tree,
        match: (IntellijInventoryNode) -> Boolean,
    ): DefaultMutableTreeNode? =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .filterIsInstance<DefaultMutableTreeNode>()
            .firstOrNull { node -> (node.userObject as? IntellijInventoryNode)?.let(match) == true }

    private fun nodes(tree: Tree): List<IntellijInventoryNode> =
        (tree.model.root as DefaultMutableTreeNode)
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { (it as? DefaultMutableTreeNode)?.userObject as? IntellijInventoryNode }
}
