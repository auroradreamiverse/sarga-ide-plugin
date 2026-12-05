package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryChannel
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijDeliveryReviewTest : IntellijSdkPlatformTestCase() {
    fun testChannelPickerShowsTheExactFormatsAndDecliningLeavesTheExportEmpty() {
        val source = environmentPath("SARGA_INTELLIJ_COURSE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-delivery-").toRealPath()
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            copyInputs(source, scratch)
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

            select("Distribution Channel", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertTrue(labels.any { it.startsWith(steam.label + " ·") })
                labels.single {
                    it.startsWith(local.label + " ·") && it.contains(local.destination?.toString() ?: local.kind) &&
                        it.contains("sarga-plan-archive")
                }
            }
            interact { delivery.open(file) }
            assertNull(window.contentManager.selectedContent)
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

    private fun copyInputs(
        source: Path,
        destination: Path,
    ) {
        Files.list(source).use { entries ->
            val generated = setOf(".gradle", ".sarga", ".sarga-local", "build")
            entries
                .filter { it.fileName.toString() !in generated }
                .forEach { input -> input.toFile().copyRecursively(destination.resolve(input.fileName).toFile()) }
        }
    }

    private fun addReviewChannels(root: Path) {
        val manifest = root.resolve("sarga.run.json")
        val document = wireJson.fromJson(Files.readString(manifest), JsonObject::class.java)
        document.add(
            "deliveryChannels",
            JsonArray().apply {
                add(channel("local-review", "local", "local-export"))
                add(channel("steam-review", "steam", null))
            },
        )
        Files.writeString(manifest, wireJson.toJson(document))
    }

    private fun channel(
        id: String,
        provider: String,
        destination: String?,
    ): JsonObject =
        JsonObject().apply {
            addProperty("id", id)
            addProperty("provider", provider)
            destination?.let { addProperty("destination", it) }
            add("formats", JsonArray().apply { add("sarga-plan-archive") })
        }
}
