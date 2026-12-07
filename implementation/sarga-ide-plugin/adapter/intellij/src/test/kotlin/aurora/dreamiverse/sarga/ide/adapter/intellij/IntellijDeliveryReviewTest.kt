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

        reviewArchive(file, channel, archive, Messages.YES)
        val delivered =
            Files.walk(export).use { files ->
                files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.toList().single()
            }
        assertEquals(-1L, Files.mismatch(Path.of(archive.uri), delivered))
        val receipt = deliveryText(consoles.last())
        val refreshed = refreshDistanceTest(root)
        assertTrue(refreshed.workspace.revision > target.workspace.revision)
        select("Retained Sarga Delivery") { labels ->
            labels.single { it.startsWith(channel.label + " ·") }
        }
        interact { project.service<IntellijDelivery>().status(file) }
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
        file: VirtualFile,
        channel: DeliveryChannel,
        archive: ArtefactRef,
        answer: Int,
    ) {
        select("Distribution Channel") { labels -> labels.single { it.startsWith(channel.label + " ·") } }
        select("Select Delivery Outputs") { labels -> labels.single { it.contains(checkNotNull(archive.receiptId)) } }
        val previous =
            TestDialogManager.setTestDialog { message ->
                assertTrue(message.startsWith("Submit reviewed outputs?"))
                assertTrue(message.contains(archive.identity))
                assertTrue(message.contains(checkNotNull(archive.receiptId)))
                assertTrue(message.contains(checkNotNull(channel.destination).toString()))
                answer
            }
        try {
            interact { project.service<IntellijDelivery>().open(file) }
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

    fun testChannelPickerShowsTheExactFormatsAndDecliningLeavesTheExportEmpty() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-delivery-").toRealPath()
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            copyFixtureInputs(source, scratch)
            val export = Files.createDirectory(scratch.resolve("local-export"))
            addReviewChannels(scratch)
            val snapshot = importedProject(scratch, "course")
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val file = checkNotNull(VfsUtil.findFile(scratch, true))
            project.service<IntellijAdapter>().projectChanged(
                ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
            )
            UIUtil.dispatchAllInvocationEvents()
            val channels = interact { requests.query<List<DeliveryChannel>>(target, SargaWorkflowServer::channels) }
            val local = channels.single { it.id == "local-review" }
            val steam = channels.single { it.id == "steam-review" }
            val delivery = project.service<IntellijDelivery>()

            val contentsBefore = window.contentManager.contents.toList()
            val activeBefore = window.contentManager.selectedContent
            select("Distribution Channel", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.any { it.startsWith(steam.label + " ·") })
                labels.single {
                    it.startsWith(local.label + " ·") && it.contains(local.destination?.toString() ?: local.kind) &&
                        it.contains("sarga-plan-archive")
                }
            }
            interact { delivery.open(file) }
            assertEquals(contentsBefore, window.contentManager.contents.toList())
            assertSame(activeBefore, window.contentManager.selectedContent)
            Files.list(export).use { assertEquals(0L, it.count()) }

            val unavailable = steam.prerequisites.filter { it.severity == "error" }
            if (unavailable.isNotEmpty()) {
                select("Distribution Channel") { labels ->
                    labels.single { it.startsWith(steam.label + " ·") && it.contains(unavailable.first().message) }
                }
                interact { delivery.open(file) }
                val panel = checkNotNull(window.contentManager.selectedContent)
                assertEquals(steam.label, panel.displayName)
                val evidence = checkNotNull(UIUtil.findComponentOfType(panel.component, JBTextArea::class.java))
                assertFalse(evidence.isEditable)
                assertTrue(evidence.text.contains(unavailable.first().message))
            }

            assertNoRetainedReceipt(delivery, file)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
            scratch.toFile().deleteRecursively()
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

    fun testStatusUsesTheExactCurrentTargetAcrossWorkspaceRefreshes() =
        withRetainedStatus { target, file ->
            val previous =
                target.copy(
                    workspace = target.workspace.copy(revision = target.workspace.revision - 1),
                    graphFingerprint = "earlier-course-graph",
                )
            val saved = receiptForStatus(previous, "first-local-export", "published")
            val recent = receiptForStatus(target, "new-local-export", "accepted")
            withStatusReceipts(listOf(saved, recent)) {
                select("Retained Sarga Delivery", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(2, labels.size)
                    assertTrue(labels[0].contains("accepted") && labels[0].endsWith("new-local-export"))
                    assertTrue(labels[1].contains("published") && labels[1].endsWith("first-local-export"))
                    labels[0]
                }
                interact { project.service<IntellijDelivery>().status(file) }
            }
        }

    fun testStatusNeverOffersExecutionOrDeliveryHistoryFromAnUnrelatedScope() =
        withRetainedStatus { target, file ->
            val different =
                listOf(
                    target.copy(workspace = target.workspace.copy(root = URI("file:///another-course/"))),
                    target.copy(module = ":course-tools"),
                    target.copy(target = "dedicated-server"),
                    target.copy(sdk = "older-sdk-launcher"),
                    target.copy(dialect = SourceDialect.JAVA),
                    target.copy(moduleRoot = URI("file:///elsewhere/")),
                )
            val invalid =
                different.mapIndexed {
                    index,
                    owner,
                    ->
                    receiptForStatus(owner, "foreign-$index", "published")
                }
            withStatusReceipts(invalid) {
                assertNoRetainedReceipt(project.service(), file)
            }
        }

    fun testStatusCancellationDoesNotQueryOrOverwriteTheSelectedLocalJournalEntry() =
        withRetainedStatus { target, file ->
            val retained = receiptForStatus(target, "course-local", "accepted")
            val foreign = receiptForStatus(target.copy(target = "server"), "server-only", "accepted")
            val saved = listOf(foreign, retained)
            withStatusReceipts(saved) {
                val before = PropertiesComponent.getInstance(project).getValue("sarga.deliveryReceipts")
                select("Retained Sarga Delivery", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    labels.single { it.contains("accepted") && it.endsWith("course-local") }
                }
                val consoles = mutableListOf<RunContentDescriptor>()
                captureRunConsoles { consoles += it }
                interact { project.service<IntellijDelivery>().status(file) }
                assertEmpty(consoles)
                assertEquals(before, PropertiesComponent.getInstance(project).getValue("sarga.deliveryReceipts"))
            }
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

    fun testSelectedLocalChannelWithoutARetainedPackageCannotReachSubmit() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-empty-delivery-").toRealPath()
        val notices = mutableListOf<String>()
        val previous =
            TestDialogManager.setTestDialog { message ->
                notices.add(message)
                Messages.OK
            }
        try {
            copyFixtureInputs(source, scratch)
            val export = Files.createDirectory(scratch.resolve("local-export"))
            addReviewChannels(scratch)
            val snapshot = interact { requests.read { it.openProject(OpenProject(scratch.toUri())) } }
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val file = checkNotNull(VfsUtil.findFile(scratch, true))
            project.service<IntellijAdapter>().projectChanged(
                ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
            )
            UIUtil.dispatchAllInvocationEvents()
            val channel =
                interact { requests.query<List<DeliveryChannel>>(target, SargaWorkflowServer::channels) }
                    .single { it.id == "local-review" }
            assertEquals(listOf("export"), channel.actions)
            select("Distribution Channel") { labels -> labels.single { it.startsWith(channel.label + " ·") } }
            interact { project.service<IntellijDelivery>().open(file) }
            assertEquals(listOf("Sarga returned no eligible selections."), notices)
            Files.list(export).use { assertEquals(0L, it.count()) }
        } finally {
            TestDialogManager.setTestDialog(previous)
            scratch.toFile().deleteRecursively()
        }
    }

    fun testRetainedDeliveryWithoutProviderIdKeepsTheChannelAndStatusVisibleForReview() =
        withRetainedStatus { target, file ->
            val old = receiptForStatus(target, "export-without-provider", "published").copy(native = null)
            withStatusReceipts(listOf(old)) {
                select("Retained Sarga Delivery", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(listOf("${old.plan.channel.label} · published"), labels)
                    labels.single()
                }
                interact { project.service<IntellijDelivery>().status(file) }
            }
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

    private fun withRetainedStatus(use: (TargetRef, VirtualFile) -> Unit) {
        val evidence = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE")
        val archived =
            decode<ProjectSnapshot>(
                JsonParser
                    .parseString(
                        Files.readString(evidence.resolve("current/course-project.json")),
                    ).asJsonObject
                    .get("value"),
            )
        val snapshot = interact { requests.read { it.openProject(OpenProject(archived.workspace.root)) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val file = checkNotNull(VfsUtil.findFile(Path.of(snapshot.workspace.root), true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        use(target, file)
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

    private fun assertNoRetainedReceipt(
        delivery: IntellijDelivery,
        file: VirtualFile,
    ) {
        var advised = false
        val dialogs =
            TestDialogManager.setTestDialog { message ->
                assertEquals("Sarga returned no eligible selections.", message)
                advised = true
                Messages.OK
            }
        try {
            interact { delivery.status(file) }
            assertTrue(advised)
        } finally {
            TestDialogManager.setTestDialog(dialogs)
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
