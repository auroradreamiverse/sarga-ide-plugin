package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijActionPreparationTest : IntellijSdkPlatformTestCase() {
    fun testDeclinedPreparationLeavesTheClickedTargetAndBuildUntouched() =
        withStudio { studio ->
            val target = studio.targets.single { it.ref.target == "main" }.ref
            val menu = project.service<IntellijMenuContext>()
            val node = IntellijInventoryNode("main", studio, target.module, target)
            val anchor = IntellijActionAnchor(null, node, target.workspace)
            val (selection, invocation) = interact { offered(target, RESOLVE_DEPENDENCIES_ACTION) }
            assertEquals(selection, interact { anchor.request(requests) })
            assertEquals(ProjectClientApi.preparationFingerprint(target), invocation.candidate?.preparationFingerprint)
            var reviews = 0
            respondToReview {
                assertTrue(it.contains("Resolve Gradle dependencies?"))
                assertTrue(it.contains(Path.of(target.workspace.root).toString()))
                assertTrue(it.contains("${target.module} · main"))
                reviews++
                Messages.NO
            }.use {
                interact { menu.invoke(anchor, RESOLVE_DEPENDENCIES_ACTION) }
            }
            assertEquals(1, reviews)
            assertEquals(studio, interact { requests.read { it.currentProject(studio.workspace) } })
            assertFalse(Files.exists(Path.of(studio.workspace.root).resolve(".gradle")))
        }

    fun testReviewedSdkBuildKeepsTheClickedTargetWithoutTriggeringGradle() =
        withStudio { studio ->
            val root = Path.of(studio.workspace.root)
            val target = studio.targets.single { it.ref.target == "main" }.ref
            val other = studio.targets.single { it.ref.target == "smoke" }.ref
            interact { requests.read { it.selectTarget(other) } }
            val (selection, invocation) = interact { offered(target, "build.target") }
            val candidate = checkNotNull(invocation.candidate)
            assertFalse(candidate.requiresGradlePreparation)
            assertEquals(target, candidate.target)
            val ready =
                respondToReview {
                    error("A current SDK build should reach review without Gradle preparation: $it")
                }.use {
                    interact { IntellijActionPreparation(requests).prepare(selection, invocation) { true } }
                }
            assertEquals(invocation, ready)
            assertEquals(
                other.target,
                interact { requests.read { it.currentProject(studio.workspace) } }.active?.target,
            )
            assertFalse(Files.exists(root.resolve(".gradle")))
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }

    fun testApprovedResolutionPreparesTheClickedTargetWithoutBuildingIt() =
        withStudio { studio ->
            val root = Path.of(studio.workspace.root)
            val target = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, invocation) = interact { offered(target, RESOLVE_DEPENDENCIES_ACTION) }
            val candidate = checkNotNull(invocation.candidate)
            assertTrue(candidate.requiresGradlePreparation)
            val reviews = mutableListOf<String>()
            respondToReview { message ->
                reviews += message
                Messages.YES
            }.use {
                assertNull(interact(120_000) { IntellijActionPreparation(requests).prepare(selection, invocation) { true } })
            }
            assertTrue(reviews.first().startsWith("Resolve Gradle dependencies?"))
            assertTrue(reviews.first().contains("${target.module} · main"))
            val current = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            val refreshed = current.targets.single { it.ref.target == "main" }.ref
            assertEquals(target.module, refreshed.module)
            assertEquals(target.workspace.id, refreshed.workspace.id)
            assertTrue(refreshed.workspace.revision > studio.workspace.revision)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }

    fun testPreparationReportsAnExactPublishedTargetMissingFromGradle() =
        withStudio { studio ->
            val original = Path.of(studio.workspace.root)
            val root = Files.createDirectory(original.resolveSibling("studio-with-declared-target"))
            copyFixtureInputs(original, root)
            val declaration = root.resolve("sarga.project.json")
            val manifest = JsonParser.parseString(Files.readString(declaration)).asJsonObject
            val targets = manifest.getAsJsonArray("targets")
            val main = targets.single { it.asJsonObject.get("id").asString == ":main" }.asJsonObject
            targets.add(main.deepCopy().apply { addProperty("id", ":sdk-only") })
            Files.writeString(declaration, wireJson.toJson(manifest))
            val opened = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            val target = opened.targets.single { it.ref.target == "sdk-only" }.ref
            val anchor =
                IntellijActionAnchor(
                    null,
                    IntellijInventoryNode("sdk-only", opened, target.module, target),
                    target.workspace,
                )
            val menu = project.service<IntellijMenuContext>()
            val failed =
                respondToReview {
                    assertTrue(it.contains("${target.module} · sdk-only"))
                    Messages.YES
                }.use {
                    interact(120_000) { runCatching { menu.invoke(anchor, RESOLVE_DEPENDENCIES_ACTION) } }
                }
            assertEquals(
                "project.prepared-target: Gradle did not prepare :sdk-only.",
                failed.exceptionOrNull()?.message,
            )
            assertFalse(Files.exists(root.resolve("build/sarga/targets/sdk-only")))
        }

    private suspend fun offered(
        target: TargetRef,
        id: String,
    ): Pair<IntellijActionSelection, IntellijContextualInvocation> {
        val selection = IntellijActionSelection(IntellijActionSubject(target = target), target.workspace)
        val context = requests.actionContext(selection)
        val action = context.actions.single { it.id == id }
        val candidate = action.candidates.single { it.target == target }
        return selection to IntellijContextualInvocation(context.scope, action, candidate)
    }

    private fun respondToReview(answer: (String) -> Int): AutoCloseable {
        val previous = TestDialogManager.setTestDialog(answer)
        return AutoCloseable { TestDialogManager.setTestDialog(previous) }
    }

    private fun withStudio(verify: (ProjectSnapshot) -> Unit) {
        environmentPath("SARGA_SDK_EXECUTABLE")
        environmentPath("SARGA_HOME")
        val scratch = Files.createTempDirectory("sarga-intellij-prepare-action-").toRealPath()
        try {
            verify(interact { seedPreviewStudio(requests, scratch) })
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
