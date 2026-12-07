package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ReviewedBuildContractsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsTheCourseBuildApprovalBoundToEachSavedInput() {
        val target = courseTarget()
        val action = packageAction()
        val request = packageRequest(target, action)
        // Sarga's Course package qualification retained these descriptor and content receipts.
        val descriptor =
            ArtefactRef(
                root.resolve("Course.unreal-project").toUri(),
                "sarga.artifact.uri",
                "9d1ae63b4d3358e9a7297b531be004db8773eed7b98fd55fc28dcce9019aab65",
                target,
                "project",
                null,
                receiptId = "aa725e77-8679-45a6-933a-f6cbed768db8.stage.1",
            )
        val content =
            ArtefactRef(
                root.resolve("Beacon.unreal-content").toUri(),
                "sarga.artifact.uri",
                "743bee64a5d1fcfcab2ce446ee94834569662f3a779ab15728d23839c0d799c4",
                target,
                "content",
                null,
                receiptId = "d63817d0-bed9-437c-ba50-590bef2d2a8b.stage.1",
            )
        val reviewed = request.copy(inputReceipts = linkedMapOf("project" to descriptor, "content" to content))
        val reordered = reviewed.copy(inputReceipts = linkedMapOf("content" to content, "project" to descriptor))
        assertEquals(reviewed.approvalFingerprint, reordered.approvalFingerprint)
        assertEquals(target.graphFingerprint, request.copy(declaredAction = null).approvalFingerprint)
        assertEquals(action.selectionFingerprint, request.copy(inputReceipts = emptyMap()).approvalFingerprint)
        assertNotEquals(request.approvalFingerprint, reviewed.approvalFingerprint)

        val differentInputs =
            listOf(
                mapOf("project" to content, "content" to descriptor),
                mapOf("project" to descriptor),
                mapOf("project" to descriptor, "content" to content.copy(receiptId = null)),
                mapOf("project" to descriptor, "content" to content.copy(identity = descriptor.identity)),
            )
        for (inputs in differentInputs) {
            assertNotEquals(reviewed.approvalFingerprint, reviewed.copy(inputReceipts = inputs).approvalFingerprint)
        }
        val newAction = action.copy(selectionFingerprint = target.graphFingerprint)
        assertNotEquals(reviewed.approvalFingerprint, reviewed.copy(declaredAction = newAction).approvalFingerprint)
    }

    @Test
    fun rejectsMutatingTheMacPackageActionAfterItWasSelected() {
        val action = packageAction()
        val request = packageRequest(courseTarget(), action)
        val native = checkNotNull(action.native)
        assertTrue(action.matches(request))
        assertEquals("desktop-packaged", request.destinationId)
        assertEquals(action.selectionFingerprint, request.grant.selectionFingerprint)
        assertEquals("unreal-5.8.4-58902052", native.engineBaseline)
        assertEquals(action.roles.single(), native.role)
        assertEquals(action.toolchain, native.engine)
        assertEquals(listOf(":course-play"), native.entryIds)
        assertEquals(listOf("project"), native.inputIds)
        assertEquals("course-editor-existing-baseline", native.toolchainRevision)
        for (changed in listOf(
            request.copy(action = "unreal-cook-course"),
            request.copy(variant = "shipping"),
            request.copy(role = "server"),
            request.copy(platform = "Win64"),
            request.copy(architecture = "x64"),
            request.copy(profile = null),
        )) {
            assertFalse(action.matches(changed))
        }
        assertFalse(action.copy(roles = emptyList()).matches(request))
    }

    @Test
    fun requiresFreshGradlePreparationReviewForChangedCourseOwnership() {
        val target = courseTarget()
        val published = ProjectClientApi.preparationFingerprint(target)
        assertEquals(published, ProjectClientApi.preparationFingerprint(target.copy()))
        val changedTargets =
            listOf(
                target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1)),
                target.copy(workspace = target.workspace.copy(id = "other-Course")),
                target.copy(workspace = target.workspace.copy(root = root.resolve("copy").toUri())),
                target.copy(module = ":gameplay"),
                target.copy(target = "smoke"),
                target.copy(sdk = "previous-sarga"),
                target.copy(graphFingerprint = packageAction().inputRevision),
                target.copy(dialect = SourceDialect.JAVA),
                target.copy(moduleRoot = root.resolve("gameplay").toUri()),
            )
        val fingerprints = changedTargets.map { ProjectClientApi.preparationFingerprint(it) }
        assertEquals(fingerprints.size, fingerprints.toSet().size)
        assertFalse(published in fingerprints)
    }

    private fun courseTarget(): TargetRef =
        TargetRef(
            WorkspaceRef("Course", root.toUri(), 1),
            ":",
            "course",
            "sarga",
            "5dcfff7410510f5254134b0e4584a038ed9b8af9ee5f9a815981023da49e042d",
            SourceDialect.KOTLIN,
        )

    private fun packageRequest(
        target: TargetRef,
        action: BuildAction,
    ): BuildRequest =
        BuildRequest(
            target,
            action.variant,
            action.roles.single(),
            action.platform,
            action.architecture,
            action.profile,
            action.id,
            ActionGrant(target.workspace, "build", true, action.selectionFingerprint, "Review Course package"),
            declaredAction = action,
            destinationId = "desktop-packaged",
        )

    // Public build actions returned by the desktop-packaged Course IDE probe.
    private fun packageAction(): BuildAction =
        BuildAction(
            "unreal-package-course",
            "development",
            listOf("editor"),
            "Mac",
            "arm64",
            "unreal-editor",
            "unreal",
            "e763263be230f8bbf451bf052bcc7276903c2ac5aa53452fae98a13e5e4909dd",
            listOf("compile", "cook", "stage", "package"),
            emptyList(),
            "d10ce3ed583a36951f54a07b1aec18d59385a7bddc1702de883286acf60b08c3",
            NativeBuildAction(
                "unreal",
                "unreal-5.8.4-58902052",
                "editor",
                "course-editor-existing-baseline",
                listOf(":course-play"),
                listOf("project"),
            ),
        )
}
