package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijDistributionRouteReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijDelivery>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val product = ref("course.app", "unreal.game.archive", "desktop-r9")
    private val path = workspace.root.resolve("private-export/")
    private val channel =
        DeliveryChannel(
            "private",
            "local",
            "Private Export",
            target,
            capabilities,
            setOf(product.format),
            path,
            listOf("export", "validate"),
            variantId = "desktop-development",
        )
    private val issue = Diagnostic("SIGNING_REQUIRED", "error", "Use the reviewed signing identity.", null, null, null)
    private val snapshot =
        ProjectSnapshot(
            workspace,
            target.dialect,
            listOf(TargetModel(target, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)),
            target,
            emptyList(),
        )

    fun testChannelActionsAndOutputsUseOnlyCurrentExactCompatiblePackages() =
        withEvidenceWindow { window ->
            channels(channel)
            selectChannel()
            select("Delivery Action") { actions ->
                assertEquals(listOf("export", "validate"), actions)
                "validate"
            }
            val candidates =
                listOf(
                    row(product),
                    row(product.copy(receiptId = null, identity = "unretained")),
                    row(ref("course.zip", "zip", "desktop-zip")),
                    row(ref("other.app", product.format, "tablet"), variant = "android"),
                    row(ref("old.app", product.format, "old"), availability = "stale"),
                    row(ref("variant-not-reported.app", product.format, "missing-variant"), variant = null),
                )
            inventory(candidates)
            select("Select Delivery Outputs") { labels ->
                assertEquals(listOf("course.app · unreal.game.archive · desktop-r9 · ${product.uri}"), labels)
                labels.single()
            }
            review(DeliveryRequest(target, channel.id, listOf(product), "validate"), channel)
            withReview({ note -> error("Review-only provider attempted a submission: $note") }) {
                interact { controls.open(null) }
            }
            assertTrue(evidenceText(window, "Delivery Review").contains(product.identity))
        }

    fun testSingleActionDoesNotRequireAnotherPickerAndRetainsProviderRequirements() =
        withEvidenceWindow { window ->
            val selected =
                channel.copy(
                    actions = listOf("export"),
                    variantId = null,
                    requirementsRevision = "requirements-r9",
                )
            channels(selected)
            selectChannel()
            inventory(listOf(row(product, variant = null)))
            select("Select Delivery Outputs") { it.single() }
            review(DeliveryRequest(target, selected.id, listOf(product), "export"), selected)
            interact { controls.open(null) }
            assertTrue(evidenceText(window, "Delivery Review").contains(product.receiptId.orEmpty()))
        }

    fun testUnconstrainedReadOnlyDeliveryReviewAllowsUnreceiptedOutputWithExactUri() =
        withEvidenceWindow { window ->
            val expected = ref("release-notes.txt", "text/plain", null)
            val selected =
                channel.copy(
                    actions = emptyList(),
                    variantId = null,
                    formats = emptySet(),
                    destination = null,
                )
            channels(selected)
            selectChannel()
            inventory(listOf(row(expected, variant = null)))
            select(
                "Select Delivery Outputs",
            ) { labels -> labels.single().also { assertTrue(it.contains(expected.identity)) } }
            review(DeliveryRequest(target, selected.id, listOf(expected)), selected)
            interact { controls.open(null) }
            val note = evidenceText(window, "Delivery Review")
            assertTrue(note.startsWith("Private Export"))
            assertTrue(note.contains(expected.uri.toString()))
        }

    fun testChannelWithBlockingPrerequisiteShowsItsReasonBeforeAnyOutputsAreRequested() =
        withEvidenceWindow { window ->
            val blocked =
                channel.copy(
                    prerequisites =
                        listOf(
                            issue,
                            issue.copy(
                                code = "PROFILE_PENDING",
                                severity = "warning",
                                message = "Profile is still in review.",
                            ),
                        ),
                    destination = null,
                )
            channels(blocked)
            select("Distribution Channel") { labels ->
                labels.single().also { assertTrue(it.contains("local") && it.contains(issue.message)) }
            }
            interact { controls.open(null) }
            assertEquals(
                "Use the reviewed signing identity.\nProfile is still in review.",
                evidenceText(window, channel.label),
            )
        }

    fun testDecliningTheChannelActionOrOutputsNeverRequestsPreparation() {
        channels(channel)
        select("Distribution Channel", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
        interact { controls.open(null) }
        channels(channel)
        selectChannel()
        select("Delivery Action", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
        interact { controls.open(null) }
        channels(channel.copy(actions = listOf("export")))
        selectChannel()
        inventory(listOf(row(product)))
        select("Select Delivery Outputs", DialogWrapper.CANCEL_EXIT_CODE) { it.single() }
        interact { controls.open(null) }
    }

    fun testNoCompatibleOutputShowsTheEmptySelectionWithoutPreparingUnrelatedArtifacts() {
        val selected = channel.copy(actions = listOf("export"))
        channels(selected)
        selectChannel()
        inventory(
            listOf(
                row(ref("macos.app", product.format, "tablet"), variant = "android"),
                row(product.copy(receiptId = null)),
            ),
        )
        val notices = mutableListOf<String>()
        withReview({ note ->
            notices += note
            Messages.OK
        }) { interact { controls.open(null) } }
        assertEquals(listOf("Sarga returned no eligible selections."), notices)
    }

    private fun channels(vararg options: DeliveryChannel) {
        nativeRead("openProject", snapshot)
        nativeReply("channels", options.toList()) { assertEquals(target, decode<TargetRef>(it)) }
    }

    private fun selectChannel() = select("Distribution Channel") { it.single() }

    private fun inventory(items: List<ArtefactView>) {
        nativeReply("artefacts", Page(items, null, "results-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun review(
        chosen: DeliveryRequest,
        channel: DeliveryChannel,
    ) {
        nativeReply("prepareDelivery", DeliveryPlan(chosen, channel, "private-review-r9", emptyList())) {
            assertEquals(chosen, decode<DeliveryRequest>(it))
        }
    }

    private fun ref(
        path: String,
        format: String,
        id: String?,
    ) = ArtefactRef(workspace.root.resolve(path), format, "digest-$path", target, null, null, id)

    private fun row(
        ref: ArtefactRef,
        variant: String? = "desktop-development",
        availability: String = "current",
    ) = ArtefactView(
        ref,
        mapOf("availability" to availability) + listOfNotNull(variant?.let { "variantId" to it }).toMap(),
        emptyList(),
        emptyList(),
        null,
        false,
        emptyList(),
    )
}
