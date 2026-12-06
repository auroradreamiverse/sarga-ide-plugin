package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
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
