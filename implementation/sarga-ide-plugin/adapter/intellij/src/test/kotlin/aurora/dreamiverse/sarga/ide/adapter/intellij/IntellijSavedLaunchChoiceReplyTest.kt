package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI

internal class IntellijSavedLaunchChoiceReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijRunSelection(requests)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val cap = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val local =
        RunDestination(
            "local-desktop",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            cap,
            launchFormats = listOf("sarga-plan-archive"),
        )
    private val packaged = local.copy(id = "desktop-packaged", launchFormats = listOf("unreal.game.archive"))
    private val preview = packaged.copy(id = "desktop-editor-play", kind = "editor")
    private val metadata = LaunchArtefact(listOf(":course-play"), listOf("client"), "development", "desktop")
    private val receipt =
        ArtefactRef(
            workspace.root.resolve("Course.app"),
            "unreal.game.archive",
            "package-9",
            target,
            null,
            null,
            receiptId = "desktop-course-9",
            launch = metadata,
        )
    private val candidate =
        IntellijActionCandidate(
            "Run saved Course",
            target,
            null,
            null,
            ":course-play",
            null,
            "client",
            false,
            null,
            null,
            null,
            null,
            null,
        )
    private val plan =
        BuildAction(
            "plan-archive",
            "development",
            listOf("client"),
            "jvm",
            "any",
            "local",
            "sdk",
            "inputs-r9",
            listOf("archive"),
            emptyList(),
            "plan-r9",
        )

    fun testSavedBuildPickerShowsOnlyEligibleExactReceiptsForTheSelectedEntryAndRole() {
        val incompatible =
            listOf(
                row(receipt.copy(target = target.copy(module = ":tools"))),
                row(receipt.copy(launch = metadata.copy(entries = listOf(":room-editor")))),
                row(receipt.copy(launch = metadata.copy(roles = listOf("server")))),
                row(receipt.copy(launch = null)),
                row(receipt).copy(metadata = mapOf("availability" to "stale")),
            )
        inventory(incompatible + row(receipt))
        select("Exact Saved Build") { labels ->
            assertEquals(listOf("${receipt.format} · ${receipt.identity} · ${receipt.uri}"), labels)
            labels.single()
        }
        destinations(listOf(packaged), receipt, candidate.entryId, candidate.role)
        val launch =
            withReview({ note ->
                assertTrue(note.lines().containsAll(listOf(packaged.id, "client", ":course-play", receipt.identity)))
                Messages.YES
            }) { interact { controls.contextualSavedLaunch(target, candidate, packaged.id) } }
        assertEquals(receipt, launch?.build)
        assertEquals(packaged.id, launch?.destinationId)
        assertEquals(candidate.entryId, launch?.entry)
        assertEquals(listOf("client"), launch?.roles)
    }

    fun testSavedBuildPickerNeverOffersReceiptedLegacyFilesOrLegacyFilesForANamedEntry() {
        val jar = receipt.copy(uri = workspace.root.resolve("Course.jar"), format = "jar", launch = null)
        val splan = receipt.copy(uri = workspace.root.resolve("Course.splan"), format = "splan", launch = null)
        val sources = listOf(jar, splan, jar.copy(receiptId = null, format = "jvm-class-archive"))
        for (offered in listOf(sources, sources + jar.copy(receiptId = null) + splan.copy(receiptId = null))) {
            inventory(offered.map(::row))
            val failure =
                interact {
                    runCatching { controls.contextualSavedLaunch(target, candidate, packaged.id) }.exceptionOrNull()
                }
            assertEquals("Build a launchable Sarga archive for the selected entry and role first.", failure?.message)
        }
    }

    fun testLegacyRunPickerRetainsOnlyUnreceiptedJarAndPlanFilesWhenThereIsNoNamedEntry() {
        val unbound = candidate.copy(entryId = null)
        val jar =
            receipt.copy(
                uri = workspace.root.resolve("Course.jar"),
                format = "jar",
                launch = null,
                receiptId = null,
            )
        val splan = jar.copy(uri = workspace.root.resolve("Course.splan"), format = "splan", identity = "course-plan")
        val unrelated = jar.copy(format = "jvm-class-archive")
        inventory(listOf(jar, splan, unrelated, jar.copy(receiptId = "retained")).map(::row))
        select("Exact Saved Build", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(jar, splan).map { "${it.format} · ${it.identity} · ${it.uri}" }, labels)
            labels.last()
        }
        assertNull(interact { controls.contextualSavedLaunch(target, unbound, local.id) })
    }

    fun testExplicitSavedReceiptMustStillBeCurrentAndMatchItsExactIdentityAndRole() {
        val evidence = IntellijEvidenceChoice(receipt, null, null, null, null, null, null, null, null, null)
        val selected = candidate.copy(evidence = evidence)
        for ((offered, current) in listOf(
            selected to row(receipt.copy(identity = "replacement")),
            selected to row(receipt).copy(metadata = mapOf("availability" to "stale")),
            selected.copy(role = "server") to row(receipt),
            selected.copy(entryId = ":missing") to row(receipt),
        )) {
            nativeReply("artefact", current) { assertEquals(receipt, decode<ArtefactRef>(it)) }
            val failure =
                interact {
                    runCatching { controls.contextualSavedLaunch(target, offered, packaged.id) }.exceptionOrNull()
                }
            assertEquals("The saved receipt does not match the selected Sarga build, entry and role.", failure?.message)
        }
    }

    fun testPlanBuildUsesExactAdvertisedInputRevisionRoleAndLaunchFormat() {
        val selected = candidate.copy(buildAction = plan)
        val unsupported = local.copy(launchFormats = listOf("unreal.game.archive"))
        val cases =
            listOf(
                local to plan.copy(inputRevision = "newly-resolved"),
                local to plan.copy(variant = "shipping"),
                local to plan.copy(roles = listOf("server")),
                local to plan.copy(id = "compile"),
                unsupported to plan,
            )
        for ((destination, offered) in cases) {
            destinations(listOf(destination), entry = selected.entryId, role = selected.role)
            nativeRead("buildActions", listOf(offered)) { assertEquals(target, decode<TargetRef>(it)) }
            val failure =
                interact {
                    runCatching { controls.prepareEntry(target, selected, local.id, debug = false) }.exceptionOrNull()
                }
            assertEquals("The selected Sarga entry and role have no matching build for ${local.id}.", failure?.message)
        }
        destinations(listOf(local), entry = selected.entryId, role = selected.role)
        nativeRead("buildActions", listOf(plan)) { assertEquals(target, decode<TargetRef>(it)) }
        val prepared = interact { controls.prepareEntry(target, selected, local.id, debug = false) }
        assertEquals(plan, prepared?.action)
        assertEquals(local, prepared?.destination)
        assertEquals(IntellijRunSelection.LaunchInputs("client", ":course-play"), prepared?.inputs)
    }

    fun testDestinationPickerPreservesReceiptOrderAndPreselectsExactlyTheRequestedEntryWhenAvailable() {
        val options = listOf(preview, packaged, local)
        for ((build, preferred, first) in listOf(
            Triple(null, null, packaged),
            Triple(receipt, null, preview),
            Triple(null, preview.id, preview),
            Triple(receipt, local.id, local),
            Triple(null, "unpublished", packaged),
        )) {
            destinations(options, build, candidate.entryId, candidate.role)
            select("Sarga Run Destination") { labels ->
                assertEquals(first.id, labels.first().substringBefore(" · "))
                assertEquals(options.map { it.id }.toSet(), labels.map { it.substringBefore(" · ") }.toSet())
                labels.first()
            }
            assertEquals(
                first,
                interact {
                    controls.destination(
                        target,
                        build = build,
                        entry = candidate.entryId,
                        role = candidate.role,
                        preferredId = preferred,
                    )
                },
            )
        }
    }

    fun testDefaultDestinationSkipsAReportedDesktopErrorButKeepsItsPrerequisiteVisible() {
        val issue = Diagnostic("NOT_READY", "error", "Register desktop deployment.", null, null, null)
        val unavailable = packaged.copy(prerequisites = listOf(issue))
        destinations(listOf(preview, unavailable, local))
        select("Sarga Run Destination") { labels ->
            assertTrue(labels.first().startsWith(preview.id))
            assertTrue(labels[1].endsWith(issue.message))
            labels.first()
        }
        assertEquals(preview, interact { controls.destination(target) })
        destinations(listOf(unavailable))
        val denied = interact { runCatching { controls.destination(target, packaged.id) }.exceptionOrNull() }
        assertEquals(issue.message, denied?.message)
    }

    fun testSavedArchiveCanSelectAnAdvertisedRoleAndEntryWhenNeitherIsPinned() {
        val choices =
            metadata.copy(
                roles = listOf("client", "server"),
                entries = listOf(":course-play", ":course-menu"),
            )
        val archived = receipt.copy(launch = choices)
        val unbound = withReceipt(candidate.copy(role = null, entryId = null), archived)
        nativeReply("artefact", row(archived)) { assertEquals(archived, decode<ArtefactRef>(it)) }
        select("Runtime Role") { labels ->
            assertEquals(choices.roles, labels)
            labels.last()
        }
        select("Launch Entry") { labels ->
            assertEquals(choices.entries, labels)
            labels.last()
        }
        destinations(listOf(packaged), build = archived, entry = ":course-menu", role = "server")
        val reviewed =
            withReview({ note ->
                assertTrue(note.lines().containsAll(listOf(packaged.id, "server", ":course-menu", archived.identity)))
                Messages.YES
            }) { interact { controls.contextualSavedLaunch(target, unbound, packaged.id) } }
        assertEquals(archived, reviewed?.build)
        assertEquals(listOf("server"), reviewed?.roles)
        assertEquals(":course-menu", reviewed?.entry)
        assertEquals(packaged.id, reviewed?.destinationId)
    }

    fun testSavedArchiveDoesNotDiscoverADestinationIfTheRoleOrEntryPickerIsDismissed() {
        val choices =
            metadata.copy(
                roles = listOf("client", "server"),
                entries = listOf(":course-play", ":course-menu"),
            )
        val archived = receipt.copy(launch = choices)
        val unbound = withReceipt(candidate.copy(role = null, entryId = null), archived)
        for (stage in listOf("Runtime Role", "Launch Entry")) {
            nativeReply("artefact", row(archived)) { assertEquals(archived, decode<ArtefactRef>(it)) }
            select(
                "Runtime Role",
                if (stage ==
                    "Runtime Role"
                ) {
                    DialogWrapper.CANCEL_EXIT_CODE
                } else {
                    DialogWrapper.OK_EXIT_CODE
                },
            ) { labels ->
                assertEquals(choices.roles, labels)
                labels.last()
            }
            if (stage == "Launch Entry") {
                select(stage, DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                    assertEquals(choices.entries, labels)
                    labels.last()
                }
            }
            assertNull(interact { controls.contextualSavedLaunch(target, unbound, packaged.id) })
        }
    }

    fun testSavedArchiveWithNoEligibleManagedHostStopsBeforeTheRunReview() {
        val selection = withReceipt(candidate, receipt)
        nativeReply("artefact", row(receipt)) { assertEquals(receipt, decode<ArtefactRef>(it)) }
        destinations(emptyList(), build = receipt, entry = candidate.entryId, role = candidate.role)
        assertNull(
            withReview({ message ->
                assertEquals("Sarga returned no eligible selections.", message)
                Messages.OK
            }) { interact { controls.contextualSavedLaunch(target, selection, "") } },
        )
    }

    fun testLocalPlanLaunchReviewKeepsItsOwnBuildDefinitionAndHostWithoutANativeDestinationPin() {
        val choice = candidate.copy(buildAction = plan)
        destinations(listOf(local), entry = choice.entryId, role = choice.role)
        nativeRead("buildActions", listOf(plan)) { assertEquals(target, decode<TargetRef>(it)) }
        val prompts = mutableListOf<String>()
        val reviewed =
            withReview({ note ->
                prompts += note
                Messages.YES
            }) { interact { controls.contextualBuildAndLaunch(target, choice, local.id, false) } }
        assertEquals(plan, reviewed?.build?.declaredAction)
        assertEquals(plan.inputRevision, reviewed?.build?.declaredAction?.inputRevision)
        assertNull(reviewed?.build?.destinationId)
        assertEquals(local.id, reviewed?.launch?.destinationId)
        assertEquals(listOf("client"), reviewed?.launch?.roles)
        assertEquals(":course-play", reviewed?.launch?.entry)
        assertEquals(2, prompts.size)
    }

    fun testConfiguredBlankRoleAndEntryDeriveFromTheCurrentPlanWhileKeepingTheChosenLocalHost() {
        val configuration = ConfiguredRun(target.module, target.target, local.id, "", "", "")
        destinations(listOf(local))
        nativeRead("buildActions", listOf(plan)) { assertEquals(target, decode<TargetRef>(it)) }
        select("Sarga Build Action") { labels -> labels.single { it.startsWith(plan.id) } }
        val prior =
            com.intellij.openapi.ui.TestDialogManager.setTestInputDialog { text ->
                assertEquals("Leave empty to use the archive's single entry", text)
                ""
            }
        try {
            val result = withReview({ Messages.YES }) { interact { controls.buildAndLaunch(target, configuration) } }
            assertEquals(plan, result?.build?.declaredAction)
            assertEquals(local.id, result?.launch?.destinationId)
            assertEquals(listOf("client"), result?.launch?.roles)
            assertNull(result?.launch?.entry)
        } finally {
            com.intellij.openapi.ui.TestDialogManager
                .setTestInputDialog(prior)
        }
    }

    fun testNativeEntryLosesItsBuildReviewWhenMultipleEligibleActionsAreDismissed() {
        val explicit = candidate.copy(buildAction = null)
        val alternate = plan.copy(variant = "preview")
        destinations(listOf(local), entry = explicit.entryId, role = explicit.role)
        nativeRead("buildActions", listOf(plan, alternate))
        select("Sarga Build Action", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(plan, alternate).map(IntellijBuildChoices(requests)::label), labels)
            labels.last()
        }
        assertNull(interact { controls.contextualBuildAndLaunch(target, explicit, local.id, false) })
    }

    private fun withReceipt(
        choice: IntellijActionCandidate,
        ref: ArtefactRef,
    ): IntellijActionCandidate =
        choice.copy(evidence = IntellijEvidenceChoice(ref, null, null, null, null, null, null, null, null, null))

    private fun row(ref: ArtefactRef) =
        ArtefactView(ref, emptyMap(), emptyList(), emptyList(), null, false, emptyList())

    private fun inventory(items: List<ArtefactView>) {
        nativeReply("artefacts", Page(items, null, "saved-r9")) {
            assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
        }
    }

    private fun destinations(
        items: List<RunDestination>,
        build: ArtefactRef? = null,
        entry: String? = null,
        role: String? = null,
    ) {
        nativeRead("destinationOptions", items) {
            assertEquals(
                RunDestinationQuery(target, build, entry = entry, role = role),
                decode<RunDestinationQuery>(it),
            )
        }
    }
}
