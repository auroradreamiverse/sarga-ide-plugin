package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBaseBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBuildIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryContentEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackageManifest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijDeliverySelectionReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijDelivery>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val receipt =
        ArtefactRef(
            workspace.root.resolve("products/Course.app"),
            "unreal.game.archive",
            "course-package-digest",
            target,
            "unreal-package-course",
            null,
            "course-package-9",
        )
    private val channel =
        DeliveryChannel(
            "course-private",
            "local",
            "Course Private Review",
            target,
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            setOf(receipt.format),
            workspace.root.resolve("delivery/"),
            listOf("export"),
            variantId = "desktop-development",
            requirementsRevision = "channel-r9",
        )
    private val request = DeliveryRequest(target, channel.id, listOf(receipt), "export")
    private val plan = DeliveryPlan(request, channel, "private-delivery-plan", emptyList(), "private-delivery-approval")
    private val evidence =
        IntellijEvidenceChoice(receipt, null, null, null, null, null, null, null, request, channel)

    fun testContextRequiresTheExactReviewedPackageOwnedByTheSelectedChannel() {
        val foreign = target.copy(target = "reviewer")
        val missing = receipt.copy(receiptId = null)
        val providerChoices =
            listOf(
                evidence.copy(delivery = request.copy(outputs = emptyList())),
                evidence.copy(delivery = request.copy(outputs = listOf(receipt, receipt))),
                evidence.copy(delivery = request.copy(outputs = listOf(receipt.copy(identity = "replacement")))),
                evidence.copy(delivery = request.copy(target = foreign)),
                evidence.copy(delivery = request.copy(channelId = "another-channel")),
                evidence.copy(delivery = request.copy(actionId = "upload")),
                evidence.copy(delivery = request.copy(actionId = null)),
                evidence.copy(deliveryChannel = channel.copy(target = foreign)),
                evidence.copy(deliveryChannel = channel.copy(id = "changed")),
                evidence.copy(deliveryChannel = channel.copy(formats = setOf("zip"))),
                evidence.copy(deliveryChannel = channel.copy(formats = emptySet())),
                evidence.copy(deliveryChannel = channel.copy(actions = emptyList())),
                evidence.copy(ref = missing, delivery = request.copy(outputs = listOf(missing))),
            )
        providerChoices.forEach { selected ->
            assertEquals(
                selected.toString(),
                "The saved package or delivery choice changed. Open the current Results action.",
                failure(selected),
            )
        }
    }

    fun testOmittedPackageOrChannelDoesNotInferANewSelection() {
        assertEquals("Select the exact package and delivery destination.", failure(evidence.copy(delivery = null)))
        assertEquals("Select a compatible SDK channel.", failure(evidence.copy(deliveryChannel = null)))
    }

    fun testPlanMustKeepTheReviewedRequestChannelDestinationAndRequirementsRevision() {
        val other = target.copy(workspace = workspace.copy(revision = 8))
        val changed =
            listOf(
                plan.copy(request = request.copy(channelId = "alternate")),
                plan.copy(request = request.copy(target = other)),
                plan.copy(request = request.copy(actionId = "submit")),
                plan.copy(request = request.copy(outputs = listOf(receipt.copy(identity = "replacement")))),
                plan.copy(channel = channel.copy(id = "other")),
                plan.copy(channel = channel.copy(target = other)),
                plan.copy(channel = channel.copy(destination = workspace.root.resolve("public/"))),
                plan.copy(channel = channel.copy(destination = null)),
                plan.copy(channel = channel.copy(requirementsRevision = null)),
                plan.copy(channel = channel.copy(requirementsRevision = "channel-r10")),
            )
        for (replacement in changed) {
            prepared(replacement)
            assertEquals(
                replacement.toString(),
                "Sarga returned a different delivery selection. Review the current channel.",
                failure(evidence),
            )
        }
    }

    fun testUnspecifiedRequirementsRevisionCanAcceptTheRevisionReportedByTheSdk() =
        withEvidenceWindow { window ->
            prepared(plan)
            val selection = evidence.copy(deliveryChannel = channel.copy(requirementsRevision = null))
            withReview({ error("A review-only channel requested submission: $it") }) {
                interact { controls.contextual(selection) }
            }
            val shown = evidenceText(window, "Delivery Review")
            assertTrue(shown.contains(checkNotNull(channel.destination).toString()))
            assertTrue(shown.contains(receipt.identity))
        }

    fun testNativeNamesAndExactArchiveEvidenceAreRetainedWhenSubmissionIsDeclined() =
        withEvidenceWindow { window ->
            val canSubmit = channel.copy(capabilities = channel.capabilities.copy(available = setOf("submit")))
            val packaged =
                DeliveryPackage(
                    checkNotNull(receipt.receiptId),
                    receipt.identity,
                    receipt.format,
                    "Course-Development.app.zip",
                )
            val native = NativeDeliveryPlan("private-package-r9", "export", "desktop-development", listOf(packaged))
            val reviewed = plan.copy(channel = canSubmit, native = native)
            prepared(reviewed)
            val prompts = mutableListOf<String>()
            withReview({ prompt ->
                prompts += prompt
                Messages.NO
            }) {
                interact { controls.contextual(evidence.copy(deliveryChannel = canSubmit)) }
            }
            val review = evidenceText(window, "Delivery Review")
            assertTrue(review.contains("Action · export · Build variant · desktop-development"))
            assertTrue(review.contains(packaged.artifactName))
            assertTrue(review.contains(receipt.identity))
            assertTrue(review.contains(packaged.receiptId))
            assertEquals("Submit reviewed outputs?\n$review", prompts.single().trimEnd())
        }

    fun testProviderErrorPreventsSubmissionWhileWarningAllowsReviewOfTheSameArchive() =
        withEvidenceWindow { window ->
            val canSubmit = channel.copy(capabilities = channel.capabilities.copy(available = setOf("submit")))
            val canReview = evidence.copy(deliveryChannel = canSubmit)
            val pending =
                Diagnostic(
                    "PACKAGE_VERIFICATION",
                    "error",
                    "Wait for local package signature verification.",
                    null,
                    null,
                    null,
                )
            prepared(plan.copy(channel = canSubmit, diagnostics = listOf(pending)))
            withReview({ error("An error diagnostic reached submission: $it") }) {
                interact { controls.contextual(canReview) }
            }
            assertTrue(evidenceText(window, "Delivery Review").contains(pending.description()))
            prepared(plan.copy(channel = canSubmit, diagnostics = listOf(pending.copy(severity = "warning"))))
            var reviewed = false
            withReview({ note ->
                assertTrue(note.contains(checkNotNull(receipt.receiptId)))
                reviewed = true
                Messages.NO
            }) { interact { controls.contextual(canReview) } }
            assertTrue(reviewed)
        }

    fun testPatchReviewShowsTheExactBaseBuildAndChunkDependencyBeforeAnyExport() =
        withEvidenceWindow { window ->
            val canSubmit = channel.copy(capabilities = channel.capabilities.copy(available = setOf("submit")))
            val patch =
                DeliveryPackageManifest(
                    1,
                    "arrival-patch-manifest",
                    "sha-patch-manifest",
                    "patch",
                    target.target,
                    DeliveryBuildIdentity("course", "build-10", "0.1.1"),
                    DeliveryBaseBuild("arrival-build-9", DeliveryBuildIdentity("course", "build-9", "0.1.0")),
                    listOf(
                        DeliveryContentEntry("core", "terrain-r10", "sha-terrain", 5702, emptyList()),
                        DeliveryContentEntry("arrival", "arrival-scene-r10", "sha-arrival-scene", 531, listOf("core")),
                    ),
                    baseDigest = "sha-base-build",
                )
            val full =
                patch.copy(
                    receiptId = "arrival-app-manifest",
                    digest = "sha-app-manifest",
                    kind = "application",
                    base = null,
                    baseDigest = null,
                )
            val packageOutput =
                DeliveryPackage(
                    checkNotNull(receipt.receiptId),
                    receipt.identity,
                    receipt.format,
                    "Course-Development.app.zip",
                )
            for (reviewed in listOf(patch, full)) {
                val native =
                    NativeDeliveryPlan(
                        "private-package-r9",
                        "export",
                        "desktop-development",
                        listOf(packageOutput),
                        listOf(reviewed),
                    )
                prepared(plan.copy(channel = canSubmit, native = native))
                withReview({ note ->
                    val facts =
                        listOf(
                            "${reviewed.kind} · course · Build build-10 · Version 0.1.1",
                            "Manifest · ${reviewed.receiptId} · ${reviewed.digest}",
                            "Chunk core · 5702 bytes · terrain-r10 · sha-terrain",
                            "Chunk arrival · 531 bytes · arrival-scene-r10 · sha-arrival-scene",
                            "Dependencies · core",
                        )
                    assertTrue(note.lines().containsAll(facts))
                    val hasBase = reviewed.base != null
                    assertEquals(hasBase, note.lines().contains("Base · course · Build build-9 · Version 0.1.0"))
                    assertEquals(hasBase, note.lines().contains("Base receipt · arrival-build-9 · sha-base-build"))
                    Messages.NO
                }) { interact { controls.contextual(evidence.copy(deliveryChannel = canSubmit)) } }
                assertTrue(evidenceText(window, "Delivery Review").contains(packageOutput.artifactName))
            }
        }

    private fun prepared(reply: DeliveryPlan) {
        nativeReply("prepareDelivery", reply) { assertEquals(request, decode<DeliveryRequest>(it)) }
    }

    private fun failure(selected: IntellijEvidenceChoice): String? =
        interact { runCatching { controls.contextual(selected) }.exceptionOrNull()?.message }
}
