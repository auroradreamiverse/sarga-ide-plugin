package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI

internal class IntellijRunSelectionReviewTest : IntellijSdkPlatformTestCase() {
    private val selection get() = IntellijRunSelection(requests)
    private val target =
        TargetRef(
            WorkspaceRef("course", URI("file:///course/"), 9),
            ":course",
            "editor",
            "sarga-main",
            "course-graph-r9",
            SourceDialect.KOTLIN,
        )
    private val receipt =
        ArtefactRef(
            target.workspace.root.resolve("build/Course.app"),
            "unreal.game.archive",
            "course-archive-digest",
            target,
            "Course",
            null,
            receiptId = "course-package-9",
            launch =
                LaunchArtefact(
                    entries = listOf(":course-play", ":course-menu"),
                    roles = listOf("editor", "client"),
                    variant = "desktop-shipping",
                    profile = "installed",
                ),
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
    private val action =
        BuildAction(
            "unreal-package-course",
            "desktop-build",
            listOf("editor"),
            "macos",
            "arm64",
            "installed",
            "unreal-editor",
            "course-inputs-9",
            listOf("package"),
            emptyList(),
            "course-build-9",
        )

    fun testSavedReceiptPickersBindTheChosenRoleAndEntry() {
        select("Runtime Role") { labels ->
            assertEquals(listOf("editor", "client"), labels)
            "client"
        }
        select("Launch Entry") { labels ->
            assertEquals(listOf(":course-play", ":course-menu"), labels)
            ":course-menu"
        }
        assertEquals(
            IntellijRunSelection.LaunchInputs("client", ":course-menu"),
            interact { selection.launchInputs(receipt) },
        )
    }

    fun testDecliningTheRolePreventsEntryReview() {
        select("Runtime Role", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
        assertNull(interact { selection.launchInputs(receipt) })
    }

    fun testDecliningTheEntryClearsTheWholeLaunchSelection() {
        select(
            "Launch Entry",
            exit = DialogWrapper.CANCEL_EXIT_CODE,
        ) { labels -> labels.single { it == ":course-menu" } }
        assertNull(interact { selection.launchInputs(receipt, selectedRole = "client") })
    }

    fun testOutdatedNamedRoleAndEntryRejectAgainstTheSavedArchive() {
        val role =
            interact { runCatching { selection.launchInputs(receipt, "server", selectedEntry = ":course-play") } }
        assertEquals("Choose a role offered by the SDK build.", role.exceptionOrNull()?.message)
        val entry = interact { runCatching { selection.launchInputs(receipt, "client", selectedEntry = ":retired") } }
        assertEquals("Choose an entry offered by the saved SDK build.", entry.exceptionOrNull()?.message)
    }

    fun testSingleAdvertisedRoleAndEntryRequireNoPicker() {
        val launch = checkNotNull(receipt.launch).copy(roles = listOf("editor"), entries = listOf(":course-play"))
        withInput({ error("The single advertised selection should require no input: $it") }) {
            assertEquals(
                IntellijRunSelection.LaunchInputs("editor", ":course-play"),
                interact { selection.launchInputs(receipt.copy(launch = launch)) },
            )
        }
    }

    fun testLegacyRoleInputTrimsWhitespaceAndRejectsAnEmptySelection() {
        withInput({ prompt ->
            assertEquals("Role to launch", prompt)
            "  client  "
        }) {
            assertEquals(IntellijRunSelection.LaunchInputs("client", null), interact { selection.launchInputs(null) })
        }
        withInput({ "  " }) { assertNull(interact { selection.launchInputs(null) }) }
    }

    fun testADeclaredBuildWithoutPublicEntryIdsCanUseTheSingleArchiveEntry() {
        withInput({ prompt ->
            assertTrue(prompt.contains("archive's single entry"))
            ""
        }) {
            assertEquals(
                IntellijRunSelection.LaunchInputs("editor", null),
                interact { selection.launchInputs(null, action = action) },
            )
        }
    }

    fun testDeclinedLaunchReviewReturnsNoRequest() {
        withReview(Messages.NO) { prompt ->
            assertTrue(prompt.lines().containsAll(listOf(destination.id, "client", ":course-menu", receipt.identity)))
        }.use {
            val inputs = IntellijRunSelection.LaunchInputs("client", ":course-menu")
            assertNull(interact { selection.launch(target, destination, receipt, inputs = inputs) })
        }
    }

    fun testApprovedLaunchPreservesTheExactArchiveVariantArgumentsAndGrant() {
        val args = listOf("--map=Harbour Village", "--preview")
        val inputs = IntellijRunSelection.LaunchInputs("client", ":course-menu")
        withReview(Messages.YES) { prompt ->
            assertTrue(prompt.lines().containsAll(listOf(destination.id, "client", ":course-menu", receipt.identity)))
            assertTrue(prompt.contains("Arguments · ${wireJson.toJson(args)}"))
        }.use {
            val launch = checkNotNull(interact { selection.launch(target, destination, receipt, action, inputs, args) })
            assertEquals(receipt, launch.build)
            assertEquals("desktop-shipping", launch.variant)
            assertEquals(destination.id, launch.destinationId)
            assertEquals(args, launch.arguments)
            assertEquals(listOf("client"), launch.roles)
            assertEquals(":course-menu", launch.entry)
            assertEquals(target.workspace, launch.grant.workspace)
            assertEquals(target.graphFingerprint, launch.grant.selectionFingerprint)
            assertTrue(launch.grant.trusted)
            assertEquals("run", launch.grant.action)
        }
    }

    fun testPreBuildLaunchUsesTheActionVariantAndDoesNotInventAReceipt() {
        val inputs = IntellijRunSelection.LaunchInputs("editor", ":course-play")
        withReview(Messages.YES) { prompt ->
            assertFalse(prompt.contains("Arguments ·"))
            assertFalse(prompt.contains(receipt.identity))
        }.use {
            val launch =
                checkNotNull(interact { selection.launch(target, destination, action = action, inputs = inputs) })
            assertEquals("desktop-build", launch.variant)
            assertNull(launch.build)
            assertEquals(destination.id, launch.destinationId)
            assertEquals(":course-play", launch.entry)
            assertFalse(launch.debug)
        }
    }

    fun testDestinationRejectsUnsupportedArgumentsBeforeItCanReviewABuild() {
        val inputs = IntellijRunSelection.LaunchInputs("editor", ":course-play")
        val prepared = IntellijPreparedEntry(target, action, destination.copy(acceptsArguments = false), inputs)
        val result = interact { runCatching { selection.reviewEntry(prepared, listOf("--preview")) } }
        assertEquals(
            "The selected Sarga destination does not accept launch arguments.",
            result.exceptionOrNull()?.message,
        )
    }

    private fun withReview(
        result: Int,
        check: (String) -> Unit,
    ): AutoCloseable {
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { prompt ->
                assertTrue(prompt.startsWith("Run this Sarga selection?"))
                check(prompt)
                asked = true
                result
            }
        return AutoCloseable {
            TestDialogManager.setTestDialog(previous)
            assertTrue("The adapter asked before approving a launch request.", asked)
        }
    }

    private fun withInput(
        answer: (String) -> String,
        exercise: () -> Unit,
    ) {
        val previous = TestDialogManager.setTestInputDialog { prompt -> answer(prompt) }
        try {
            exercise()
        } finally {
            TestDialogManager.setTestInputDialog(previous)
        }
    }
}
