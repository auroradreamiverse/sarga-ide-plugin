package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkDeliveryPlanningTest {
    @TempDir
    lateinit var root: Path

    private lateinit var workspace: Path
    private lateinit var channel: SdkConnection
    private lateinit var planning: SdkDeliveryPlanning
    private lateinit var scope: SdkBuildScope
    private lateinit var recorded: ObjectNode
    private lateinit var request: DeliveryRequest

    @BeforeEach
    fun loadTheReviewedCourseExport() {
        workspace = Files.createDirectory(root.resolve("Course")).toRealPath()
        val sdk = workspace.resolve("sarga")
        val owner = WorkspaceRef("course", workspace.toUri(), 1)
        val target = TargetRef(owner, ":", "course", sdk.toString(), "course-graph", SourceDialect.KOTLIN)
        scope = SdkBuildScope(workspace, target)
        channel = SdkConnection(sdk, owner, "course-sdk", emptySet(), emptySet())
        planning = SdkDeliveryPlanning(channel)
        recorded =
            checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-delivery-plan.json"))
                .use { sdkIdeJson.readTree(it) as ObjectNode }
        channelRow(recorded).put("destination", workspace.resolve("local-export").toUri().toString())
        val selected = recorded.items("packages").single()
        val archive =
            ArtefactRef(
                workspace.resolve(sdkIdeText(selected, "artifactName")).toUri(),
                sdkIdeText(selected, "format"),
                sdkIdeText(selected, "digest"),
                target,
                null,
                null,
                sdkIdeText(selected, "receiptId"),
            )
        request = DeliveryRequest(target, "course-local", listOf(archive), "export")
    }

    @AfterEach
    fun closeWorkspaceBinding() = channel.close()

    @Test
    fun retainsTheExactCoursePackageAndDestinationForReview() {
        val selected = planning.decodeChannel(scope, request.target, channelRow(recorded))
        val plan = planning.decodePlan(scope, request, selected, "export", "jvm", recorded)
        assertEquals(request, plan.request)
        assertEquals(workspace.resolve("local-export").toUri(), plan.channel.destination)
        assertEquals(setOf("review", "submit"), plan.channel.capabilities.available)
        assertEquals(emptyList<Any>(), plan.diagnostics)
        assertEquals(sdkIdeText(recorded, "planRevision"), plan.fingerprint)
        val native = checkNotNull(plan.native)
        assertEquals("jvm", native.variantId)
        assertEquals("export", native.actionId)
        val packageReview = native.packages.single()
        assertEquals("plan.jar", packageReview.artifactName)
        assertEquals(request.outputs.single().identity, packageReview.digest)
        assertFalse(Files.exists(workspace.resolve("local-export")))
    }

    @ParameterizedTest
    @ValueSource(strings = ["target", "relative", "non-file", "outside", "root", "traversal"])
    fun refusesAChannelOutsideItsReviewedProject(dimension: String) {
        val row = channelRow(recorded)
        val expected =
            when (dimension) {
                "target" -> {
                    row.put("targetId", ":other")
                    "Sarga returned a channel for a different target."
                }

                "relative" -> {
                    row.put("destination", "course-export")
                    "Sarga returned a relative provider destination."
                }

                "non-file" -> {
                    row.put("destination", "https://example.invalid/course-export")
                    "Sarga returned a local export destination outside the selected workspace."
                }

                "root", "traversal" -> {
                    val unscoped = if (dimension == "root") workspace else workspace.resolve("../export")
                    row.put("destination", unscoped.toUri().toString())
                    "Sarga returned a local export destination outside the selected workspace."
                }

                else -> {
                    row.put(
                        "destination",
                        root
                            .toRealPath()
                            .resolve("other-project")
                            .toUri()
                            .toString(),
                    )
                    "Sarga returned a local export destination outside the selected workspace."
                }
            }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                planning.decodeChannel(scope, request.target, row)
            }
        assertEquals(expected, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["actions", "destination", "prerequisite"])
    fun exposesReviewWithoutSubmitWhenTheChannelCannotExport(dimension: String) {
        val row = channelRow(recorded)
        when (dimension) {
            "actions" -> {
                row.putArray("actions")
            }

            "destination" -> {
                row.remove("destination")
            }

            else -> {
                row
                    .withArray("prerequisites")
                    .addObject()
                    .put("code", "DELIVERY_CREDENTIALS_REQUIRED")
                    .put("message", "The distribution profile is unavailable.")
            }
        }
        val disabled = planning.decodeChannel(scope, request.target, row)
        assertEquals(setOf("review"), disabled.capabilities.available)
        if (dimension == "prerequisite") {
            assertEquals("DELIVERY_CREDENTIALS_REQUIRED", disabled.prerequisites.single().code)
        } else {
            assertTrue(disabled.prerequisites.isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["channel", "action", "variant", "digest", "format", "receipt", "count", "name"])
    fun refusesAReviewThatChangedAnySelectedPackageOrChannel(dimension: String) {
        val selected = planning.decodeChannel(scope, request.target, channelRow(recorded))
        val value = recorded.deepCopy()
        val pack = value.items("packages").single() as ObjectNode
        when (dimension) {
            "channel" -> channelRow(value).put("channelRevision", "different")
            "action" -> value.put("actionId", "submit")
            "variant" -> value.put("variantId", "android")
            "digest" -> pack.put("digest", "0".repeat(64))
            "format" -> pack.put("format", "sarga-unreal-package")
            "receipt" -> pack.put("receiptId", "different")
            "count" -> value.putArray("packages")
            else -> pack.put("artifactName", "/plan.jar")
        }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                planning.decodePlan(scope, request, selected, "export", "jvm", value)
            }
        val expectedMessage =
            when (dimension) {
                "channel", "action", "variant" -> "Sarga planned a different delivery channel, action or variant."
                "name" -> "Sarga returned a nonportable delivery file name."
                else -> "Sarga planned a different package selection."
            }
        assertEquals(expectedMessage, error.message)
    }

    @ParameterizedTest
    @ValueSource(strings = [".", "..", "subpackage/plan.jar", "subpackage\\plan.jar"])
    fun rejectsAPackageNameThatCouldLeaveTheSelectedExportDirectory(name: String) {
        val selected = planning.decodeChannel(scope, request.target, channelRow(recorded))
        val row = recorded.items("packages").single() as ObjectNode
        row.put("artifactName", name)

        val error =
            assertThrows(IllegalArgumentException::class.java) {
                planning.decodePlan(scope, request, selected, "export", "jvm", recorded)
            }

        assertEquals("Sarga returned a nonportable delivery file name.", error.message)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun acceptsAManifestSelectionWithoutEvidenceOnlyWhenTheSdkReportsWhyItCannotVerifyIt(rejected: Boolean) {
        val selected = planning.decodeChannel(scope, request.target, channelRow(recorded))
        val row = recorded.items("packages").single() as ObjectNode
        row.put("format", DELIVERY_MANIFEST_FORMAT)
        val manifest = request.outputs.single().copy(format = DELIVERY_MANIFEST_FORMAT)
        val selection = request.copy(outputs = listOf(manifest))
        recorded.remove("packageManifests")
        if (rejected) {
            recorded
                .putArray("prerequisites")
                .addObject()
                .put("code", "DELIVERY_BASE_RECEIPT_UNAVAILABLE")
                .put("message", "The installed SDK could not reopen the selected base package.")
                .put("severity", "error")
            val plan = planning.decodePlan(scope, selection, selected, "export", "jvm", recorded)
            assertEquals("DELIVERY_BASE_RECEIPT_UNAVAILABLE", plan.diagnostics.single().code)
            assertTrue(checkNotNull(plan.native).packageManifests.isEmpty())
        } else {
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    planning.decodePlan(scope, selection, selected, "export", "jvm", recorded)
                }
            assertEquals("The selected SDK could not verify the selected delivery manifest.", failure.message)
        }
    }

    private fun channelRow(row: ObjectNode): ObjectNode = row.required("channel") as ObjectNode
}
