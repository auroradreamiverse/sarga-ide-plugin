package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijBuildInputsReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijBuildChoices(requests)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val desktop =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            listOf("unreal.game.archive"),
        )
    private val first = receipt("project", "unreal.project")
    private val second = receipt("beacon", "unreal.content")
    private val native =
        NativeBuildAction("unreal", "5.8.4", "client", "tool-r9", listOf(":course-play"), listOf("project", "mesh"))
    private val build =
        BuildAction(
            "package-course",
            "development",
            listOf("client", "server"),
            "macos",
            "arm64",
            "local",
            "unreal",
            "inputs-r9",
            listOf("materialize", "cook"),
            emptyList(),
            "native-r9",
            native,
        )
    private val problem =
        Diagnostic("BUILD_INPUT_REQUIRED", "error", "Publish the required project receipt.", null, null, null)

    fun testNativeBuildReviewPinsEverySelectedInputRoleDestinationAndSdkRevision() {
        inventory(
            listOf(
                row(first),
                row(second),
                row(first.copy(receiptId = null, identity = "unretained")),
                row(first.copy(identity = "stale"), "stale"),
            ),
        )
        chooseReceipts()
        val picked =
            withReview({ note ->
                assertTrue(note.contains("Destination · desktop-packaged"))
                assertTrue(note.contains("Role · server · unreal"))
                assertTrue(note.contains("project · project · digest-project"))
                assertTrue(note.contains("mesh · beacon · digest-beacon"))
                assertTrue(note.contains("5.8.4 · tool-r9"))
                Messages.YES
            }) { interact { controls.review(target, build, desktop.id, "server") } }
        val selection = checkNotNull(picked)
        assertEquals(mapOf("project" to first, "mesh" to second), selection.inputReceipts)
        assertEquals("server", selection.role)
        assertEquals(desktop.id, selection.destinationId)
        assertEquals(build, selection.declaredAction)
        assertEquals(selection.approvalFingerprint, selection.grant.selectionFingerprint)
    }

    fun testCancellingEitherRequiredSdkInputPickerNeverReviewsPartialInputs() {
        inventory(listOf(row(first), row(second)))
        select("Sarga Build Input · project", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
        withReview({ note -> error("Partial input selection reached approval: $note") }) {
            assertNull(interact { controls.review(target, build, desktop.id) })
        }
        inventory(listOf(row(first), row(second)))
        select("Sarga Build Input · project") { labels -> labels.first() }
        select("Sarga Build Input · mesh", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
        withReview({ note -> error("Partial input selection reached approval: $note") }) {
            assertNull(interact { controls.review(target, build, desktop.id) })
        }
    }

    fun testAbsentArchivedAndUnretainedInputsAllRequireTheProducingStage() {
        val variants = listOf(emptyList(), listOf(row(first, "stale")), listOf(row(second.copy(receiptId = null))))
        for (offered in variants) {
            inventory(offered)
            val note =
                interact { runCatching { controls.review(target, build, desktop.id) }.exceptionOrNull()?.message }
            assertEquals("Run the producing stage to publish the required SDK input receipts.", note)
        }
    }

    fun testInvalidSelectedRoleAndSdkPrerequisitesStopBeforeReadingAnySavedInputs() {
        val cases =
            listOf(
                build.copy(prerequisites = listOf(problem)) to problem.message,
                build.copy(prerequisites = listOf(problem, problem.copy(message = "Prepare the Course SDK first."))) to
                    "${problem.message}\nPrepare the Course SDK first.",
                build to "The selected build role is no longer available.",
            )
        for ((reported, message) in cases) {
            val result =
                interact {
                    runCatching {
                        controls.review(
                            target,
                            reported,
                            desktop.id,
                            "retired-role",
                        )
                    }.exceptionOrNull()?.message
                }
            assertEquals(message, result)
        }
    }

    fun testConfiguredDestinationUsesOnlyTheMatchingAdvertisedBuildAction() {
        val narrower = build.copy(native = native.copy(inputIds = emptyList()))
        val alternative = narrower.copy(id = "package-other", variant = "shipping")
        nativeRead("destinationBuildActions", listOf(alternative, narrower)) {
            assertEquals(DestinationBuildQuery(target, desktop.id), decode<DestinationBuildQuery>(it))
        }
        select("Sarga Build Action") { labels ->
            assertEquals(listOf(controls.label(narrower)), labels)
            labels.single()
        }
        val chosen =
            withReview({ Messages.YES }) {
                interact { controls.choose(target, desktop, build.id) { error("Unexpected fallback") } }
            }
        assertEquals(narrower, chosen?.declaredAction)
        assertEquals(desktop.id, chosen?.destinationId)
        assertEquals("client", chosen?.role)
    }

    fun testDestinationWithoutCompatibleActionCannotFallBackToAnyCompileCommand() {
        for (reported in listOf(emptyList(), listOf(build.copy(id = "new-package")))) {
            nativeRead("destinationBuildActions", reported)
            val failure =
                interact {
                    runCatching {
                        controls.choose(
                            target,
                            desktop,
                            build.id,
                        ) { error("Unreviewed generic build") }
                    }.exceptionOrNull()
                }
            assertEquals("Choose an SDK build action supported by the selected run destination.", failure?.message)
        }
    }

    fun testNoDestinationCanUseLegacyFallbackOnlyWhenTheSdkHasNoChosenAction() {
        var fallbacks = 0
        nativeRead("buildActions", emptyList<BuildAction>())
        assertNull(
            interact {
                controls.choose(target) {
                    fallbacks++
                    null
                }
            },
        )
        assertEquals(1, fallbacks)
        nativeRead("buildActions", listOf(build))
        select("Sarga Build Action") { labels ->
            assertEquals(listOf(controls.label(build), "SDK compile command or Gradle task"), labels)
            labels.last()
        }
        assertNull(
            interact {
                controls.choose(target) {
                    fallbacks++
                    null
                }
            },
        )
        assertEquals(2, fallbacks)
    }

    private fun chooseReceipts() {
        val choices = listOf(first, second).map { "${it.receiptId} · ${it.format} · ${it.uri}" }
        select("Sarga Build Input · project") { offered ->
            assertEquals(choices, offered)
            offered.first()
        }
        select("Sarga Build Input · mesh") { offered ->
            assertEquals(choices, offered)
            offered.last()
        }
    }

    fun testLocalDesktopOffersOnlyThePlanArchiveCompatibleWithItsPublishedLaunchFormat() {
        val plan = build.copy(id = "plan-archive", native = null, roles = listOf("client"), platform = "jvm")
        val local = desktop.copy(id = "local-desktop", launchFormats = listOf("sarga-plan-archive"))
        nativeRead("buildActions", listOf(build, plan)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Sarga Build Action") { labels ->
            assertEquals(listOf(controls.label(plan)), labels)
            labels.single()
        }
        val selection =
            withReview({ note ->
                assertTrue(note.contains("plan-archive"))
                assertFalse(note.contains("Destination ·"))
                Messages.YES
            }) {
                interact {
                    controls.choose(
                        target,
                        local,
                    ) { error("SDK plan archive unexpectedly fell back to Gradle.") }
                }
            }
        assertEquals(plan, selection?.declaredAction)
        assertEquals("client", selection?.role)
        assertNull(selection?.destinationId)
    }

    fun testLocalDestinationCannotBuildANativeArchiveWithoutTheCompatiblePlanFormat() {
        val plan = build.copy(id = "plan-archive", native = null)
        for ((reported, formats) in listOf(
            listOf(build) to listOf("sarga-plan-archive"),
            listOf(plan) to listOf("unreal.game.archive"),
            emptyList<BuildAction>() to listOf("sarga-plan-archive"),
        )) {
            val selection = desktop.copy(id = "local", launchFormats = formats)
            nativeRead("buildActions", reported) { assertEquals(target, decode<TargetRef>(it)) }
            val failure =
                interact {
                    runCatching {
                        controls.choose(
                            target,
                            selection,
                        ) { error("Unexpected fallback.") }
                    }.exceptionOrNull()
                }
            assertEquals("Choose an SDK build action supported by the selected run destination.", failure?.message)
        }
    }

    fun testDisappearedLocalPlanActionDoesNotFallBackToTheAvailablePlanArchive() {
        val plan = build.copy(id = "plan-archive", native = null)
        val local = desktop.copy(id = "local-desktop", launchFormats = listOf("sarga-plan-archive"))
        nativeRead("buildActions", listOf(plan))
        val failure =
            interact {
                runCatching {
                    controls.choose(
                        target,
                        local,
                        "retired-plan",
                    ) { error("Unexpected fallback.") }
                }.exceptionOrNull()
            }
        assertEquals("Choose an SDK build action supported by the selected run destination.", failure?.message)
    }

    fun testClosingTheLocalPlanArchivePickerDoesNotEnterLegacyCompilation() {
        val plan = build.copy(id = "plan-archive", native = null)
        val local = desktop.copy(id = "local-desktop", launchFormats = listOf("sarga-plan-archive"))
        nativeRead("buildActions", listOf(build, plan))
        select("Sarga Build Action", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(controls.label(plan)), labels)
            labels.single()
        }
        assertNull(interact { controls.choose(target, local) { error("Unexpected fallback.") } })
    }

    private fun inventory(items: List<ArtefactView>) {
        nativeReply("artefacts", Page(items, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun receipt(
        id: String,
        kind: String,
    ): ArtefactRef = ArtefactRef(workspace.root.resolve("products/$id"), kind, "digest-$id", target, null, null, id)

    private fun row(
        ref: ArtefactRef,
        status: String = "current",
    ) = ArtefactView(ref, mapOf("availability" to status), emptyList(), emptyList(), null, false, emptyList())
}
