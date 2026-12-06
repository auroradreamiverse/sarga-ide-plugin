package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceRunEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ActionPreparationSelectionTest {
    @TempDir
    lateinit var workspace: Path

    @Test
    fun keepsTheCourseRoleEntryAndDestinationAcrossAnSdkBuildReviewRefresh() {
        val location = SourceSpan(workspace.resolve("Course.sarga").toUri(), 4, Range(190, 190))
        val desktop = RunDestination("desktop-packaged", "macos", "desktop", "1", "arm64", capabilities)
        val native =
            NativeBuildAction(
                "unreal",
                "unreal-5.8.4-58902052",
                "editor",
                "course-macos-arm64",
                listOf(":course-play"),
                listOf("project"),
            )
        val build =
            BuildAction(
                "unreal-package-course",
                "Development",
                listOf("editor"),
                "Mac",
                "arm64",
                "unreal-editor",
                "unreal-5.8.4",
                "before-review",
                listOf("build", "cook", "package"),
                emptyList(),
                "before-approval",
                native,
            )
        val chosen =
            ContextualActionCandidate(
                "Course editor",
                buildAction = build,
                destination = desktop,
                entryId = ":course-play",
                role = "editor",
                nativeEntryLocation = location,
            )
        val review =
            ActionPreparationSelection(
                ActionContextSelection(ActionContextSubject(resource = location.uri)),
                "game.run",
                chosen,
                location,
            )
        val preparedBuild =
            build.copy(
                inputRevision = "after-review",
                selectionFingerprint = "after-approval",
                prerequisites = listOf(noSelection("a reviewed project receipt")),
            )
        val prepared = chosen.copy(buildAction = preparedBuild)
        assertTrue(review.matches(prepared))

        val incompatible =
            listOf(
                prepared.copy(entryId = ":course-preview"),
                prepared.copy(role = "client"),
                prepared.copy(destination = desktop.copy(id = "android:avd:CourseTablet")),
                prepared.copy(nativeEntryLocation = location.copy(revision = 5)),
                prepared.copy(buildAction = null),
                prepared.copy(buildAction = preparedBuild.copy(profile = "unreal-runtime")),
                prepared.copy(
                    buildAction = preparedBuild.copy(native = native.copy(entryIds = listOf(":course-preview"))),
                ),
            )
        assertTrue(incompatible.none(review::matches))
    }

    @Test
    fun keepsTheAuthoredLotusAssemblyWhenPreparationAddsBuildChoices() {
        val location = SourceSpan(workspace.resolve("LotusRingAssembly.sarga").toUri(), 1, Range(10, 32))
        val source =
            SourceRunEntry(
                ":lotus-ring-assembly-direct",
                "artwork.lotus.assembly.LotusRingAssembly",
                location,
                planEntry = false,
                operationSource = true,
                launchable = true,
            )
        val chosen = ContextualActionCandidate("LotusRing assembly", entryId = source.selector, sourceEntry = source)
        val review =
            ActionPreparationSelection(
                ActionContextSelection(ActionContextSubject(resource = location.uri)),
                "source.run-declared-operation",
                chosen,
                location,
            )
        val archive =
            BuildAction(
                "plan-archive",
                "main",
                listOf("main"),
                "jvm",
                "any",
                "default",
                "sarga",
                "prepared-input",
                listOf("compile", "package"),
                emptyList(),
                "prepared-archive-review",
            )
        assertTrue(review.matches(chosen.copy(role = "main", buildAction = archive)))
        val reassigned = source.copy(className = "artwork.lotus.assembly.StudyAssembly")
        assertFalse(review.matches(chosen.copy(sourceEntry = reassigned)))
        assertFalse(review.matches(chosen.copy(sourceEntry = null)))
    }

    private companion object {
        val capabilities = CapabilitySet(setOf("run"), emptyMap(), "course-sdk")
    }
}
