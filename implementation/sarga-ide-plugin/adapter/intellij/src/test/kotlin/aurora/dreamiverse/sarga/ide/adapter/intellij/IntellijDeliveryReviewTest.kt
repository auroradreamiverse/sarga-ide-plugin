package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeDeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijDeliveryReviewTest : IntellijSdkPlatformTestCase() {
    fun testLocalDeliveryReopensTheApprovedJVMArchiveReceiptAfterRefresh() {
        val source = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val root = Files.createTempDirectory("sarga-intellij-archive-delivery-").toRealPath()
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            copyFixtureInputs(source, root)
            val export = Files.createDirectory(root.resolve("local-export"))
            addReviewChannels(root, format = "jvm-class-archive")
            verifyLocalArchiveDelivery(root, export, window)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
            root.toFile().deleteRecursively()
        }
    }

    private fun verifyLocalArchiveDelivery(
        root: Path,
        export: Path,
        window: ToolWindow,
    ) {
        val file = checkNotNull(VfsUtil.findFile(root, true))
        val target = refreshDistanceTest(root)
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        compileArchive(file)
        val archive =
            interact {
                readSavedArtefacts(
                    requests,
                    target,
                    "jvm-class-archive",
                )
            }.single { it.isAvailable() }.ref
        val channel =
            interact { requests.query<List<DeliveryChannel>>(target, SargaWorkflowServer::channels) }
                .single { it.id == "local-review" }
        val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(result = archive))
        val context = interact { requests.actionContext(IntellijActionSelection(subject, target.workspace)) }
        val choice =
            context.actions.single { it.id == "results.delivery" }.candidates.single {
                it.evidence?.delivery?.channelId == channel.id && it.diagnostic == null
            }
        val selected = checkNotNull(choice.evidence?.delivery)
        assertEquals(listOf(archive), selected.outputs)
        val decline =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith("Submit reviewed outputs?"))
                assertTrue(message.contains(archive.identity))
                assertTrue(message.contains(checkNotNull(archive.receiptId)))
                Messages.NO
            }
        try {
            val anchor = IntellijActionAnchor(file, null, target.workspace)
            interact {
                SargaWorkflowAction.dispatchContextual(project, anchor, "results.delivery", context.scope, choice)
            }
        } finally {
            TestDialogManager.setTestDialog(decline)
        }
        Files.list(export).use { assertEquals(0L, it.count()) }
        val review = checkNotNull(window.contentManager.selectedContent)
        assertEquals("Delivery Review", review.displayName)
        val details = checkNotNull(UIUtil.findComponentOfType(review.component, JBTextArea::class.java))
        assertFalse(details.isEditable)
        assertTrue(details.text.contains(archive.identity))

        reviewArchive(checkNotNull(choice.evidence), Messages.YES)
        val delivered =
            Files.walk(export).use { files ->
                files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.toList().single()
            }
        assertEquals(-1L, Files.mismatch(Path.of(archive.uri), delivered))
        val receipt = deliveryText(consoles.last())
        val refreshed = refreshDistanceTest(root)
        assertTrue(refreshed.workspace.revision > target.workspace.revision)
        interact { project.service<IntellijDelivery>().statusForPackage(archive.copy(target = refreshed)) }
        assertEquals(receipt, deliveryText(consoles.last()))
        assertEquals(3, consoles.size)
    }

    private fun refreshDistanceTest(root: Path): TargetRef {
        val snapshot = importedProject(root, "Distance local delivery")
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        return target
    }

    private fun compileArchive(file: VirtualFile) {
        select("Sarga Build Action") { labels -> labels.single { it.startsWith("compile ·") } }
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.contains("compile"))
                Messages.YES
            }
        try {
            interact(120_000) { project.service<IntellijRunDebugViews>().build(file) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun reviewArchive(
        evidence: IntellijEvidenceChoice,
        answer: Int,
    ) {
        val archive = evidence.ref
        val channel = checkNotNull(evidence.deliveryChannel)
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith("Submit reviewed outputs?"))
                assertTrue(message.contains(archive.identity))
                assertTrue(message.contains(checkNotNull(archive.receiptId)))
                assertTrue(message.contains(checkNotNull(channel.destination).toString()))
                answer
            }
        try {
            interact { project.service<IntellijDelivery>().contextual(evidence) }
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun deliveryText(descriptor: RunContentDescriptor): String {
        assertEquals("Sarga Delivery Receipt", descriptor.displayName)
        val console = descriptor.executionConsole as ConsoleViewImpl
        console.flushDeferredText()
        val text =
            console.editor
                ?.document
                ?.text
                .orEmpty()
        assertTrue(text.contains("published"))
        return text
    }

    fun testStatusOnlyOffersProviderReceiptsForTheExactSelectedPackage() {
        val selection = archiveSelection()
        val target = checkNotNull(selection.ref.target)
        val same = receiptForStatus(target, "accepted-archive", "accepted")
        val unrelatedOutput = selection.ref.copy(identity = "changed-archive-digest")
        val different =
            same.copy(
                plan = same.plan.copy(request = same.plan.request.copy(outputs = listOf(unrelatedOutput))),
            )
        withStatusReceipts(listOf(different)) {
            val delivery = project.service<IntellijDelivery>()
            assertFalse(delivery.hasStatus(selection.ref))
            val failure = interact { runCatching { delivery.statusForPackage(selection.ref) }.exceptionOrNull() }
            assertEquals("This saved package has no retained delivery receipt.", failure?.message)
        }
        withStatusReceipts(listOf(same)) {
            assertTrue(project.service<IntellijDelivery>().hasStatus(selection.ref))
            assertFalse(project.service<IntellijDelivery>().hasStatus(unrelatedOutput))
        }
    }

    fun testContextualDeliveryRequiresAReviewedRequestBeforeShowingAnyProviderAction() {
        val evidence = archiveSelection()
        assertDeliveryRejected(evidence.copy(delivery = null), "Select the exact package and delivery destination.")
    }

    fun testContextualDeliveryRequiresACompatibleChannelForTheReviewedPackage() {
        val evidence = archiveSelection()
        assertDeliveryRejected(evidence.copy(deliveryChannel = null), "Select a compatible SDK channel.")
    }

    fun testContextualDeliveryRejectsARequestForADifferentPackage() {
        val evidence = archiveSelection()
        val previous = checkNotNull(evidence.delivery)
        val other = evidence.ref.copy(identity = "superseded-package-digest")
        assertDeliveryRejected(evidence.copy(delivery = previous.copy(outputs = listOf(other))))
    }

    fun testContextualDeliveryCannotSubmitAnotherTargetsPackage() {
        val evidence = archiveSelection()
        val request = checkNotNull(evidence.delivery)
        val other = request.target.copy(target = "main")
        assertDeliveryRejected(evidence.copy(delivery = request.copy(target = other)))
    }

    fun testContextualDeliveryRejectsAChannelOwnedByADifferentTarget() {
        val evidence = archiveSelection()
        val channel = checkNotNull(evidence.deliveryChannel)
        assertDeliveryRejected(
            evidence.copy(deliveryChannel = channel.copy(target = channel.target.copy(target = "main"))),
        )
    }

    fun testContextualDeliveryRejectsASubstitutedDestinationChannel() {
        val evidence = archiveSelection()
        val channel = checkNotNull(evidence.deliveryChannel)
        assertDeliveryRejected(evidence.copy(deliveryChannel = channel.copy(id = "alternate-export")))
    }

    fun testContextualDeliveryRejectsAnActionTheChannelDoesNotOffer() {
        val evidence = archiveSelection()
        val request = checkNotNull(evidence.delivery)
        assertDeliveryRejected(evidence.copy(delivery = request.copy(actionId = "retired-export")))
    }

    fun testContextualDeliveryRejectsChannelsThatNoLongerAcceptThePackageFormat() {
        val evidence = archiveSelection()
        val channel = checkNotNull(evidence.deliveryChannel)
        assertDeliveryRejected(evidence.copy(deliveryChannel = channel.copy(formats = setOf("sarga-plan-archive"))))
    }

    fun testContextualDeliveryRejectsTheExactFileWhenItHasLostItsVerifiedReceipt() {
        val evidence = archiveSelection()
        val archive = evidence.ref.copy(receiptId = null)
        val request = checkNotNull(evidence.delivery)
        assertDeliveryRejected(evidence.copy(ref = archive, delivery = request.copy(outputs = listOf(archive))))
    }

    fun testContextualPackageCannotDeliverUnreviewedAdditionalOutputs() {
        val exact = archiveSelection()
        val request = checkNotNull(exact.delivery)
        val unrelated =
            exact.ref.copy(
                uri =
                    request.target.workspace.root
                        .resolve("build/unrelated.jar"),
            )
        assertDeliveryRejected(exact.copy(delivery = request.copy(outputs = listOf(exact.ref, unrelated))))
    }

    fun testContextualPackageCannotBeSubmittedWithAnEmptyReview() {
        val exact = archiveSelection()
        assertDeliveryRejected(exact.copy(delivery = checkNotNull(exact.delivery).copy(outputs = emptyList())))
    }

    fun testDeliveryRejectsASelectionWhoseChannelIsNotRegisteredByTheSdk() {
        val evidence = archiveSelection()
        val original = checkNotNull(evidence.deliveryChannel)
        val missing = original.copy(id = "unregistered-archive-channel")
        val request = checkNotNull(evidence.delivery).copy(channelId = missing.id)
        val expected =
            interact {
                runCatching {
                    requests.query<DeliveryPlan>(
                        request,
                        SargaWorkflowServer::prepareDelivery,
                    )
                }.exceptionOrNull()
            }
        assertNotNull("The SDK does not recognize this channel.", expected)
        val problem =
            interact {
                runCatching {
                    project.service<IntellijDelivery>().contextual(
                        evidence.copy(delivery = request, deliveryChannel = missing),
                    )
                }.exceptionOrNull()
            }
        assertEquals(expected?.message, problem?.message)
    }

    private fun withStatusReceipts(
        receipts: List<DeliveryReceipt>,
        action: () -> Unit,
    ) {
        val properties = PropertiesComponent.getInstance(project)
        val original = properties.getValue("sarga.deliveryReceipts")
        properties.setValue("sarga.deliveryReceipts", wireJson.toJson(receipts))
        try {
            action()
        } finally {
            if (original == null) {
                properties.unsetValue("sarga.deliveryReceipts")
            } else {
                properties.setValue("sarga.deliveryReceipts", original)
            }
        }
    }

    private fun receiptForStatus(
        owner: TargetRef,
        id: String,
        status: String,
    ): DeliveryReceipt {
        val fixture = archiveSelection()
        val ref = fixture.ref.copy(target = owner)
        val original = checkNotNull(fixture.deliveryChannel)
        val destination = owner.workspace.root.resolve("local-export/$id/")
        val channel = original.copy(target = owner, destination = destination)
        val request = DeliveryRequest(owner, channel.id, listOf(ref), checkNotNull(fixture.delivery).actionId)
        val plan = DeliveryPlan(request, channel, "review-$id", emptyList())
        val result = NativeDeliveryReceipt(id, "approved-$id", "local-$id", destination)
        return DeliveryReceipt(plan, status, ref, emptyList(), emptyList(), result)
    }

    private fun archiveSelection(): IntellijEvidenceChoice {
        val root = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "smoke" }.ref
        val archive =
            interact {
                readSavedArtefacts(
                    requests,
                    target,
                    "jvm-class-archive",
                )
            }.first { it.isAvailable() }.ref
        val destination = target.workspace.root.resolve("local-export/")
        val channel =
            DeliveryChannel(
                id = "local-review",
                kind = "local",
                label = "Local archive export",
                target = target,
                capabilities = CapabilitySet(setOf("submit"), emptyMap(), target.graphFingerprint),
                formats = setOf(archive.format),
                destination = destination,
                actions = listOf("export"),
            )
        val request = DeliveryRequest(target, channel.id, listOf(archive), channel.actions.single())
        return IntellijEvidenceChoice(archive, null, null, null, null, null, null, null, request, channel)
    }

    private fun assertDeliveryRejected(
        evidence: IntellijEvidenceChoice,
        reason: String = "The saved package or delivery choice changed. Open the current Results action.",
    ) {
        val approval = TestDialogManager.setTestDialog { error("Unverified delivery requested approval: $it") }
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles += it }
        try {
            val result =
                interact { runCatching { project.service<IntellijDelivery>().contextual(evidence) }.exceptionOrNull() }
            assertEquals(reason, result?.message)
            assertEmpty(consoles)
        } finally {
            TestDialogManager.setTestDialog(approval)
        }
    }

    private fun addReviewChannels(
        root: Path,
        format: String = "sarga-plan-archive",
    ) {
        val manifest = root.resolve("sarga.run.json")
        val document = wireJson.fromJson(Files.readString(manifest), JsonObject::class.java)
        document.add(
            "deliveryChannels",
            JsonArray().apply {
                add(channel("local-review", "local", "local-export", format))
                add(channel("steam-review", "steam", null, format))
            },
        )
        Files.writeString(manifest, wireJson.toJson(document))
    }

    private fun channel(
        id: String,
        provider: String,
        destination: String?,
        format: String,
    ): JsonObject =
        JsonObject().apply {
            addProperty("id", id)
            addProperty("provider", provider)
            destination?.let { addProperty("destination", it) }
            add("formats", JsonArray().apply { add(format) })
        }
}
