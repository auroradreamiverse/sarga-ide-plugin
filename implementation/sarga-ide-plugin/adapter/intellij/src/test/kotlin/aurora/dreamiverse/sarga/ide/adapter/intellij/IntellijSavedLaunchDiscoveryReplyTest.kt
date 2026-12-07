package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijSavedLaunchDiscoveryReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = project.service<IntellijRunDebugViews>()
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
    private val snapshot =
        ProjectSnapshot(
            workspace,
            target.dialect,
            listOf(TargetModel(target, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)),
            target,
            emptyList(),
        )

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
        interact { controls.launchSaved(null) }
    }

    fun testSavedBuildWithoutAnyCompatibleReceiptDoesNotOpenANativePicker() {
        for (offered in listOf(
            emptyList(),
            listOf(row(archive, "stale")),
            listOf(row(archive.copy(launch = null))),
            listOf(row(archive.copy(format = "json", launch = null, receiptId = null))),
        )) {
            saved(offered)
            assertEquals("Build a launchable Sarga archive first.", failure { controls.launchSaved(null) })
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
            interact { controls.launchSaved(null) }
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
        interact { controls.launchSaved(null) }

        val multiEntry = archive.copy(launch = archive.launch?.copy(entries = listOf(":course-play", ":course-review")))
        saved(listOf(row(multiEntry)))
        select("Exact Saved Build") { it.single() }
        select("Launch Entry", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(":course-play", ":course-review"), labels)
            labels.last()
        }
        interact { controls.launchSaved(null) }

        saved(listOf(row(archive)))
        select("Exact Saved Build") { it.single() }
        destinations(listOf(compatibility, desktop), archive)
        select("Sarga Run Destination", DialogWrapper.CANCEL_EXIT_CODE) { it.last() }
        interact { controls.launchSaved(null) }
    }

    fun testDebuggerBuildRequiresTheNewlyPublishedPrimaryToContainALaunchEntry() {
        val alternatives = listOf(null, archive.copy(launch = null), archive.copy(receiptId = null, launch = null))
        for (receipt in alternatives) {
            declared()
            val error =
                withReview({ Messages.YES }) {
                    failure {
                        selection.buildForDebug(target) { selected ->
                            assertEquals(action, selected.declaredAction)
                            assertTrue(selected.grant.trusted)
                            BuildOutput(selected, receipt, listOfNotNull(receipt), false, emptyList())
                        }
                    }
                }
            assertEquals("The selected build did not publish a launchable Sarga receipt.", error)
        }
    }

    fun testDebugBuildUsesTheNewArchiveAndFiltersTheLegacyDestinationBeforeLaunchReview() {
        declared()
        destinations(listOf(compatibility, desktop), archive)
        select("Sarga Run Destination") { options -> options.single().also { assertTrue(it.startsWith(desktop.id)) } }
        var reviewed: BuildRequest? = null
        val prompts = mutableListOf<String>()
        val result =
            withReview({ prompt ->
                prompts += prompt
                Messages.YES
            }) {
                interact {
                    selection.buildForDebug(target) { selected ->
                        reviewed = selected
                        BuildOutput(selected, archive, listOf(archive), false, emptyList())
                    }
                }
            }
        val bound = checkNotNull(result)
        assertEquals(reviewed, bound.build)
        assertEquals(archive, bound.launch.build)
        assertEquals(":course-play", bound.launch.entry)
        assertEquals(listOf("client"), bound.launch.roles)
        assertEquals(desktop.id, bound.launch.destinationId)
        assertEquals(2, prompts.size)
        assertTrue(prompts.last().contains(archive.identity))
    }

    fun testDebugBuildReviewAndLaunchReviewAreSeparateAndMayEachBeDeclined() {
        declared()
        var built = false
        val noBuild =
            withReview({ Messages.NO }) {
                interact {
                    selection.buildForDebug(target) { selected ->
                        built = true
                        BuildOutput(selected, archive, listOf(archive), false, emptyList())
                    }
                }
            }
        assertFalse(built)
        assertNull(noBuild)
        declared()
        destinations(listOf(desktop), archive)
        select("Sarga Run Destination") { it.single() }
        val noRun: BuildRunRequest? =
            withReview({ prompt ->
                if (prompt.startsWith("Run this Sarga selection?")) Messages.NO else Messages.YES
            }) {
                interact {
                    selection.buildForDebug(target) { selected ->
                        built = true
                        BuildOutput(selected, archive, listOf(archive), false, emptyList())
                    }
                }
            }
        assertTrue(built)
        assertNull(noRun)
    }

    fun testDebugBuildDestinationPrerequisiteStopsBeforeReviewingAReplacement() {
        declared()
        destinations(listOf(desktop.copy(prerequisites = listOf(issue)), compatibility), archive)
        select("Sarga Run Destination") { options -> options.single().also { assertTrue(it.contains(issue.message)) } }
        val error =
            withReview({ prompt ->
                assertFalse(prompt.startsWith("Run this Sarga selection?"))
                Messages.YES
            }) {
                failure {
                    selection.buildForDebug(
                        target,
                    ) { request -> BuildOutput(request, archive, listOf(archive), false, emptyList()) }
                }
            }
        assertEquals(issue.message, error)
    }

    fun testApprovedDebugBuildCanDismissAnAmbiguousRoleBeforeDestinationDiscovery() {
        declared()
        val multiple = archive.copy(launch = checkNotNull(archive.launch).copy(roles = listOf("client", "server")))
        select("Runtime Role", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("client", "server"), labels)
            labels.last()
        }
        val prompts = mutableListOf<String>()
        val result =
            withReview({ note ->
                prompts.add(note)
                Messages.YES
            }) {
                interact {
                    selection.buildForDebug(target) { built ->
                        assertEquals(action, built.declaredAction)
                        BuildOutput(built, multiple, listOf(multiple), false, emptyList())
                    }
                }
            }
        assertNull(result)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("${target.module} · ${target.target}"))
        assertTrue(prompts.single().contains(action.id))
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

    private fun declared() {
        nativeRead("buildActions", listOf(action)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Sarga Build Action") { labels -> labels.single { it.startsWith(action.id) } }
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

    private fun saved(receipts: List<ArtefactView>) {
        nativeRead("openProject", snapshot)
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
