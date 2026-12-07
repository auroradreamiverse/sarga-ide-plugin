package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestCase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoice
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeTestChoiceBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.net.URI

internal class IntellijActionReviewTest : IntellijSdkPlatformTestCase() {
    private val builds get() = IntellijBuildChoices(requests)
    private val tests get() = IntellijTestSelection(requests)
    private val target =
        TargetRef(
            WorkspaceRef("course", URI("file:///course/"), 9),
            ":tests",
            "game",
            "sarga-main",
            "course-tests-r9",
            SourceDialect.KOTLIN,
        )
    private val archive =
        ArtefactRef(
            target.workspace.root.resolve("build/Course"),
            "unreal.game.archive",
            "course-archive-digest",
            target,
            "Course",
            null,
            receiptId = "course-package-9",
        )
    private val desktop = destination("desktop-packaged", "macos", "desktop", "arm64")
    private val android = destination("android:sarga-tablet", "android", "emulator", "arm64-v8a")
    private val missingToolchain =
        Diagnostic("ANDROID_TOOLCHAIN_REQUIRED", "error", "Register the Android test toolchain.", null, null, null)
    private val desktopCell = cell(desktop, "course-local-r9")
    private val androidCell = cell(android, "course-tablet-r9")
    private val test = TestCaseRef("beacon-position", "CourseSmoke", target, listOf("client"), null)
    private val action =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("editor", "client"),
            "macos",
            "arm64",
            "installed",
            "unreal-editor",
            "course-inputs-9",
            listOf("compile", "package"),
            emptyList(),
            "course-build-9",
            NativeBuildAction("unreal", "5.8.4", "client", "desktop-toolchain-r4", listOf(":course-play"), emptyList()),
        )

    fun testGradleTestIsPreparedWithoutInventingNativeBuildInputs() {
        val declared = test.copy(gradleTask = ":tests:test")
        val selected = checkNotNull(interact { tests.prepare(declared, null) })
        assertEquals(declared, selected.test)
        assertNull(selected.build)
        assertNull(selected.choice)
        assertTrue(selected.destinations.isEmpty())
    }

    fun testSavedCaseLackingNativeDeclarationsCannotBeBoundToTheArchive() {
        val failure =
            interact {
                runCatching { tests.prepare(test.copy(gradleTask = ":tests:test"), archive) }
            }.exceptionOrNull()
        assertEquals("The selected build does not declare this test case.", failure?.message)
    }

    fun testMissingNativeToolchainSurfacesTheSdkPrerequisite() {
        val offered =
            nativeTest(
                androidCell.copy(availability = "missingPrerequisites", prerequisites = listOf(missingToolchain)),
            )
        val failure = interact { runCatching { tests.prepare(offered, archive) } }.exceptionOrNull()
        assertEquals(missingToolchain.message, failure?.message)
    }

    fun testUnavailableCellWithoutAPrerequisiteExplainsThatNoQualifiedCellExists() {
        val offered = nativeTest(androidCell.copy(availability = "unsupported"))
        val failure = interact { runCatching { tests.prepare(offered, archive) } }.exceptionOrNull()
        assertEquals("Sarga reported no qualified cell for this test and build.", failure?.message)
    }

    fun testSupportedCellWithAReportedPrerequisiteCannotBePicked() {
        val offered = nativeTest(desktopCell, androidCell.copy(prerequisites = listOf(missingToolchain)))
        select("Review Sarga Test Cell") { labels ->
            labels.single().also { assertTrue(it.contains(desktop.id)) }
        }
        val selected = checkNotNull(interact { tests.prepare(offered, archive) })
        assertEquals(desktopCell, selected.choice)
        assertEquals(listOf(desktop), selected.destinations)
    }

    fun testMultipleQualifiedCellsPreserveTheSelectedRoleToolchainAndDestination() {
        val offered = nativeTest(desktopCell, androidCell)
        select("Review Sarga Test Cell") { labels ->
            assertEquals(2, labels.size)
            labels.single { "Android · editor · client" in it && android.id in it && android.architecture in it }
        }
        val selected = checkNotNull(interact { tests.prepare(offered, archive) })
        assertEquals(archive, selected.build)
        assertEquals(androidCell, selected.choice)
        assertEquals(listOf(android), selected.destinations)
        assertEquals(offered, selected.test)
    }

    fun testDecliningTheNativeCellLeavesTheRetainedBuildUnselectedForExecution() {
        val offered = nativeTest(desktopCell)
        select("Review Sarga Test Cell", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.single() }
        assertNull(interact { tests.prepare(offered, archive) })
    }

    fun testBuildReviewRejectsPrerequisitesAndAChangedRoleBeforeApproval() {
        val unsupported = action.copy(prerequisites = listOf(missingToolchain))
        val prerequisites = interact { runCatching { builds.review(target, unsupported, desktop.id) } }
        val changedRole = interact { runCatching { builds.review(target, action, desktop.id, "server") } }
        assertEquals(missingToolchain.message, prerequisites.exceptionOrNull()?.message)
        assertEquals("The selected build role is no longer available.", changedRole.exceptionOrNull()?.message)
    }

    fun testDeclinedNativeBuildShowsTheExactDestinationAndSdkRevision() {
        withBuildReview(Messages.NO) { prompt ->
            assertTrue(
                prompt.lines().containsAll(
                    listOf(
                        "Destination · ${desktop.id}",
                        "Role · client · unreal-editor",
                        "compile → package",
                        action.inputRevision,
                        "5.8.4 · desktop-toolchain-r4",
                    ),
                ),
            )
        }.use {
            assertNull(interact { builds.review(target, action, desktop.id, "client") })
        }
    }

    fun testBuildApprovalBindsTheSdkActionRevisionAndDestination() {
        withBuildReview(Messages.YES) { prompt ->
            assertTrue(prompt.contains(builds.label(action)))
            assertTrue(prompt.contains("Role · editor · unreal-editor"))
        }.use {
            val approved = checkNotNull(interact { builds.review(target, action, desktop.id) })
            assertEquals(action, approved.declaredAction)
            assertEquals("editor", approved.role)
            assertEquals(desktop.id, approved.destinationId)
            assertEquals(action.variant, approved.variant)
            assertEquals(action.selectionFingerprint, approved.grant.selectionFingerprint)
            assertEquals(target.workspace, approved.grant.workspace)
            assertTrue(approved.grant.trusted)
            assertTrue(approved.inputReceipts.orEmpty().isEmpty())
        }
    }

    private fun withBuildReview(
        answer: Int,
        check: (String) -> Unit,
    ): AutoCloseable {
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { prompt ->
                check(prompt)
                asked = true
                answer
            }
        return AutoCloseable {
            TestDialogManager.setTestDialog(previous)
            assertTrue("The adapter presented the build review.", asked)
        }
    }

    private fun nativeTest(vararg cells: NativeTestChoice) =
        test.copy(
            native =
                NativeTestCase(
                    "course-catalogue-r9",
                    listOf("editor"),
                    cells.map { it.destinationId },
                    listOf(checkNotNull(archive.receiptId)),
                    cellChoices = cells.toList(),
                    destinations = listOf(desktop, android),
                ),
        )

    private fun cell(
        destination: RunDestination,
        id: String,
    ) = NativeTestChoice(
        id,
        TEST_SUITE,
        "beacon-position",
        if (destination == desktop) "Unreal" else "Android",
        "toolchain-r4",
        listOf("client"),
        destination.id,
        destination.kind,
        "editor",
        destination.platform,
        destination.architecture,
        NativeTestChoiceBuild(archive.format, archive.receiptId, archive.identity),
        "supported",
        emptyList(),
    )

    private fun destination(
        id: String,
        platform: String,
        kind: String,
        architecture: String,
    ) = RunDestination(id, platform, kind, "5.8.4", architecture, CapabilitySet(emptySet(), emptyMap(), "course-r9"))

    private companion object {
        const val TEST_SUITE = "CourseSmoke"
    }
}
