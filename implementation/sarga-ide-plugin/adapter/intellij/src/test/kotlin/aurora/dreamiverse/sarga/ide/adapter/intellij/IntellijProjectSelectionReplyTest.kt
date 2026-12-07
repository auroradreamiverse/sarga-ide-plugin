package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijProjectSelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijProjectActions>()
    private val adapter get() = project.service<IntellijAdapter>()
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")

    fun testImportedProjectRestoresItsActiveSdkTargetWithoutASecondSelection() =
        withProject { test ->
            for (file in listOf(test.folder, test.projectFile)) {
                open(test.root, test.snapshot)
                target(test.client)
                interact(15_000) { controls.importProject(file) }
                UIUtil.dispatchAllInvocationEvents()
                assertEquals(test.snapshot, adapter.projectFor(test.folder)?.project)
                assertFalse(checkNotNull(adapter.projectFor(test.folder)).needsImport)
            }
        }

    fun testImportedProjectUsesTheExactSelectedTargetAndMayCancelTargetSelection() =
        withProject { test ->
            val initial = test.snapshot.copy(active = null)
            open(test.root, initial)
            select("Sarga Target") { labels ->
                assertEquals(listOf(":creative · client · sdk", ":creative:props · server · sdk"), labels)
                labels.last()
            }
            target(test.server)
            interact(15_000) { controls.importProject(test.projectFile) }
            open(test.root, initial)
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
            interact(15_000) { controls.importProject(test.folder) }
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(initial, adapter.projectFor(test.folder)?.project)
        }

    fun testMissingTargetsCannotOpenAPickerOrImplicitlyCreateASargaModule() =
        withProject { test ->
            val targetless = test.snapshot.copy(targets = emptyList(), active = null)
            open(test.root, targetless)
            val failure = interact(15_000) { runCatching { controls.importProject(test.folder) }.exceptionOrNull() }
            assertEquals("Import a Sarga project with a declared Gradle target.", failure?.message)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(targetless, adapter.projectFor(test.folder)?.project)
        }

    fun testNoLocalSelectionUsesTheActualIntellijWorkspaceRoot() =
        withProject { test ->
            val base = Path.of(checkNotNull(project.basePath))
            val saved = adapter.projectFor(requireFile(base))
            val owned = test.workspace.copy(root = base.toUri())
            val client = test.client.copy(ref = test.client.ref.copy(workspace = owned))
            val model = test.snapshot.copy(workspace = owned, targets = listOf(client), active = client.ref)
            try {
                for (selection in listOf(null, LightVirtualFile("Generated.txt", "unsaved content"))) {
                    open(base, model)
                    target(client)
                    interact(15_000) { controls.importProject(selection) }
                }
            } finally {
                adapter.projectChanged(saved ?: ProjectChange(owned.root, null, false))
                UIUtil.dispatchAllInvocationEvents()
            }
        }

    fun testKnownChangedProjectPreventsExecutionButCanStillShowItsLastPublishedSnapshot() =
        withProject { test ->
            publish(test.snapshot, needsImport = true)
            val failure = interact { runCatching { controls.activeTarget(test.document) }.exceptionOrNull() }
            assertEquals("Import the changed Sarga project before selecting a target.", failure?.message)
            assertEquals(test.snapshot, interact { controls.currentProject(test.document) })
            assertTrue(checkNotNull(adapter.projectFor(test.document)).needsImport)
        }

    fun testActiveTargetSelectionCanChooseTheExactPublishedAlternativeOrDecline() =
        withProject { test ->
            val current = test.snapshot.copy(active = null)
            publish(current, needsImport = false)
            select("Sarga Target") { labels -> labels.last() }
            assertEquals(test.server.ref, interact { controls.activeTarget(test.document) })
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
            assertNull(interact { controls.activeTarget(test.folder) })
        }

    fun testSelectingTargetAlwaysUsesTheExplicitPickerEvenWithAnActiveClient() =
        withProject { test ->
            publish(test.snapshot, needsImport = false)
            select("Sarga Target") { labels -> labels.last() }
            target(test.server)
            interact { controls.selectTarget(test.folder) }
            select("Sarga Target", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
            interact { controls.selectTarget(test.folder) }
        }

    fun testSubmoduleFromAFileOnlyOffersTheDeepestPublishedParentWithoutInventingTargetFacts() =
        withProject { test ->
            val inherited = test.snapshot.copy(dialect = SourceDialect.JAVA, targets = emptyList(), active = null)
            publish(inherited, needsImport = false)
            val other =
                ScaffoldStarter(
                    "module-tools",
                    1,
                    "sdk-toolchain",
                    "preserve",
                    listOf(":creative"),
                    emptyList(),
                    emptyList(),
                )
            val correct = other.copy(id = "props", parentModuleIds = listOf(":creative:props"))
            val empty = correct.copy(id = "empty")
            nativeRead("projectStarters", listOf(other, correct, empty)) {
                val request = decode<ScaffoldStarterQuery>(it)
                assertEquals(
                    ScaffoldStarterQuery(test.workspace, test.workspace.root, "submodule", "sarga", SourceDialect.JAVA),
                    request,
                )
            }
            select("Sarga Starter") { labels ->
                assertEquals(listOf("props · sdk-toolchain · preserve wrapper", "Empty submodule"), labels)
                labels.last()
            }
            select("Parent Gradle Module", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(":creative:props"), labels)
                labels.single()
            }
            interact { controls.create("submodule", test.document) }
        }

    fun testNewProjectAtTheSelectedDeclarationUsesItsParentAndChosenDialect() =
        withProject { test ->
            val declaration = requireFile(Files.writeString(test.root.resolve("sarga.project.json"), "{}"))
            publish(test.snapshot, needsImport = false)
            select("Sarga Project Dialect") { choices -> choices.single { it == "JAVA" } }
            nativeRead("projectStarters", emptyList<ScaffoldStarter>()) {
                assertEquals(
                    ScaffoldStarterQuery(test.workspace, test.workspace.root, "project", "sdk", SourceDialect.JAVA),
                    decode<ScaffoldStarterQuery>(it),
                )
            }
            select("Sarga Starter", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
            interact { controls.create("project", declaration) }
        }

    private fun open(
        path: Path,
        snapshot: ProjectSnapshot,
    ) {
        nativeRead("openProject", snapshot) { assertEquals(OpenProject(path.toUri()), decode<OpenProject>(it)) }
    }

    private fun target(model: TargetModel) {
        nativeRead("selectTarget", model) { assertEquals(model.ref, decode<TargetRef>(it)) }
    }

    private fun publish(
        model: ProjectSnapshot,
        needsImport: Boolean,
    ) {
        adapter.projectChanged(ProjectChange(model.workspace.root, model, needsImport))
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun requireFile(path: Path): VirtualFile = checkNotNull(VfsUtil.findFile(path, true))

    private fun withProject(exercise: (WorkspaceFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-project-refresh-").toRealPath()
        val test = WorkspaceFixture(root)
        try {
            exercise(test)
        } finally {
            adapter.projectChanged(ProjectChange(test.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            root.toFile().deleteRecursively()
        }
    }

    private inner class WorkspaceFixture(
        val root: Path,
    ) {
        private val creative = Files.createDirectory(root.resolve("creative"))
        private val props = Files.createDirectory(creative.resolve("props"))
        val folder = requireFile(root)
        val projectFile = requireFile(Files.writeString(root.resolve("Course.sarga"), "package course\n"))
        val document = requireFile(Files.writeString(props.resolve("Beacon.sarga"), "package course\n"))
        val workspace = WorkspaceRef("course", root.toUri(), 9)
        val client = model(":creative", "client")
        val server = model(":creative:props", "server")
        val snapshot =
            ProjectSnapshot(
                workspace,
                SourceDialect.KOTLIN,
                listOf(client, server),
                client.ref,
                emptyList(),
                mapOf(":creative" to creative.toUri(), ":creative:props" to props.toUri()),
            )

        private fun model(
            module: String,
            kind: String,
        ): TargetModel {
            val ref = TargetRef(workspace, module, kind, "sdk", "graph-r9", SourceDialect.KOTLIN)
            return TargetModel(ref, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)
        }
    }
}
