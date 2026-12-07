package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBaseBuild
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryBuildIdentity
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryContentEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackage
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPackageManifest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.nio.file.Path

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

    fun testDistributionReviewBindsTheChosenActionAndShowsOnlyCurrentVariantReceipts() =
        withEvidenceWindow { window ->
            val route = channel.copy(actions = listOf("plan", "export"))
            channelRoute(route)
            select("Delivery Action") { actions ->
                assertEquals(listOf("plan", "export"), actions)
                "plan"
            }
            val persisted = output(receipt)
            val foreign = output(receipt.copy(identity = "shipping"), variant = "desktop-shipping")
            val stale = output(receipt.copy(identity = "superseded"), status = "stale")
            val incompatible = output(receipt.copy(format = "sarga.unreal.project"))
            val unverified = output(receipt.copy(receiptId = null, identity = "unverified"))
            outputs(listOf(persisted, foreign, stale, incompatible, unverified))
            select("Select Delivery Outputs") { labels ->
                assertEquals(listOf("Course.app · ${receipt.format} · ${receipt.receiptId} · ${receipt.uri}"), labels)
                labels.single()
            }
            val exact = request.copy(actionId = "plan")
            nativeReply("prepareDelivery", plan.copy(request = exact, channel = route)) {
                assertEquals(exact, decode<DeliveryRequest>(it))
            }
            withReview(
                { note -> error("Review-only plan tried to submit: $note") },
            ) { interact { controls.open(null) } }
            assertTrue(evidenceText(window, "Delivery Review").contains(receipt.identity))
        }

    fun testDeliveryWithoutAFormatOrActionRestrictionKeepsTheExactUnreceiptedOutputForReview() =
        withEvidenceWindow { window ->
            val reviewOnly = channel.copy(actions = emptyList(), formats = emptySet(), variantId = null)
            channelRoute(reviewOnly)
            val report =
                receipt.copy(
                    uri = workspace.root.resolve("reports/Arrival.pdf"),
                    receiptId = null,
                    format = "pdf",
                    identity = "signed-review-report",
                )
            outputs(listOf(output(report, variant = null)))
            select("Select Delivery Outputs") { labels ->
                assertEquals(listOf("Arrival.pdf · pdf · signed-review-report · ${report.uri}"), labels)
                labels.single()
            }
            val exact = request.copy(outputs = listOf(report), actionId = null)
            nativeReply("prepareDelivery", plan.copy(request = exact, channel = reviewOnly)) {
                assertEquals(exact, decode<DeliveryRequest>(it))
            }
            interact { controls.open(null) }
            assertTrue(evidenceText(window, "Delivery Review").contains(report.identity))
        }

    fun testCancellingBeforeDistributionActionOrOutputReviewLeavesTheReviewedEvidenceUntouched() =
        withEvidenceWindow { window ->
            val route = channel.copy(actions = listOf("plan", "export"))
            val before = window.contentManager.selectedContent
            for (cancelAction in listOf(true, false)) {
                channelRoute(route)
                select(
                    "Delivery Action",
                    exit = if (cancelAction) DialogWrapper.CANCEL_EXIT_CODE else DialogWrapper.OK_EXIT_CODE,
                ) {
                    it.last()
                }
                if (!cancelAction) {
                    outputs(listOf(output(receipt)))
                    select(
                        "Select Delivery Outputs",
                        exit = DialogWrapper.CANCEL_EXIT_CODE,
                    ) { labels -> labels.single() }
                }
                interact { controls.open(null) }
                assertSame(before, window.contentManager.selectedContent)
            }
        }

    fun testBlockedChannelRetainsItsProviderReasonWithoutCataloguingAnyOutputs() =
        withEvidenceWindow { window ->
            val issue = Diagnostic("SIGNING_REQUIRED", "error", "Register the Course signature.", null, null, null)
            val blocked = channel.copy(destination = null, prerequisites = listOf(issue))
            channelRoute(blocked)
            interact { controls.open(null) }
            assertEquals(issue.message, evidenceText(window, blocked.label))
        }

    fun testReadOnlyDeliveryStatusReopensTheExactReceiptAndReplacesOnlyItsOwnJournalEntry() {
        val pinned = NativeDeliveryReceipt("sdk-delivery-9", "dedup", null, channel.destination)
        val earlier = DeliveryReceipt(plan, "accepted", receipt, emptyList(), emptyList(), pinned)
        val sibling = earlier.copy(native = pinned.copy(id = "sibling-delivery"))
        val log = receipt.copy(uri = workspace.root.resolve("reports/receipt.log"), format = "log", receiptId = "log")
        val problem = Diagnostic("SIGNING_WARNING", "warning", "Studio profile was refreshed.", null, null, null)
        val changed = Diagnostic("NETWORK_LOST", "error", "Provider status could not be updated.", null, null, null)
        val updated =
            earlier.copy(
                status = "retained",
                evidence = listOf(receipt, log, log),
                diagnostics = listOf(problem, changed),
                native = pinned.copy(providerReceiptId = "provider-9"),
            )
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        withJournal(listOf(earlier, sibling)) {
            projectSnapshot(target)
            select("Retained Sarga Delivery") { labels ->
                assertEquals(2, labels.size)
                labels.single { it.endsWith(pinned.id) }
            }
            nativeReply("deliveryStatus", updated) {
                assertEquals(DeliveryStatusSelection(target, earlier), decode<DeliveryStatusSelection>(it))
            }
            interact { controls.status(null) }
            assertEquals(listOf(sibling, updated), journal())
            val console = consoles.single().executionConsole as ConsoleViewImpl
            console.flushDeferredText()
            val lines = checkNotNull(console.editor).document.text.lines()
            assertTrue(lines.contains("provider-9"))
            assertTrue(lines.contains("retained"))
            assertEquals(1, lines.count { it.endsWith(receipt.uri.toString()) })
            assertEquals(1, lines.count { it.endsWith(log.uri.toString()) })
            assertTrue(lines.any { it.contains(changed.message) })
            assertTrue(lines.any { it.contains(problem.message) })
        }
    }

    fun testLegacyProviderStatusWithoutANativeIdStaysReadOnlyAndCannotOverwriteTheJournal() {
        val earlier = DeliveryReceipt(plan, "accepted", receipt, emptyList(), emptyList())
        val reported = earlier.copy(status = "reported", receipt = null)
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        withJournal(listOf(earlier)) {
            projectSnapshot(target)
            select("Retained Sarga Delivery") { labels ->
                assertEquals(listOf("${channel.label} · accepted"), labels)
                labels.single()
            }
            nativeReply("deliveryStatus", reported) {
                assertEquals(DeliveryStatusSelection(target, earlier), decode<DeliveryStatusSelection>(it))
            }
            interact { controls.status(null) }
            assertEquals(listOf(earlier), journal())
            val console = consoles.single().executionConsole as ConsoleViewImpl
            console.flushDeferredText()
            assertEquals("reported", checkNotNull(console.editor).document.text.trim())
        }
    }

    fun testOpaqueArchivedOutputUsesItsReceiptIdentityInDistributionReview() =
        withEvidenceWindow { window ->
            val route = channel.copy(destination = null)
            val archived = receipt.copy(uri = URI("urn:sarga:delivery:course-package-9"))
            val reviewed = request.copy(outputs = listOf(archived))
            channelRoute(route)
            outputs(listOf(output(archived)))
            select("Select Delivery Outputs") { labels ->
                assertEquals(listOf("${archived.format} · ${archived.receiptId} · ${archived.uri}"), labels)
                labels.single()
            }
            nativeReply("prepareDelivery", plan.copy(request = reviewed, channel = route)) {
                assertEquals(reviewed, decode<DeliveryRequest>(it))
            }
            interact { controls.open(null) }
            val shown = evidenceText(window, "Delivery Review")
            assertEquals(route.label, shown.lineSequence().first())
            assertTrue(shown.contains(archived.uri.toString()))
        }

    fun testCancellingChannelSelectionCannotPrepareAPlan() =
        withEvidenceWindow { window ->
            val model =
                TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), channel.capabilities)
            val external = channel.copy(id = "private-store", label = "Private Review Store", destination = null)
            nativeRead("openProject", ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList()))
            nativeReply("channels", listOf(channel, external)) { assertEquals(target, decode<TargetRef>(it)) }
            select("Distribution Channel", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(2, labels.size)
                labels.last().also { assertTrue(it.startsWith(external.label)) }
            }
            val before = window.contentManager.selectedContent
            interact { controls.open(null) }
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testFreshDeliveryStatusUsesTheCurrentGraphWithinTheRetainedProjectOnly() {
        val pinned = NativeDeliveryReceipt("sdk-delivery-9", "dedup", null, channel.destination)
        val earlier = DeliveryReceipt(plan, "accepted", receipt, emptyList(), emptyList(), pinned)
        val otherRoot = workspace.copy(root = URI("file:///another-course/"))
        val otherTarget = target.copy(workspace = otherRoot)
        val foreign =
            earlier.copy(
                plan = plan.copy(request = request.copy(target = otherTarget)),
                native = pinned.copy(id = "other-project"),
            )
        val current = target.copy(graphFingerprint = "graph-r10")
        val normalized = earlier.copy(status = "reported")
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        withJournal(listOf(foreign, earlier)) {
            projectSnapshot(current)
            select("Retained Sarga Delivery") { labels ->
                labels.single().also { assertTrue(it.endsWith(pinned.id)) }
            }
            nativeReply("deliveryStatus", normalized) {
                assertEquals(DeliveryStatusSelection(current, earlier), decode<DeliveryStatusSelection>(it))
            }
            interact { controls.status(null) }
            assertEquals(listOf(foreign, normalized), journal())
            assertEquals(1, consoles.size)
        }
    }

    fun testRootOutputRetainsItsReceiptWithoutAnEmptyFileNameInThePicker() =
        withEvidenceWindow { window ->
            val localRoot = URI("file:///")
            val rootOutput = receipt.copy(uri = localRoot, receiptId = "mounted-output")
            channelRoute(channel)
            outputs(listOf(output(rootOutput)))
            val reviewed = request.copy(outputs = listOf(rootOutput))
            select("Select Delivery Outputs") { labels ->
                assertEquals(listOf("${rootOutput.format} · mounted-output · $localRoot"), labels)
                labels.single()
            }
            nativeReply("prepareDelivery", plan.copy(request = reviewed)) {
                assertEquals(reviewed, decode<DeliveryRequest>(it))
            }
            interact { controls.open(null) }
            assertTrue(evidenceText(window, "Delivery Review").contains("mounted-output"))
        }

    fun testDeclinedRetainedDeliveryStatusDoesNotChangeTheExistingReceiptJournal() {
        val earlier =
            DeliveryReceipt(
                plan,
                "accepted",
                receipt,
                emptyList(),
                emptyList(),
                NativeDeliveryReceipt("sdk-delivery-9", "dedup", null, channel.destination),
            )
        withJournal(listOf(earlier)) {
            projectSnapshot(target)
            select("Retained Sarga Delivery", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single().also { assertTrue(it.endsWith("sdk-delivery-9")) }
            }
            interact { controls.status(null) }
            assertEquals(listOf(earlier), journal())
        }
    }

    private fun projectSnapshot(active: TargetRef) {
        val model =
            TargetModel(active, listOf(workspace.root), emptyList(), emptyList(), emptyList(), channel.capabilities)
        nativeRead("openProject", ProjectSnapshot(workspace, active.dialect, listOf(model), active, emptyList()))
    }

    private fun journal(): List<DeliveryReceipt> {
        val property = checkNotNull(PropertiesComponent.getInstance(project).getValue("sarga.deliveryReceipts"))
        return decode(
            com.google.gson.JsonParser
                .parseString(property),
        )
    }

    private fun withJournal(
        values: List<DeliveryReceipt>,
        check: () -> Unit,
    ) {
        val storage = PropertiesComponent.getInstance(project)
        val key = "sarga.deliveryReceipts"
        val original = storage.getValue(key)
        try {
            storage.setValue(key, wireJson.toJson(values))
            check()
        } finally {
            if (original == null) storage.unsetValue(key) else storage.setValue(key, original)
        }
    }

    private fun output(
        ref: ArtefactRef,
        variant: String? = "desktop-development",
        status: String = "current",
    ) = ArtefactView(
        ref,
        mapOf("availability" to status) + listOfNotNull(variant?.let { "variantId" to it }),
        emptyList(),
        emptyList(),
        null,
        false,
        emptyList(),
    )

    private fun outputs(items: List<ArtefactView>) {
        nativeReply("artefacts", Page(items, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun channelRoute(route: DeliveryChannel) {
        val model =
            TargetModel(target, listOf(workspace.root), emptyList(), emptyList(), emptyList(), channel.capabilities)
        val snapshot = ProjectSnapshot(workspace, target.dialect, listOf(model), target, emptyList())
        nativeRead("openProject", snapshot) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
        nativeReply("channels", listOf(route)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Distribution Channel") { labels ->
            val expected =
                listOf(route.label, route.destination?.toString() ?: route.kind) + route.formats +
                    route.prerequisites.map { it.message }
            assertEquals(listOf(expected.joinToString(" · ")), labels)
            labels.single()
        }
    }

    private fun prepared(reply: DeliveryPlan) {
        nativeReply("prepareDelivery", reply) { assertEquals(request, decode<DeliveryRequest>(it)) }
    }

    private fun failure(selected: IntellijEvidenceChoice): String? =
        interact { runCatching { controls.contextual(selected) }.exceptionOrNull()?.message }
}
