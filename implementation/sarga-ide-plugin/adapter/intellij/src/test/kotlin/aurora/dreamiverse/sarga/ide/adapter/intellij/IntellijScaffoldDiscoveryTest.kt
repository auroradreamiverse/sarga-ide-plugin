package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijScaffoldDiscoveryTest : IntellijSdkPlatformTestCase() {
    fun testReviewedEmptyAdditionsRefreshTheOwningProjectAndKeepItsTargets() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-reviewed-scaffold-").toRealPath()
        try {
            val studio = interact { seedStudio(scratch) }
            val projectRoot = Path.of(studio.workspace.root)
            val initialTargets = studio.targets.map { it.ref.target }.toSet()
            assertEquals(setOf("main", "smoke"), initialTargets)
            val folder = checkNotNull(VfsUtil.findFile(projectRoot, true))
            val adapter = project.service<IntellijAdapter>()
            val actions = project.service<IntellijProjectActions>()
            val rootNode = IntellijInventoryNode(studio.workspace.id, studio)
            val declaration = projectRoot.resolve("sarga.project.json")
            val original = Files.readAllBytes(declaration)
            val module = projectRoot.resolve("empty-assets")

            createEmpty("module", "empty-assets", Messages.NO) {
                assertFalse(Files.exists(module))
                assertTrue(original.contentEquals(Files.readAllBytes(declaration)))
                interact { actions.create("module", folder, rootNode) }
            }
            assertFalse(Files.exists(module))
            assertTrue(original.contentEquals(Files.readAllBytes(declaration)))

            createEmpty("module", "empty-assets", Messages.YES) {
                interact { actions.create("module", folder, rootNode) }
            }
            UIUtil.dispatchAllInvocationEvents()
            val current = checkNotNull(adapter.projectFor(folder)?.project)
            assertEquals(module.toUri(), current.declaredModules[":empty-assets"])
            assertEquals(initialTargets, current.targets.map { it.ref.target }.toSet())
            assertTrue(current.targets.none { it.ref.module == ":empty-assets" })

            val moduleNode = IntellijInventoryNode("Empty Assets", current, module = ":empty-assets")
            val child = module.resolve("references")
            createEmpty("submodule", "references", Messages.YES, ":empty-assets") {
                interact { actions.create("submodule", null, moduleNode) }
            }
            UIUtil.dispatchAllInvocationEvents()
            val finished = checkNotNull(adapter.projectFor(folder)?.project)
            assertEquals(child.toUri(), finished.declaredModules[":empty-assets:references"])
            assertEquals(initialTargets, finished.targets.map { it.ref.target }.toSet())
            assertEquals(SourceDialect.KOTLIN, finished.dialect)
            assertTrue(Files.isRegularFile(child.resolve("build.gradle.kts")))
            assertFalse(Files.exists(projectRoot.resolve("references")))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    fun testRejectedDiscoveryRetainsTheLastKnownProjectInTheInventory() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-scaffold-discovery-error-").toRealPath()
        try {
            val studio = interact { seedStudio(scratch) }
            val projectRoot = Path.of(studio.workspace.root)
            val declaration = projectRoot.resolve("sarga.project.json")
            val folder = checkNotNull(VfsUtil.findFile(projectRoot, true))
            val original = Files.readString(declaration)
            val broken = original.replaceFirst(Regex("\"schemaVersion\"\\s*:\\s*1"), "\"schemaVersion\":-1")
            assertTrue(original != broken)
            Files.writeString(declaration, broken)
            val outcome =
                interact { runCatching { requests.read { it.openProject(OpenProject(studio.workspace.root)) } } }
            assertTrue(
                outcome.isFailure ||
                    outcome.getOrThrow().problems.any { it.severity.equals("error", ignoreCase = true) },
            )
            val adapter = project.service<IntellijAdapter>()
            adapter.retainProjectAfterDiscoveryFailure(studio)
            UIUtil.dispatchAllInvocationEvents()
            val retained = checkNotNull(adapter.projectFor(folder))
            assertEquals(studio, retained.project)
            assertTrue(retained.needsImport)
            assertEquals(broken, Files.readString(declaration))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private suspend fun seedStudio(parent: Path): ProjectSnapshot {
        val dialect = SourceDialect.KOTLIN
        val root = parent.toUri()
        val workspace = requests.read { it.openProject(OpenProject(root)) }.workspace
        val sdk = "sarga"
        val query = ScaffoldStarterQuery(workspace, root, "project", sdk, dialect)
        val starter =
            requests.read { it.projectStarters(query) }.single {
                it.id == "model-test" &&
                    it.wrapperMode == "verified"
            }
        val selection =
            ScaffoldRequest(
                workspace,
                root,
                "preview-studio",
                "project",
                sdk,
                dialect,
                null,
                emptyList(),
                emptySet(),
                emptyList(),
                true,
                selectedStarter = starter,
            )
        val plan = requests.read { it.previewProject(selection) }
        val approval =
            ActionGrant(plan.workspace, "project.create", true, plan.fingerprint, "Create isolated preview studio")
        val destination = requests.read { it.createProject(Confirmed(plan, approval)) }
        return requests.read { it.openProject(OpenProject(destination)) }
    }

    private fun createEmpty(
        kind: String,
        name: String,
        answer: Int,
        parent: String? = null,
        action: () -> Unit,
    ) {
        val input = TestDialogManager.setTestInputDialog { name }
        var reviews = 0
        val confirm =
            TestDialogManager.setTestDialog { detail ->
                assertTrue(detail.contains("empty (revision"))
                assertTrue(detail.contains("preserve wrapper"))
                assertTrue(detail.contains("sarga.project.json"))
                reviews++
                answer
            }
        try {
            select("Sarga Starter") { labels -> labels.single { it == "Empty $kind" } }
            if (parent != null) {
                select("Parent Gradle Module") { choices ->
                    assertEquals(listOf(parent), choices)
                    parent
                }
            }
            action()
            assertEquals(1, reviews)
        } finally {
            TestDialogManager.setTestInputDialog(input)
            TestDialogManager.setTestDialog(confirm)
        }
    }
}
