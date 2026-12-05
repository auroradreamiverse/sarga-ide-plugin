package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ComparisonView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeObservation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.execution.impl.ConsoleViewImpl
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.components.service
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
import java.nio.file.StandardOpenOption.APPEND

internal class IntellijSavedRunTest : IntellijSdkPlatformTestCase() {
    fun testSavedLotusRunUsesTheReviewedArchiveAndReportsTheNativeOutput() {
        val source = environmentPath("SARGA_LSP_LOTUS_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-lotus-run-").toRealPath()
        try {
            copyFixtureInputs(source, scratch)
            for (name in listOf(".gradle", ".sarga", ".sarga-local", "build")) {
                scratch
                    .resolve("lotus-ring")
                    .resolve(name)
                    .toFile()
                    .deleteRecursively()
            }
            registerDirectRun(scratch.resolve("lotus-ring/build.gradle.kts"))
            val snapshot = importedProject(scratch, "direct-ring")
            val target =
                snapshot.targets
                    .single { it.ref.module == ":lotus-ring" && it.ref.target == "direct-ring" }
                    .ref
            project.service<IntellijAdapter>().projectChanged(
                ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
            )
            UIUtil.dispatchAllInvocationEvents()
            val folder = checkNotNull(VfsUtil.findFile(scratch, true))
            verifySavedLaunch(folder, target)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun registerDirectRun(script: Path) {
        Files.writeString(
            script,
            """

            sarga {
                targets.register("direct-ring") {
                    kind.set(TargetKind.MODEL)
                    providerClass.set("artwork.lotus.assembly.LotusRingModel")
                    useLotusSources()
                }
            }
            """.trimIndent(),
            APPEND,
        )
    }

    private fun verifySavedLaunch(
        file: VirtualFile,
        target: TargetRef,
    ) {
        val consoles = mutableListOf<RunContentDescriptor>()
        captureRunConsoles { consoles.add(it) }
        val run = project.service<IntellijRunDebugViews>()
        select("Sarga Build Action") { labels ->
            checkNotNull(labels.singleOrNull { it.startsWith("plan-archive ·") }) { "Build actions offered: $labels" }
        }
        withReview(Messages.YES, { assertTrue(it.contains("plan-archive")) }) {
            interact(120_000) { run.build(file) }
        }
        val archive =
            interact {
                readSavedArtefacts(
                    requests,
                    target,
                    "sarga-plan-archive",
                )
            }.single { it.isAvailable() }.ref
        val before = outputs(target)
        reviewSavedLaunch(run, file, archive, Messages.NO)
        assertEquals(before, outputs(target))
        assertEquals(1, consoles.size)

        reviewSavedLaunch(run, file, archive, Messages.YES)
        val produced = outputs(target) - before
        assertTrue(produced.isNotEmpty())
        val receipt = produced.single()
        assertTrue(Files.exists(Path.of(receipt.uri)))
        assertEquals(listOf("Build direct-ring", "Run saved direct-ring"), consoles.map { it.displayName })
        val console = consoles.last().executionConsole as ConsoleViewImpl
        console.flushDeferredText()
        val text =
            console.editor
                ?.document
                ?.text
                .orEmpty()
        assertTrue(text.contains("process"))
        assertTrue(text.contains("local-desktop"))

        select(
            "Sarga Runtime Role",
        ) { labels -> labels.single { it.contains("local-desktop") && it.contains("process") } }
        withReview(Messages.NO, { assertTrue(it.startsWith("Rerun ${archive.identity} on ")) }) {
            interact { run.rerun() }
        }
        assertEquals(before + produced, outputs(target))
        assertEquals(2, consoles.size)
        verifyRuntimeCapture(run, file, target)
    }

    private fun verifyRuntimeCapture(
        run: IntellijRunDebugViews,
        file: VirtualFile,
        target: TargetRef,
    ) {
        val windows = ToolWindowManager.getInstance(project)
        val prior = windows.getToolWindow("Sarga")
        val window = prior ?: windows.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            val before = traces(target)
            captureTrace(run, file, Messages.NO)
            assertEquals(before, traces(target))
            var originalRole = ""
            captureTrace(run, file, Messages.YES) { labels -> labels.single().also { originalRole = it } }
            val trace = (traces(target) - before).single()
            val observation =
                wireJson.fromJson(
                    textOf(window, "Sarga runtime observation"),
                    RuntimeObservation::class.java,
                )
            assertEquals("recorded", observation.mode)
            verifyReopenedTrace(target, trace, window)
            compareWithRerun(run, file, target, originalRole, trace, window)
        } finally {
            if (prior == null) windows.unregisterToolWindow("Sarga")
        }
    }

    private fun captureTrace(
        run: IntellijRunDebugViews,
        file: VirtualFile,
        answer: Int,
        role: (List<String>) -> String = { labels ->
            labels.single {
                it.contains("local-desktop") &&
                    it.contains("process")
            }
        },
    ) {
        select("Sarga Runtime Role", selectLabel = role)
        withReview(answer, { message ->
            assertTrue(message.startsWith("Save trace for "))
            assertTrue(message.contains("checkpoint"))
        }) {
            interact { run.inspect(file, capture = true) }
        }
    }

    private fun compareWithRerun(
        run: IntellijRunDebugViews,
        file: VirtualFile,
        target: TargetRef,
        originalRole: String,
        original: ArtefactRef,
        window: ToolWindow,
    ) {
        val before = traces(target)
        select("Sarga Runtime Role") { labels -> labels.single { it == originalRole } }
        withReview(Messages.YES, { assertTrue(it.startsWith("Rerun ")) }) {
            interact(120_000) { run.rerun() }
        }
        var newRole = ""
        captureTrace(run, file, Messages.YES) { labels -> labels.single { it != originalRole }.also { newRole = it } }
        val newer = (traces(target) - before).single()

        select("Sarga Runtime Role") { labels -> labels.single { it == newRole } }
        select("Sarga Runtime Inspection") { labels -> labels.single { it == "Compare recent captures" } }
        select("First Runtime Capture") { labels -> labels.single { it.endsWith(original.receiptId.orEmpty()) } }
        select("Second Runtime Capture") { labels -> labels.single { it.endsWith(newer.receiptId.orEmpty()) } }
        interact { run.inspect(file, capture = false) }

        val comparison = wireJson.fromJson(textOf(window, "Sarga runtime comparison"), ComparisonView::class.java)
        assertEquals(original, comparison.before)
        assertEquals(newer, comparison.after)
        assertEquals("${original.identity} → ${newer.identity}", comparison.differences["content"])
        assertTrue(comparison.differences.keys.none { it in setOf("target", "role", "destination") })
        assertTrue(comparison.diagnostics.none { it.severity == "error" })
    }

    private fun verifyReopenedTrace(
        target: TargetRef,
        trace: ArtefactRef,
        window: ToolWindow,
    ) {
        select("Sarga Runtime Inspection") { labels -> labels.single() }
        select("Saved Sarga Runtime Receipt") { labels -> labels.single { it.endsWith(trace.receiptId.orEmpty()) } }
        val reopened = IntellijRuntimeInspection(requests, project.service())
        interact { reopened.show(null, target, capture = false) }
        val sdk = interact { requests.query<ArtefactView>(trace, SargaWorkflowServer::artefact) }
        assertEquals(trace, sdk.ref)
        assertEquals(sdk.representation ?: wireJson.toJson(sdk), textOf(window, "Sarga runtime evidence"))
    }

    private fun traces(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target, "sarga-runtime-trace") }
            .filter { it.isAvailable() && it.ref.receiptId != null }
            .map { it.ref }
            .toSet()

