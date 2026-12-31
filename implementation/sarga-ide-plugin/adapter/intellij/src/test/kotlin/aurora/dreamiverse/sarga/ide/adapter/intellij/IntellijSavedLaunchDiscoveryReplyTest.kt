package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijSavedLaunchDiscoveryReplyTest : IntellijNativeReplyTestCase() {
    private val selection get() = IntellijRunSelection(requests)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val action =
        BuildAction(
            "package-course",
            "development",
            listOf("client"),
            "macos",
            "arm64",
            "registered",
            "unreal",
            "inputs-r9",
            listOf("package"),
            emptyList(),
            "native-r9",
            NativeBuildAction("unreal", "5.8.4", "client", "tool-r9", listOf(":course-play"), emptyList()),
        )
    private val archive =
        ArtefactRef(
            workspace.root.resolve("products/Course.app"),
            "unreal.game.archive",
            "course-package",
            target,
            null,
            null,
            "course-package-r9",
            launch = LaunchArtefact(listOf(":course-play"), listOf("client"), action.variant, action.profile),
        )
    private val desktop =
        RunDestination("desktop-packaged", "macos", "desktop", "15.0", "arm64", capabilities, listOf(archive.format))
    private val compatibility = desktop.copy(id = "local-desktop", kind = "local")
    private val issue =
        Diagnostic("SIGNING_REQUIRED", "error", "Verify the course developer identity.", null, null, null)

    fun testSavedBuildPickerOmitsOldAndUnlaunchableReceiptsButKeepsReportedLegacyFormats() {
        val legacyJar =
            archive.copy(
                uri = workspace.root.resolve("products/course.jar"),
                format = "jar",
                identity = "legacy-jvm",
                receiptId = null,
                launch = null,
            )
        val legacyPlan =
            legacyJar.copy(
                uri = workspace.root.resolve("products/course.splan"),
                format = "splan",
                identity = "legacy-plan",
            )
        val unrelated =
            listOf(
                row(archive.copy(launch = null)),
                row(legacyJar.copy(receiptId = "retained-without-launch-evidence")),
                row(legacyJar.copy(format = "zip")),
                row(archive.copy(identity = "stale"), "stale"),
            )
        saved(unrelated + listOf(row(archive), row(legacyJar), row(legacyPlan)))
        select("Exact Saved Build", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(
                listOf(archive, legacyJar, legacyPlan).map { "${it.format} · ${it.identity} · ${it.uri}" },
                labels,
            )
            labels.last()
        }
        interact { selection.contextualSavedLaunch(target, savedChoice, "") }
    }

    fun testSavedBuildWithoutAnyCompatibleReceiptDoesNotOpenANativePicker() {
        for (offered in listOf(
            emptyList(),
            listOf(row(archive, "stale")),
            listOf(row(archive.copy(launch = null))),
            listOf(row(archive.copy(format = "json", launch = null, receiptId = null))),
        )) {
            saved(offered)
            assertEquals(
                "Build a launchable Sarga archive for the selected entry and role first.",
                failure {
                    selection.contextualSavedLaunch(target, savedChoice, "")
                },
            )
        }
    }

    fun testSavedBuildDestinationDiscoveryUsesTheRetainedArchiveEntryAndRole() {
        saved(listOf(row(archive)))
        select("Exact Saved Build") { it.single() }
        destinations(listOf(compatibility, desktop), archive)
        select("Sarga Run Destination") { options ->
            assertTrue(options.first().startsWith("local-desktop ·"))
            options.single { it.startsWith("desktop-packaged ·") }
        }
        val prompts = mutableListOf<String>()
        withReview({ note ->
            prompts += note
            Messages.NO
        }) {
            interact { selection.contextualSavedLaunch(target, savedChoice, "") }
        }
        val approval = prompts.single()
        assertTrue(approval.contains(archive.identity))
        assertTrue(approval.contains(":course-play"))
        assertTrue(approval.contains("client"))
        assertTrue(approval.contains("desktop-packaged"))
    }

    fun testSavedBuildAllowsCancellingTheRoleEntryAndDestinationSelectionsSeparately() {
        val multiRole = archive.copy(launch = archive.launch?.copy(roles = listOf("client", "server")))
        saved(listOf(row(multiRole)))
        select("Exact Saved Build") { it.single() }
        select("Runtime Role", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("client", "server"), labels)
            labels.last()
        }
        interact { selection.contextualSavedLaunch(target, savedChoice, "") }

        val multiEntry = archive.copy(launch = archive.launch?.copy(entries = listOf(":course-play", ":course-review")))
        saved(listOf(row(multiEntry)))
        select("Exact Saved Build") { it.single() }
        select("Launch Entry", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(":course-play", ":course-review"), labels)
            labels.last()
        }
        interact { selection.contextualSavedLaunch(target, savedChoice, "") }

        saved(listOf(row(archive)))
        select("Exact Saved Build") { it.single() }
        destinations(listOf(compatibility, desktop), archive)
        select("Sarga Run Destination", DialogWrapper.CANCEL_EXIT_CODE) { it.last() }
        interact { selection.contextualSavedLaunch(target, savedChoice, "") }
    }

    fun testConfiguredNativeBuildWithNoExportedEntryStopsAfterBuildReview() {
        val noEntries = action.copy(native = checkNotNull(action.native).copy(entryIds = emptyList()))
        nativeRead("destinationOptions", listOf(desktop)) {
            assertEquals(RunDestinationQuery(target, null), decode<RunDestinationQuery>(it))
        }
        select("Sarga Run Destination") { it.single() }
        nativeRead("destinationBuildActions", listOf(noEntries)) {
            assertEquals(DestinationBuildQuery(target, desktop.id), decode<DestinationBuildQuery>(it))
        }
        select("Sarga Build Action") { it.single() }
        val prompts = mutableListOf<String>()
        val result =
            withReview({ note ->
                prompts.add(note)
                Messages.YES
            }) {
                interact { selection.buildAndLaunch(target) }
            }
        assertNull(result)
        assertTrue(prompts.last().contains("Sarga returned no eligible selections."))
        assertFalse(prompts.any { it.startsWith("Run this Sarga selection?") })
    }

    private fun destinations(
        offered: List<RunDestination>,
        build: ArtefactRef,
    ) {
        nativeRead("destinationOptions", offered) { payload ->
            assertEquals(
                RunDestinationQuery(target, build, entry = ":course-play", role = "client"),
                decode<RunDestinationQuery>(payload),
            )
        }
    }

    private val savedChoice get() =
        IntellijActionCandidate("Run saved", target, null, null, null, null, null, false, null, null, null, null, null)

    private fun saved(receipts: List<ArtefactView>) {
        nativeReply("artefacts", Page(receipts, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun row(
        ref: ArtefactRef,
        status: String = "current",
    ) = ArtefactView(ref, mapOf("availability" to status), emptyList(), emptyList(), null, false, emptyList())

    private fun failure(action: suspend () -> Any?): String? =
        interact { runCatching { action() }.exceptionOrNull()?.message }
}
