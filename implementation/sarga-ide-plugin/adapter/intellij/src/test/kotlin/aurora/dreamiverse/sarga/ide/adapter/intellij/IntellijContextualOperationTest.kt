package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND

internal class IntellijContextualOperationTest : IntellijSdkPlatformTestCase() {
    fun testOperationContextCancelsTheExactLiveGradleBuild() {
        val source = environmentPath("SARGA_LSP_DISTANCE_PROJECT")
        val scratch = Files.createTempDirectory("sarga-intellij-operation-cancel-").toRealPath()
        try {
            copyFixtureInputs(source, scratch)
            Files.writeString(
                scratch.resolve("build.gradle.kts"),
                "\n" +
                    """

                    tasks.register("waitForSargaCancellation") {
                        doLast { Thread.sleep(90_000) }
                    }
                    """.trimIndent() + "\n",
                APPEND,
            )
            val studio = importedProject(scratch, "smoke")
            val target = studio.targets.single { it.ref.target == "smoke" }.ref
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    assertTrue(detail.contains(":waitForSargaCancellation"))
                    Messages.YES
                }
            val selected =
                try {
                    checkNotNull(
                        interact {
                            IntellijRunSelection(
                                requests,
                            ).buildRequest(target, null, ":waitForSargaCancellation")
                        },
                    )
                } finally {
                    TestDialogManager.setTestDialog(previous)
                }
            val progress = IntellijExecutionProgress(project, requests)
            val build =
                requests.launchOperation {
                    progress.run<BuildOutput>(
                        "Cancellable Gradle build",
                        target,
                        selected,
                        {},
                        SargaWorkflowServer::build,
                    )
                }
            try {
                val active =
                    interact {
                        withTimeout(20_000) {
                            while (progress.active(target).isEmpty()) delay(50)
                            progress.active(target).single()
                        }
                    }
                val node =
                    IntellijInventoryNode(
                        active.title,
                        studio,
                        target.module,
                        target,
                        IntellijInventorySection.RUNS,
                        IntellijInventoryEntry(
                            active.title,
                            active.id,
                            IntellijInventorySelection.Operation(active.id),
                        ),
                    )
                val anchor = IntellijActionAnchor(null, node, target.workspace)
                val offered = interact { requests.actionContext(checkNotNull(anchor.request(requests))) }
                val cancel =
                    offered.actions
                        .single { it.id == "operation.cancel" }
                        .candidates
                        .single()
                assertEquals(active.id, cancel.workflow?.active?.id)
                assertEquals(target.workspace, cancel.workflow?.active?.workspace)
                interact { project.service<IntellijMenuContext>().invoke(anchor, "operation.cancel") }
                val result = interact { runCatching { build.await() } }
                assertTrue(result.exceptionOrNull() is CancellationException)
                assertTrue(progress.active(target).isEmpty())
            } finally {
                interact { build.cancelAndJoin() }
            }
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
