package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineGraph
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineRun
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Uses captured Course graph and receipt records to exercise conflicting replies and selections. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkCoursePipelineReviewTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var resolved: SdkResolvedPipeline
    private lateinit var review: PipelineRequest
    private lateinit var projectReceipt: ObjectNode
    private lateinit var contentReceipt: ObjectNode
    private lateinit var fixture: JsonNode
    private lateinit var nativeScope: Map<String, String>

    @BeforeEach
    fun selectTheRetainedCoursePackageInputs() {
        fixture = sdkPipelineFixture("course-lineage-review.json")
        replay = SdkRequestReplay(root, "course")
        replay.announceSession("recorded-course-pipeline")
        resolved = SdkResolvedPipeline(replay.channel)
        val workspace = replay.scope.root
        val declarations =
            Files.writeString(
                workspace.resolve("sarga.project.json"),
                """{"targets":[{"id":":course"}]}""",
            )
        nativeScope = replay.requests.exportScope.second +
            mapOf(
                "graphRevision" to artefactDigest(declarations),
                "moduleId" to ":",
                "dialect" to "kotlin",
            )
        projectReceipt = fixture.required("project").deepCopy<ObjectNode>()
        contentReceipt = fixture.required("content").deepCopy<ObjectNode>()
        val source =
            ArtefactRef(
                workspace.resolve("course-artefacts.yaml").toUri(),
                "sarga-pipeline",
                "course",
                replay.target,
                null,
                null,
            )
        val graph = fixture.required("graph")
        val registration =
            PipelineEntry(
                graph.sdkText("pipelineRef"),
                "Course artefacts",
                "1",
                "sarga.run.json",
                true,
                source,
                "registration",
            )
        review =
            PipelineRequest(
                replay.target,
                source,
                "package",
                emptyList(),
                null,
                null,
                registration,
                graph.sdkText("graphRevision"),
                mapOf(
                    "project" to relocate(projectReceipt, workspace.resolve("Course")),
                    "content" to relocate(contentReceipt, workspace.resolve("Beacon.unreal-content")),
                ),
            )
    }

    @AfterEach
    fun closeWorkspaceBinding() = replay.close()

    @Test
    fun resolvesForwardExportsAndTypedInputsAcrossTheActualSdkGraphPages() {
        val pages = fixture.items("pages").map { pinned(it, replay.requests.exportScope.second) }
        pages.forEach { replay.respond("pipeline.graph", it) }

        val result = assertInstanceOf<Result.Success<PipelineGraph>>(resolved.graph(replay.requests, review)).value

        assertEquals(listOf("descriptor", "map", "blender-import", "package"), result.nodes.map { it.id })
        assertEquals(setOf("descriptor", "blender-import"), result.dependencies.getValue("package").toSet())
        assertEquals(
            setOf("project", "content"),
            result.handoffs
                .filter { it.toNode == "package" }
                .map { it.toSlot }
                .toSet(),
        )
        assertEquals(fixture.required("graph").items("exports").map { it.sdkText("id") }, result.exports.map { it.id })
        assertEquals(pages.first().sdkText("nextCursor"), replay.payload(1).sdkText("cursor"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["foreign target", "source changed", "undeclared stage", "whole graph with inputs", "extra input"],
    )
    fun refusesToAdmitAStageWithoutAnExactReview(reason: String) {
        replay.respond("pipeline.graph", pinned(fixture.required("graph"), nativeScope))
        val project = review.inputBindings.getValue("project")
        val wrongTarget = project.copy(target = replay.target.copy(graphFingerprint = "another-project-graph"))
        val (request, code) =
            when (reason) {
                "foreign target" -> {
                    review.copy(inputBindings = review.inputBindings + ("project" to wrongTarget)) to
                        "pipeline.input-target"
                }

                "source changed" -> {
                    review to "pipeline.graph-changed"
                }

                "undeclared stage" -> {
                    review.copy(stageId = "missing") to "pipeline.stage"
                }

                "whole graph with inputs" -> {
                    review.copy(stageId = null) to "pipeline.inputs"
                }

                else -> {
                    review.copy(inputBindings = review.inputBindings + ("map" to project)) to "pipeline.inputs"
                }
            }

        assertEquals(code, denied(request, sourceCurrent = reason != "source changed"))
        assertEquals(1L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(strings = ["stage", "workflow", "revision", "output", "version", "unavailable"])
    fun refusesAReceiptThatNoLongerRepresentsTheOriginalUnrealProjectInput(reason: String) {
        replay.respond("pipeline.graph", pinned(fixture.required("graph"), nativeScope))
        val record = projectReceipt.required("receipt") as ObjectNode
        val workflow = record.required("workflow") as ObjectNode
        when (reason) {
            "stage" -> record.put("stageId", "map")
            "workflow" -> workflow.put("pipelineRef", ":other-course")
            "revision" -> workflow.put("graphRevision", "old-course-graph")
            "output" -> workflow.put("outputId", "cooked-content")
            "version" -> record.put("formatVersion", 2)
            else -> projectReceipt.put("availability", "replaced")
        }
        replay.respond("receipts.open", projectReceipt)

        assertEquals(if (reason == "unavailable") "artefact.modified" else "pipeline.input-producer", denied(review))
        assertEquals(2L, replay.requestCount())
        val chosen = review.inputBindings.getValue("project")
        assertEquals(chosen.receiptId, replay.payload(1).sdkText("receiptId"))
        assertEquals(chosen.identity, replay.payload(1).sdkText("expectedDigest"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = ["changed graph", "legacy list", "missing receipt", "blank receipt", "second receipt unavailable"],
    )
    fun refusesUnverifiedCourseInputsBeforeNativeAdmission(reason: String) {
        replay.respond("pipeline.graph", pinned(fixture.required("graph"), nativeScope))
        val prior = review.inputBindings.getValue("project")
        val (request, expected) =
            when (reason) {
                "changed graph" -> {
                    review.copy(graphRevision = "previous-course-graph") to "pipeline.graph-changed"
                }

                "legacy list" -> {
                    review.copy(inputs = listOf(prior)) to "pipeline.inputs"
                }

                "missing receipt" -> {
                    review.copy(
                        inputBindings = review.inputBindings + ("project" to prior.copy(receiptId = null)),
                    ) to "pipeline.input-receipt"
                }

                "blank receipt" -> {
                    review.copy(
                        inputBindings = review.inputBindings + ("project" to prior.copy(receiptId = " ")),
                    ) to "pipeline.input-receipt"
                }

                else -> {
                    replay.respond("receipts.open", projectReceipt)
                    replay.fail("receipts.open", "RECEIPT_CONTENT_UNAVAILABLE")
                    review to "RECEIPT_CONTENT_UNAVAILABLE"
                }
            }

        assertEquals(expected, denied(request))
        if (reason == "second receipt unavailable") {
            assertEquals(3L, replay.requestCount())
            assertEquals(review.inputBindings.getValue("content").receiptId, replay.payload(2).sdkText("receiptId"))
        } else {
            assertEquals(1L, replay.requestCount())
        }
    }

    @Test
    fun keepsTheNativeGraphRejectionWithoutOpeningTheStageInputs() {
        replay.fail("pipeline.graph", "PIPELINE_PROFILE_UNAVAILABLE")

        assertEquals("PIPELINE_PROFILE_UNAVAILABLE", denied(review))
        assertEquals(1L, replay.requestCount())
        assertEquals(review.registration?.id, replay.payload(0).sdkText("pipelineRef"))
    }

    @Test
    fun forwardsExactSavedPredecessorReceiptsAndPreservesAStaleAdmissionDiagnostic() {
        replay.respond("pipeline.graph", pinned(fixture.required("graph"), nativeScope))
        replay.respond("receipts.open", projectReceipt)
        replay.respond("receipts.open", contentReceipt)
        replay.fail("pipeline.start", "PIPELINE_REVIEW_STALE")

        assertEquals("PIPELINE_REVIEW_STALE", denied(review))
        assertEquals(4L, replay.requestCount())
        val sent = replay.payload(3)
        assertEquals("package", sent.sdkText("stageId"))
        assertEquals(review.graphRevision, sent.sdkText("graphRevision"))
        val accepted = sent.required("inputBindings").properties().associate { it.key to it.value.textValue() }
        assertEquals(review.inputBindings.mapValues { it.value.receiptId }, accepted)
        assertTrue(sent.required("review").sdkText("authorizationRef").isNotBlank())
    }

    @Test
    fun retainsTheExactExplicitProfileAndInputReceiptsInAPackageAdmission() {
        val profile = "unreal-editor"
        val current = pinned(fixture.required("graph"), nativeScope) as ObjectNode
        current.put("profileId", profile)
        replay.respond("pipeline.graph", current)
        replay.respond("receipts.open", projectReceipt)
        replay.respond("receipts.open", contentReceipt)
        replay.fail("pipeline.start", "PIPELINE_PROFILE_UNAVAILABLE")

        assertEquals("PIPELINE_PROFILE_UNAVAILABLE", denied(review.copy(profile = profile)))

        assertEquals(profile, sdkIdeText(replay.payload(0), "profileId"))
        val admission = replay.payload(3)
        assertEquals(profile, sdkIdeText(admission, "profileId"))
        assertEquals(review.graphRevision, sdkIdeText(admission, "graphRevision"))
        assertEquals(
            review.inputBindings.getValue("project").receiptId,
            sdkIdeText(admission.required("inputBindings"), "project"),
        )
    }

    private fun pinned(
        page: JsonNode,
        scope: Map<String, String>,
    ): JsonNode = page.deepCopy<ObjectNode>().set<JsonNode>("scope", sdkIdeJson.valueToTree(scope))

    private fun relocate(
        envelope: ObjectNode,
        file: Path,
    ): ArtefactRef {
        val uri = Files.createDirectory(file).toUri()
        envelope.put("contentUri", uri.toASCIIString())
        val receipt = envelope.required("receipt") as ObjectNode
        receipt.put("uri", uri.toASCIIString())
        return SdkReceiptRecord(receipt, replay.scope, "current").summary(replay.target, emptyList()).ref
    }

    private fun denied(
        request: PipelineRequest,
        sourceCurrent: Boolean = true,
    ): String {
        val operation =
            SdkOperation<PipelineRun>("pipeline") {
                resolved.run(replay.scope, request, this) { sourceCurrent }
            }
        val terminal = operation.events().use { it.toList().last() }
        assertTrue(terminal.outputs.isEmpty())
        return assertInstanceOf<Result.Failure>(terminal.terminal).diagnostics.single().code
    }
}
