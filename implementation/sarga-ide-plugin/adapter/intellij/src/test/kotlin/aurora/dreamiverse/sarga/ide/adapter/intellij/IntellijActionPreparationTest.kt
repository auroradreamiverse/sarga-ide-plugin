package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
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
                assertNull(
                    interact(120_000) { IntellijActionPreparation(requests).prepare(selection, invocation) { true } },
                )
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

    fun testDependencyResolutionRequiresASelectedTargetBeforeReview() =
        withStudio { studio ->
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, offered) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            val issue = rejectPreparation(selection, offered.copy(candidate = null))
            assertEquals("Select the target that needs Gradle preparation.", issue)
        }

    fun testPreparationRefusesAnOutdatedChoiceWithoutItsReviewedFingerprint() =
        withStudio { studio ->
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, offered) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            val stale = offered.copy(candidate = checkNotNull(offered.candidate).copy(preparationFingerprint = null))
            assertEquals("Select a current Gradle preparation choice.", rejectPreparation(selection, stale))
        }

    fun testSourceSelectionChangedBeforeReviewLeavesTheWorkspaceUnprepared() =
        withStudio { studio ->
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, offered) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            val issue = rejectPreparation(selection, offered) { false }
            assertEquals("The Sarga selection changed. Open the menu again.", issue)
            assertFalse(Files.exists(Path.of(studio.workspace.root).resolve(".gradle")))
        }

    fun testSelectionChangeDuringApprovalCancelsGradlePreparationBeforeDispatch() =
        withStudio { studio ->
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, offered) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            var current = true
            val issue =
                respondToReview { review ->
                    assertTrue(review.startsWith("Resolve Gradle dependencies?"))
                    current = false
                    Messages.YES
                }.use {
                    interact {
                        runCatching {
                            IntellijActionPreparation(
                                requests,
                            ).prepare(selection, offered) { current }
                        }.exceptionOrNull()
                    }
                }
            assertEquals("The Sarga selection changed. Open the menu again.", issue?.message)
            assertFalse(Files.exists(Path.of(studio.workspace.root).resolve(".gradle")))
            assertEquals(studio, interact { requests.read { it.currentProject(studio.workspace) } })
        }

    fun testDeclinedSourceWorkflowReviewShowsItsExactActionAndAuthoredRange() =
        withStudio { studio ->
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, resolve) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            val authored = Path.of(owner.workspace.root).resolve("src/main/sarga/example/Main.sarga").toUri()
            val source = SourceSpan(authored, 3, Range(12, 24))
            val action = resolve.action.copy(id = "source.build-run-entry", label = "Build and Run Entry")
            val offered = resolve.copy(scope = resolve.scope.copy(source = source), action = action)
            var seen = false
            respondToReview { prompt ->
                assertEquals(
                    listOf(
                        "Prepare Gradle for Build and Run Entry?",
                        Path.of(owner.workspace.root).toString(),
                        "${owner.module} · main",
                        "$authored · 12–24",
                    ),
                    prompt.lines(),
                )
                seen = true
                Messages.NO
            }.use {
                assertNull(interact { IntellijActionPreparation(requests).prepare(selection, offered) { true } })
            }
            assertTrue(seen)
            assertFalse(Files.exists(Path.of(studio.workspace.root).resolve(".gradle")))
        }

    fun testSelectingAlreadyResolvedDependenciesShowsTheCurrentTargetWithoutReviewingAgain() =
        withStudio { studio ->
            val root = Path.of(studio.workspace.root)
            val snapshot = importedProject(root, "preview studio")
            val owner = snapshot.targets.single { it.ref.target == "main" }.ref
            val (selection, resolve) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            assertFalse(checkNotNull(resolve.candidate).requiresGradlePreparation)
            val messages = mutableListOf<String>()
            respondToReview { prompt ->
                messages.add(prompt)
                Messages.OK
            }.use {
                assertNull(interact { IntellijActionPreparation(requests).prepare(selection, resolve) { true } })
            }
            assertEquals(listOf("Gradle dependencies are current for ${owner.module} · main."), messages)
            assertEquals(
                snapshot.workspace,
                interact { requests.read { it.currentProject(snapshot.workspace) } }.workspace,
            )
        }

    fun testADifferentPreparationFingerprintCannotBeAppliedToTheCurrentSdkTarget() =
        withStudio { studio ->
            val root = Path.of(studio.workspace.root)
            val owner = studio.targets.single { it.ref.target == "main" }.ref
            val (selection, resolve) = interact { offered(owner, RESOLVE_DEPENDENCIES_ACTION) }
            val changed =
                resolve.copy(
                    candidate = checkNotNull(resolve.candidate).copy(preparationFingerprint = "superseded-graph"),
                )
            val issue =
                respondToReview { Messages.YES }.use {
                    interact(25_000) {
                        runCatching {
                            IntellijActionPreparation(
                                requests,
                            ).prepare(selection, changed) { true }
                        }.exceptionOrNull()
                    }
                }
            assertNotNull(issue)
            assertTrue(
                issue?.message.orEmpty().contains("actions.") || issue?.message.orEmpty().contains("preparation"),
            )
            assertFalse(Files.exists(root.resolve(".gradle")))
        }

    private fun rejectPreparation(
        selection: IntellijActionSelection,
        offered: IntellijContextualInvocation,
        stillCurrent: () -> Boolean = { true },
    ): String? =
        respondToReview { error("Unavailable preparation unexpectedly asked for approval: $it") }.use {
            interact {
                runCatching {
                    IntellijActionPreparation(requests).prepare(selection, offered, stillCurrent)
                }.exceptionOrNull()?.message
            }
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
