package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRegistration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijScaffoldDiscoveryReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijProjectActions>()
    private val starter =
        ScaffoldStarter("empty", 1, "registered-gradle", "preserve", listOf(":creative"), emptyList(), emptyList())
    private val badDiscovery =
        Diagnostic("DISCOVERY_FAILED", "error", "Read the generated project declaration.", null, null, null)

    fun testCreatedModuleMustReappearAtItsReviewedDirectoryWithEveryRegisteredTarget() =
        withProject { test ->
            val reviewed = test.plan
            val relevant =
                listOf(
                    test.snapshot to "The current declarations do not register :lighting at ${test.destination}.",
                    test.discovered.copy(
                        declaredModules = mapOf(":lighting" to test.root.resolve("elsewhere").toUri()),
                    ) to
                        "The current declarations do not register :lighting at ${test.destination}.",
                    test.discovered.copy(targets = emptyList()) to
                        "The current declarations omit reviewed targets :lighting:render.",
                    test.discovered.copy(problems = listOf(badDiscovery)) to badDiscovery.description(),
                    test.discovered.copy(
                        workspace = test.workspace,
                        dialect = SourceDialect.JAVA,
                        targets = emptyList(),
                    ) to
                        "The discovered project has a different Sarga dialect.",
                    test.discovered.copy(problems = listOf(badDiscovery.copy(severity = "ERROR"))) to
                        badDiscovery.description(),
                )
            for ((published, message) in relevant) {
                test.prepare(reviewed)
                test.applied(reviewed)
                test.discover(published)
                assertEquals(
                    listOf("Created ${test.destination}. Sarga discovery reported: $message"),
                    test.apply(),
                )
                assertTrue(Files.isDirectory(test.destination))
                assertEquals(
                    test.snapshot.dialect,
                    test.adapter
                        .projectFor(test.folder)
                        ?.project
                        ?.dialect,
                )
                Files.delete(test.destination)
            }
        }

    fun testQualifiedDiscoveryAndLegacyScaffoldBothCompleteAfterTheReviewedWrite() =
        withProject { test ->
            for ((plan, published) in listOf(
                test.plan to test.discovered,
                test.plan.copy(review = null) to test.snapshot,
                test.plan to test.discovered.copy(problems = listOf(badDiscovery.copy(severity = "warning"))),
            )) {
                test.prepare(plan)
                test.applied(plan)
                test.discover(published)
                assertEmpty(test.apply())
                assertTrue(Files.isDirectory(test.destination))
                Files.delete(test.destination)
            }
        }

    fun testDifferentSdkApplyDestinationCannotBeDiscoveredOrReportedAsTheReviewedModule() =
        withProject { test ->
            test.prepare(test.plan)
            test.applied(test.plan, result = test.root.resolve("wrong-name").toUri(), write = false)
            assertEquals(
                "The SDK reported a different destination from the reviewed scaffold.",
                test.fails(),
            )
            assertFalse(Files.exists(test.destination))
            assertFalse(Files.exists(test.root.resolve("wrong-name")))
        }

    fun testSdkDiscoveryFailureAfterApplyRetainsTheOriginalProjectAndReportsTheFailure() =
        withProject { test ->
            test.prepare(test.plan)
            test.applied(test.plan)
            nativeExchange("openProject") {
                assertEquals(OpenProject(test.workspace.root), decode<OpenProject>(it))
                java.util.concurrent.CompletableFuture.completedFuture(
                    SargaReply<ProjectSnapshot>(null, listOf(badDiscovery)),
                )
            }
            assertEquals(
                listOf("Created ${test.destination}. Sarga discovery reported: ${badDiscovery.description()}"),
                test.apply(),
            )
            assertEquals(test.snapshot, test.adapter.projectFor(test.folder)?.project)
        }

    fun testRejectedStarterAndInvalidDirectoryNamesNeverApplyThePlan() =
        withProject { test ->
            val unsuitable = starter.copy(prerequisites = listOf(badDiscovery))
            test.starters(listOf(unsuitable))
            select("Sarga Starter") { labels -> labels.single().also { assertTrue(it.contains(badDiscovery.message)) } }
            assertEquals(badDiscovery.message, test.fails())
            for (name in listOf("../lighting", "lighting/night", ".graphics", "scene lighting", "-night")) {
                test.starters()
                select("Sarga Starter") { it.single() }
                assertEquals("Use letters, digits, hyphens, or underscores in the directory name.", test.fails(name))
                assertFalse(Files.exists(test.destination))
            }
        }

    fun testCancellingStarterDirectoryNameOrPreviewLeavesTheProjectUnchanged() =
        withProject { test ->
            test.starters()
            select("Sarga Starter", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
            assertEmpty(test.apply())
            test.starters()
            select("Sarga Starter") { it.single() }
            assertEmpty(test.apply(name = null))
            test.prepare(test.plan)
            assertEmpty(test.apply(approve = false))
            assertFalse(Files.exists(test.destination))
        }

    private fun withProject(body: (ProjectFixture) -> Unit) {
        val root = Files.createTempDirectory("sarga-scaffold-creative-").toRealPath()
        val test = ProjectFixture(root)
        test.adapter.projectChanged(ProjectChange(test.workspace.root, test.snapshot, false))
        UIUtil.dispatchAllInvocationEvents()
        try {
            body(test)
        } finally {
            test.adapter.projectChanged(ProjectChange(test.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            root.toFile().deleteRecursively()
        }
    }

    private inner class ProjectFixture(
        val root: Path,
    ) {
        val folder = checkNotNull(VfsUtil.findFile(root, true))
        val adapter = project.service<IntellijAdapter>()
        val destination = root.resolve("lighting")
        val workspace = WorkspaceRef("course", root.toUri(), 9)
        val snapshot = ProjectSnapshot(workspace, SourceDialect.KOTLIN, emptyList(), null, emptyList())
        val target = TargetRef(workspace, ":lighting", "render", "sdk", "graph-r10", SourceDialect.KOTLIN)
        val discovered =
            snapshot.copy(
                targets =
                    listOf(
                        TargetModel(
                            target,
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            emptyList(),
                            CapabilitySet(emptySet(), emptyMap(), "registered"),
                        ),
                    ),
                declaredModules = mapOf(":lighting" to destination.toUri()),
            )
        val node = IntellijInventoryNode("Course", snapshot)
        val plan =
            ScaffoldPlan(
                workspace,
                destination.toUri(),
                "scaffold-plan-r9",
                emptyList(),
                emptyList(),
                ScaffoldReview(
                    emptyList(),
                    listOf(ScaffoldRegistration(":lighting", listOf(":lighting:render"))),
                    ScaffoldSelection("module", snapshot.dialect, starter, null),
                ),
            )

        fun starters(choices: List<ScaffoldStarter> = listOf(starter)) {
            nativeRead("currentProject", snapshot) { assertEquals(workspace, decode<WorkspaceRef>(it)) }
            nativeRead("projectStarters", choices) {
                assertEquals(
                    ScaffoldStarterQuery(workspace, workspace.root, "module", "sarga", snapshot.dialect),
                    decode<ScaffoldStarterQuery>(it),
                )
            }
        }

        fun prepare(review: ScaffoldPlan) {
            starters()
            select("Sarga Starter") { labels -> labels.single().also { assertEquals("Empty module", it) } }
            nativeRead("previewProject", review) {
                val request = decode<ScaffoldRequest>(it)
                assertEquals(workspace, request.workspace)
                assertEquals("lighting", request.name)
                assertEquals("module", request.kind)
                assertEquals(snapshot.dialect, request.dialect)
                assertEquals(workspace.root, request.parent)
                assertEquals(starter, request.selectedStarter)
                assertFalse(request.wrapper)
            }
        }

        fun applied(
            reviewed: ScaffoldPlan,
            result: URI = reviewed.destination,
            write: Boolean = true,
        ) {
            nativeRead("createProject", result) { payload ->
                val request = decode<Confirmed<ScaffoldPlan>>(payload)
                assertEquals(reviewed, request.selection)
                assertEquals("project.create", request.grant.action)
                assertEquals(reviewed.fingerprint, request.grant.selectionFingerprint)
                if (write) Files.createDirectory(destination)
            }
        }

        fun discover(model: ProjectSnapshot) {
            nativeRead("openProject", model) { assertEquals(OpenProject(workspace.root), decode<OpenProject>(it)) }
        }

        fun apply(
            name: String? = "lighting",
            approve: Boolean = true,
        ): List<String> {
            val messages = mutableListOf<String>()
            withInput(name) {
                withReview({ note ->
                    if (note.startsWith("Created ")) {
                        messages += note
                        Messages.OK
                    } else {
                        if (approve) Messages.YES else Messages.NO
                    }
                }) { interact { controls.create("module", folder, node) } }
            }
            return messages
        }

        fun fails(name: String = "lighting"): String? =
            withInput(name) {
                withReview({ Messages.YES }) {
                    interact { runCatching { controls.create("module", folder, node) }.exceptionOrNull()?.message }
                }
            }

        private fun <T> withInput(
            value: String?,
            action: () -> T,
        ): T {
            val prior = TestDialogManager.setTestInputDialog { value }
            return try {
                action()
            } finally {
                TestDialogManager.setTestInputDialog(prior)
            }
        }
    }
}