    private fun textOf(
        window: ToolWindow,
        title: String,
    ): String {
        val content = checkNotNull(window.contentManager.selectedContent)
        assertEquals(title, content.displayName)
        val view = checkNotNull(UIUtil.findComponentOfType(content.component, JBTextArea::class.java))
        assertFalse(view.isEditable)
        return view.text
    }

    private fun reviewSavedLaunch(
        run: IntellijRunDebugViews,
        file: VirtualFile,
        archive: ArtefactRef,
        answer: Int,
    ) {
        val launch = checkNotNull(archive.launch)
        select("Exact Saved Build") { labels -> labels.single { it.endsWith(archive.uri.toString()) } }
        select("Sarga Run Destination") { labels -> labels.single { it.startsWith("local-desktop ·") } }
        withReview(answer, { message ->
            assertTrue(message.startsWith("Run this Sarga selection?"))
            assertTrue(
                message.lines().containsAll(
                    listOf(archive.identity, "local-desktop", launch.roles.single(), launch.entries.single()),
                ),
            )
        }) {
            interact(120_000) { run.launchSaved(file) }
        }
    }

    private fun outputs(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target, "sarga-run-output") }
            .filter { it.isAvailable() }
            .map { it.ref }
            .toSet()

    private fun withReview(
        answer: Int,
        verify: (String) -> Unit,
        perform: () -> Unit,
    ) {
        var asked = false
        val previous =
            TestDialogManager.setTestDialog { message ->
                verify(message)
                asked = true
                answer
            }
        try {
            perform()
            assertTrue("IntelliJ displayed the SDK selection for approval.", asked)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }
}
