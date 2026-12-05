package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkNativeBuildReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var review: SdkNativeBuildReview
    private lateinit var action: BuildAction
    private lateinit var request: BuildRequest
    private lateinit var input: ArtefactRef
    private lateinit var retained: ObjectNode

    @BeforeEach
    fun selectTheInstalledSdksCoursePackageAction() {
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-course-package-review")
        val project = replay.scope.root
        Files.writeString(project.resolve("sarga.project.json"), """{"targets":[{"id":":course"}]}""")
        val captured =
            checkNotNull(javaClass.getResourceAsStream("/sdk-build-catalogues/course-package.json"))
                .use { sdkIdeJson.readTree(it) }
        val listed = SdkBuildCatalogue().list({ _, _ -> Result.success(captured) }, replay.target, project)
        action = (listed as Result.Success).value.single()
        retained = sdkPipelineFixture("course-lineage-review.json").required("project").deepCopy<ObjectNode>()
        val record = retained.required("receipt") as ObjectNode
        val directory = Files.createDirectory(project.resolve("Course"))
        copyNativePreview("Course.uproject", directory)
        val uri = directory.toUri().toASCIIString()
        record.put("uri", uri)
        retained.put("contentUri", uri)
        input = SdkReceiptRecord(record, replay.scope, "current").summary(replay.target, emptyList()).ref
        val grant =
            ActionGrant(replay.target.workspace, action.id, true, replay.target.graphFingerprint, "Package Course")
        request =
            BuildRequest(
                replay.target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                declaredAction = action,
                inputReceipts = mapOf("project" to input),
            )
        review = SdkNativeBuildReview(replay.channel)
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun pinsTheReopenedCourseProjectAndToolchainInThePackageReview() {
        repeat(2) { replay.respond("receipts.open", retained) }

        val first = fields(request)
        val second = fields(request)

        assertEquals(
            mapOf("project" to mapOf("receiptId" to input.receiptId, "digest" to input.identity)),
            first["inputReceipts"],
        )
        assertEquals(action.toolchain, first["toolchainId"])
        assertEquals(action.native?.toolchainRevision, first["toolchainRevision"])
        val firstReview = first["review"] as Map<*, *>
        val secondReview = second["review"] as Map<*, *>
        assertEquals(action.id, firstReview["planId"])
        assertEquals(firstReview["planRevision"], secondReview["planRevision"])
        assertNotEquals(firstReview["authorizationRef"], secondReview["authorizationRef"])
        assertEquals(input.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(input.identity, sdkIdeText(replay.payload(0), "expectedDigest"))
    }

    @ParameterizedTest
    @CsvSource(
        "changed action,sdk.build-inputs",
        "omitted slot,sdk.build-inputs",
        "unreviewed slot,sdk.build-inputs",
        "blank receipt,sdk.build-input-receipt",
        "missing owner,sdk.build-input-receipt",
        "changed workspace,sdk.build-input-receipt",
        "different project,sdk.build-input-project",
    )
    fun refusesApprovalWhenTheCoursePackageInputCannotBelongToTheReviewedBuild(
        reason: String,
        expected: String,
    ) {
        val altered =
            when (reason) {
                "changed action" -> {
                    request.copy(declaredAction = action.copy(inputRevision = "old"))
                }

                "omitted slot" -> {
                    request.copy(inputReceipts = emptyMap())
                }

                "unreviewed slot" -> {
                    request.copy(inputReceipts = mapOf("content" to input))
                }

                "blank receipt" -> {
                    withInput(input.copy(receiptId = " "))
                }

                "missing owner" -> {
                    withInput(input.copy(target = null))
                }

                "changed workspace" -> {
                    withInput(
                        input.copy(
                            target =
                                replay.target.copy(
                                    workspace = replay.target.workspace.copy(revision = 2),
                                ),
                        ),
                    )
                }

                else -> {
                    val module = Files.createDirectory(replay.scope.root.resolve("DifferentCourse"))
                    Files.writeString(module.resolve("sarga.project.json"), """{"targets":[{"id":":partner"}]}""")
                    withInput(input.copy(target = replay.target.copy(target = "partner", moduleRoot = module.toUri())))
                }
            }

        val rejected = review.fields(altered, action, replay.scope) as Result.Failure

        assertEquals(expected, rejected.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun preservesTheSdkReceiptRejectionForTheExactCourseProject() {
        replay.fail("receipts.open", "RECEIPT_NOT_CURRENT")

        val rejected = review.fields(request, action, replay.scope) as Result.Failure

        assertEquals("RECEIPT_NOT_CURRENT", rejected.diagnostics.single().code)
        assertEquals(input.receiptId, sdkIdeText(replay.payload(0), "receiptId"))
        assertEquals(1L, replay.requestCount())
    }

    @Test
    fun acceptsTheLegacyArchiveActionWithNoNativePackageInputs() {
        val legacy = action.copy(id = "plan-archive", native = null)
        val unsupportedInput = request.copy(declaredAction = legacy)
        val old = unsupportedInput.copy(inputReceipts = null)

        val allowed = review.fields(old, legacy, replay.scope) as Result.Success
        val rejected = review.fields(unsupportedInput, legacy, replay.scope) as Result.Failure

        assertTrue(allowed.value.isEmpty())
        assertFalse(rejected.diagnostics.isEmpty())
        assertEquals("sdk.build-inputs", rejected.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    private fun withInput(artefact: ArtefactRef): BuildRequest =
        request.copy(
            inputReceipts =
                mapOf("project" to artefact),
        )

    private fun fields(selection: BuildRequest): Map<String, Any> =
        (review.fields(selection, action, replay.scope) as Result.Success).value
}
