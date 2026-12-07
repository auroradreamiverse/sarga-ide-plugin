package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DependencyView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijTargetDetailsReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijTargetDetails(requests, project.service<IntellijEvidenceViews>())
    private val issue = Diagnostic("MISSING_TOOL_PROFILE", "warning", "Import the Unreal profile.", null, null, null)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val binary =
        ArtefactRef(
            workspace.root.resolve("products/course.jar"),
            "jvm-class-archive",
            "course-classes",
            null,
            null,
            null,
            "course-classes-9",
        )
    private val dependencies =
        listOf(
            DependencyView("com.course:geometry:1.0", "jvmModule", null, binary, "compile"),
            DependencyView("course-materials", "sarga", null, null),
        )
    private val build =
        TargetModel(
            target,
            listOf(workspace.root.resolve("src/main/sarga/")),
            emptyList(),
            dependencies,
            listOf("unreal-desktop"),
            CapabilitySet(setOf("package"), mapOf("run" to issue), "registered"),
            buildActionDiagnostics = listOf(issue),
        )
    private val empty =
        build.copy(
            ref = target.copy(module = ":tools", target = "export"),
            dependencies = emptyList(),
            profileIds = emptyList(),
            capabilities = CapabilitySet(emptySet(), emptyMap(), "registered"),
            buildActionDiagnostics = emptyList(),
        )
    private val model =
        ProjectSnapshot(
            workspace,
            target.dialect,
            listOf(build, empty),
            target,
            listOf(issue, issue),
            mapOf(":course" to workspace.root.resolve("game/"), ":tools" to workspace.root.resolve("tools/")),
        )

    fun testProjectDetailsKeepSdkModuleSourceAndDependencyEvidenceInOrder() =
        withEvidenceWindow { window ->
            current(model)
            select("Open Sarga Target Evidence", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("com.course:geometry:1.0 · Compiled reference"), labels)
                labels.single()
            }
            interact { controls.open(model, null, null) }
            val text = evidenceText(window, "Sarga targets · course")
            assertTrue(text.contains("Dialect · kotlin"))
            val modules = model.declaredModules.map { (id, uri) -> "$id · $uri" }
            assertEquals(modules, text.lineSequence().filter { it in modules }.toList())
            assertTrue(text.contains("JVM dependency · com.course:geometry:1.0 · compile"))
            assertTrue(text.contains("Sarga library · course-materials"))
            assertTrue(text.contains("Compiled reference · jvm-class-archive · course-classes"))
            assertTrue(text.contains("Tool profiles · unreal-desktop"))
            assertTrue(text.contains("Available capabilities · None reported"))
            assertEquals(2, Regex(issue.code).findAll(text).count())
        }

    fun testCompiledReferenceUsesTheInspectedOwnersAndShowsSdkRepresentationOrFallback() =
        withEvidenceWindow { window ->
            val owner = binary.copy(target = target)
            val reports =
                listOf(
                    "com.course.geometry.Bezier" to "com.course.geometry.Bezier",
                    null to "The SDK did not return a readable archive view.",
                )
            for ((representation, text) in reports) {
                current(model)
                val view = ArtefactView(owner, emptyMap(), emptyList(), emptyList(), representation, false, emptyList())
                nativeReply("artefact", view) { assertEquals(owner, decode<ArtefactRef>(it)) }
                select("Open Sarga Target Evidence") { it.single() }
                interact { controls.open(model, IntellijInventoryNode("Course", model, target = target), null) }
                val report = evidenceText(window, "com.course:geometry:1.0 · Compiled reference")
                assertTrue(report.contains(text))
                assertTrue(report.contains(binary.identity))
            }
        }

    fun testRemovedModuleOrTargetCannotSilentlyUseAnotherRegistration() {
        val missing = target.copy(target = "retired")
        val missingModule = target.copy(module = ":retired")
        val choices =
            listOf(
                IntellijInventoryNode("Retired", model, module = ":retired") to
                    "The selected Sarga module is no longer available.",
                IntellijInventoryNode("Retired", model, target = missingModule) to
                    "The selected Sarga module is no longer available.",
                IntellijInventoryNode("Retired", model, target = missing) to
                    "The selected Sarga target is no longer available.",
                IntellijInventoryNode("Wrong module", model, target = target, module = ":tools") to
                    "The selected Sarga target is no longer available.",
            )
        for ((node, message) in choices) {
            current(model)
            val error = interact { runCatching { controls.open(model, node, null) }.exceptionOrNull() }
            assertEquals(node.title, message, error?.message)
        }
    }

    fun testAnEmptyDeclaredModuleIsInspectableWithoutAnSdkTargetOrDependency() =
        withEvidenceWindow { window ->
            val layout =
                model.copy(
                    declaredModules =
                        model.declaredModules + (":empty" to workspace.root.resolve("empty/")),
                )
            current(layout)
            interact { controls.open(model, IntellijInventoryNode("Empty", model, module = ":empty"), null) }
            assertTrue(
                evidenceText(window, "Sarga targets · :empty").contains("No targets are declared for this selection."),
            )
        }

    fun testSelectedDirectoryUsesTheDeepestLocalDeclaredModule() {
        val root = Files.createTempDirectory("sarga-target-details-").toRealPath()
        val game = Files.createDirectory(root.resolve("game"))
        val props = Files.createDirectory(game.resolve("props"))
        val declaration = Files.writeString(root.resolve("sarga.project.json"), "{}")
        val snapshot =
            model.copy(
                workspace = workspace.copy(root = root.toUri()),
                targets = emptyList(),
                active = null,
                declaredModules =
                    mapOf(
                        ":game" to game.toUri(),
                        ":game:props" to props.toUri(),
                        ":remote" to URI("https://course.invalid/assets"),
                    ),
            )
        try {
            withEvidenceWindow { window ->
                for ((directory, title) in listOf(root to "course", game to ":game", props to ":game:props")) {
                    current(snapshot, snapshot.workspace)
                    select("Open Sarga Target Evidence", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                        assertEquals(listOf("Project declaration"), labels)
                        labels.single()
                    }
                    val file = checkNotNull(VfsUtil.findFile(directory, true))
                    interact { controls.open(snapshot, null, file) }
                    val text = evidenceText(window, "Sarga targets · $title")
                    assertTrue(text.contains(declaration.toUri().toString()))
                }
                current(snapshot, snapshot.workspace)
                select("Open Sarga Target Evidence") { it.single() }
                interact { controls.open(snapshot, null, null) }
                assertTrue(FileEditorManager.getInstance(project).openFiles.any { it.path == declaration.toString() })
            }
        } finally {
            val editor = FileEditorManager.getInstance(project)
            editor.openFiles.filter { Path.of(it.path) == declaration }.forEach(editor::closeFile)
            listOf(declaration, props, game, root).forEach(Files::delete)
        }
    }

    fun testContextualDetailsWithoutASdkWorkspaceUseTheInventoryModulesExactOwner() =
        withEvidenceWindow { window ->
            val choice = IntellijInventoryNode("Tools", model, module = ":tools")
            current(model)
            val scope = IntellijActionScope(null, null, null, null, null)
            val anchor = IntellijActionAnchor(null, choice, null)
            interact { project.service<IntellijProjectActions>().inspectActionContext(anchor, scope, null) }
            val summary = evidenceText(window, "Sarga targets · :tools")
            assertTrue(summary.contains("export"))
            assertFalse(summary.contains(binary.identity))
        }

    fun testContextualDetailsWithASdkWorkspaceKeepThePreparedTargetOverTheInventoryNode() =
        withEvidenceWindow { window ->
            val previous = IntellijInventoryNode("Course", model, module = target.module, target = target)
            current(model)
            current(model)
            val scope = IntellijActionScope(workspace, null, null, target.module, target)
            val anchor = IntellijActionAnchor(null, previous, workspace)
            interact { project.service<IntellijProjectActions>().inspectActionContext(anchor, scope, empty.ref) }
            val summary = evidenceText(window, "Sarga target · export")
            assertTrue(summary.contains("export"))
            assertFalse(summary.contains(binary.identity))
        }

    fun testSelectingAnAttachedSourceUsesTheReportedDependencyFileInTheOwningModule() {
        val root = Files.createTempDirectory("sarga-target-dependency-").toRealPath()
        val path = Files.writeString(root.resolve("Geometry.sarga"), "val trackingRadius = 7")
        try {
            withEvidenceWindow { window ->
                val attached = dependencies.first().copy(sources = path.toUri())
                val owned = build.copy(dependencies = listOf(attached))
                val snapshot = model.copy(targets = listOf(owned, empty))
                val node = IntellijInventoryNode("Course", model, target = target)
                current(snapshot)
                select("Open Sarga Target Evidence") { labels ->
                    assertEquals(
                        listOf(
                            "com.course:geometry:1.0 · Attached source",
                            "com.course:geometry:1.0 · Compiled reference",
                        ),
                        labels,
                    )
                    labels.first()
                }
                interact { controls.open(model, node, null) }
                assertTrue(evidenceText(window, "Sarga target · course").contains("com.course:geometry:1.0"))
                val manager = FileEditorManager.getInstance(project)
                val editor = manager.openFiles.single { it.path == path.toString() }
                try {
                    val document =
                        com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getCachedDocument(
                            editor,
                        )
                    assertEquals("val trackingRadius = 7", document?.text)
                } finally {
                    manager.closeFile(editor)
                }
            }
        } finally {
            Files.delete(path)
            Files.delete(root)
        }
    }

    fun testRootInventoryNodeShowsBothItsActiveAndInactiveTargets() =
        withEvidenceWindow { window ->
            val selected = IntellijInventoryNode("Course workspace", model)
            current(model)
            select("Open Sarga Target Evidence", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
            interact { controls.open(model, selected, null) }
            val summary = evidenceText(window, "Sarga targets · course")
            assertTrue(summary.contains("course"))
            assertTrue(summary.contains("export"))
        }

    fun testTargetDetailsRejectsARemoteAttachedSourceWhilePreservingTheLocalTargetEvidence() =
        withEvidenceWindow { window ->
            val attached = dependencies.first().copy(sources = URI("https://course.invalid/attachments/source.jar"))
            val snapshot = model.copy(targets = listOf(build.copy(dependencies = listOf(attached)), empty))
            current(snapshot)
            select("Open Sarga Target Evidence") { labels -> labels.single { it.endsWith("Attached source") } }
            val manager = FileEditorManager.getInstance(project)
            val before = manager.openFiles.toList()
            val node = IntellijInventoryNode("Course", model, target = target)
            val failure = interact { runCatching { controls.open(model, node, null) }.exceptionOrNull() }
            assertEquals("The Sarga SDK did not return a local source.", failure?.message)
            assertTrue(evidenceText(window, "Sarga target · course").contains(attached.coordinate))
            assertEquals(before, manager.openFiles.toList())
        }

    fun testGlobalTargetSelectionCanDismissAnInactiveProjectWithoutReusingAnOldTarget() {
        val projects = project.service<IntellijProjectActions>()
        val snapshot = model.copy(active = null)
        nativeRead("openProject", snapshot) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
        select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(":course · course · sdk", ":tools · export · sdk"), labels)
            labels.last()
        }
        assertNull(interact { projects.activeTarget(null) })
    }

    fun testGlobalTargetSelectionUsesTheExactDiscoveredCandidateWhenNoneIsActive() {
        val projects = project.service<IntellijProjectActions>()
        nativeRead("openProject", model.copy(active = null))
        select("Sarga Target") { labels -> labels.single { it.contains("export") } }
        assertEquals(empty.ref, interact { projects.activeTarget(null) })
    }

    private fun current(
        value: ProjectSnapshot,
        expected: WorkspaceRef = workspace,
    ) {
        nativeRead("currentProject", value) { assertEquals(expected, decode<WorkspaceRef>(it)) }
    }
}
