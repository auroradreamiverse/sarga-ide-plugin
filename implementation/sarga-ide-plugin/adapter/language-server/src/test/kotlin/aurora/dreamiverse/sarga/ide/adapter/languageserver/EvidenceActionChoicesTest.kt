package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetInputReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetProvenance
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeAssetRecipe
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SavedStoryboardPreview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardActionReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardPreviewContent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardShot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTiming
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTimingSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class EvidenceActionChoicesTest {
    private val workspace = WorkspaceRef("course", URI.create("file:///workspaces/course/"), 4)
    private val targetRef = TargetRef(workspace, ":", "course", "sarga", "course-declaration", SourceDialect.KOTLIN)
    private val source = SourceSpan(workspace.root.resolve("src/main/sarga/example/Course.sarga"), 12, Range(15, 23))
    private val target =
        TargetModel(
            targetRef,
            listOf(source.uri),
            emptyList(),
            emptyList(),
            emptyList(),
            CapabilitySet(emptySet(), emptyMap(), "graph"),
        )

    @Test
    fun keepsTheBoardAndShotMenusBoundToTheirOwnPreviewsAndProductionReviews() {
        val receipt = retained("Arrival.yaml", "sarga.storyboard", "arrival-board")
        val preview =
            SavedStoryboardPreview(
                "arrival-board",
                receipt.identity,
                "arrival",
                "arrival",
                listOf(source.uri),
                StoryboardPreviewContent(
                    workspace.root.resolve("build/arrival-0008.png"),
                    "b".repeat(64),
                    "arrival-frame-8",
                    "png",
                ),
                "shot-review",
                "unreal-editor",
                "editor-profile",
                emptyMap(),
                "render-arrival",
                "current",
            )
        val shot = StoryboardShot("arrival", "Arrival", 0, null, null, emptyList(), emptyList(), emptyList(), source)
        val timing =
            StoryboardTimingSelection(
                "arrival-board",
                receipt.identity,
                "arrival-timeline",
                "unreal-editor",
                "editor-profile",
                "editor-digest",
                "source-digest",
            )
        val board =
            StoryboardView(
                receipt,
                "Arrival",
                receipt.identity,
                listOf(shot.copy(savedPreviews = listOf(preview))),
                emptyList(),
                timing = StoryboardTiming(timing),
            )
        val blocked =
            Diagnostic(
                "UNREAL_BUILD_PLAN_REQUIRED",
                "error",
                "Publish the authored Unreal sequence before producing this shot.",
                source,
                null,
                null,
            )
        val cutscene =
            StoryboardAction(
                "arrival-cutscene",
                "shot-review",
                board.revision,
                shot.id,
                "unreal-editor",
                ":course",
                emptyList(),
                StoryboardActionReview(
                    "arrival-plan",
                    "arrival-revision",
                    listOf(shot.id),
                    listOf(shot.id),
                    "ArrivalSequence",
                ),
            )
        val animatic = cutscene.copy(id = "arrival-animatic", prerequisites = listOf(blocked))

        SargaClientComposition().use { clients ->
            val menus = EvidenceActionChoices(clients)
            val whole = menus.boardActions(board, null, Result.success(emptyList()), target)
            assertEquals(listOf("storyboard.open", "storyboard.timeline"), whole.map { it.id })
            assertTrue(whole.all { it.candidates.single().evidence == ContextualEvidenceChoice(receipt) })

            val selected = menus.boardActions(board, shot.id, Result.success(listOf(cutscene, animatic)), target)
            val choices = selected.associateBy { it.id }
            assertEquals(
                setOf("storyboard.open-shot", "storyboard.timeline", "storyboard.saved-media", "storyboard.produce"),
                choices.keys,
            )
            assertEquals(
                ContextualEvidenceChoice(receipt, shot.id),
                choices
                    .getValue("storyboard.saved-media")
                    .candidates
                    .single()
                    .evidence,
            )
            val offered = choices.getValue("storyboard.produce").candidates
            assertEquals(listOf(cutscene, animatic), offered.map { it.evidence?.storyboardAction })
            assertEquals(listOf(null, blocked), offered.map { it.diagnostic })
            assertTrue(
                offered.all {
                    it.target == targetRef && it.evidence?.shotId == shot.id &&
                        it.evidence?.ref == receipt
                },
            )
        }
    }

    @Test
    fun keepsWholeBoardMediaSeparateFromAnUnrenderedShotAndShowsTheProviderDiagnostic() {
        val receipt = retained("Arrival.yaml", "sarga.storyboard", "arrival-board")
        val shot = StoryboardShot("arrival", "Arrival", 0, null, null, emptyList(), emptyList(), emptyList(), source)
        val preview =
            SavedStoryboardPreview(
                "arrival-board",
                receipt.identity,
                "board",
                null,
                listOf(source.uri),
                StoryboardPreviewContent(
                    workspace.root.resolve("build/Arrival.mp4"),
                    "b".repeat(64),
                    "board-preview",
                    "mp4",
                ),
                "board-review",
                "unreal-editor",
                "editor-profile",
                emptyMap(),
                "render-board",
                "current",
            )
        val board =
            StoryboardView(
                receipt,
                "Arrival",
                receipt.identity,
                listOf(shot),
                emptyList(),
                savedPreviews = listOf(preview),
            )
        val stale =
            Diagnostic(
                "STORYBOARD_PRODUCTION_STALE",
                "error",
                "Review the current storyboard production graph.",
                source,
                null,
                null,
            )
        SargaClientComposition().use { clients ->
            val menus = EvidenceActionChoices(clients)
            val whole = menus.boardActions(board, null, Result.failure(listOf(stale)), target).associateBy { it.id }
            assertEquals(setOf("storyboard.open", "storyboard.saved-media", "storyboard.produce"), whole.keys)
            assertEquals(
                ContextualEvidenceChoice(receipt),
                whole
                    .getValue("storyboard.saved-media")
                    .candidates
                    .single()
                    .evidence,
            )
            val unavailable = whole.getValue("storyboard.produce")
            assertEquals(stale, unavailable.diagnostic)
            assertTrue(unavailable.candidates.isEmpty())

            val selected = menus.boardActions(board, shot.id, Result.success(emptyList()), target)
            assertEquals(listOf("storyboard.open-shot"), selected.map { it.id })
            assertEquals(
                ContextualEvidenceChoice(receipt, shot.id),
                selected
                    .single()
                    .candidates
                    .single()
                    .evidence,
            )
        }
    }

    @Test
    fun keepsAssetRecipesOnTheirExactReceiptAndSurfacesNativeToolPrerequisites() {
        val asset = retained("Beacon.glb", "glb", "beacon-mesh").copy(source = source)
        val preview = retained("Beacon.png", "png", "beacon-preview")
        val prerequisite =
            Diagnostic(
                "UNREAL_PROJECT_REQUIRED",
                "error",
                "Select the materialized Course project.",
                source,
                null,
                null,
            )
        val native =
            NativeAssetRecipe(
                AssetInputReceipt(checkNotNull(asset.receiptId), asset.identity),
                AssetInputReceipt("course-project", "b".repeat(64)),
                null,
                "/Game/Props/Beacon",
                "static-mesh-import",
            )
        val import = recipe("beacon-import", "import").copy(native = native)
        val reimport =
            recipe("beacon-reimport", "reimport").copy(
                native = native.copy(prior = AssetInputReceipt("prior-beacon", "c".repeat(64))),
                prerequisites = listOf(prerequisite),
            )
        val convert = recipe("beacon-convert", "convert")
        val view =
            AssetView(
                asset,
                emptyList(),
                emptyList(),
                emptyList(),
                listOf(preview),
                emptyList(),
                recipes = listOf(reimport, convert, import, recipe("beacon-other", "review")),
            )
        val unavailable =
            target.copy(
                capabilities = target.capabilities.copy(unavailable = mapOf("assets.editor.open" to prerequisite)),
            )

        SargaClientComposition().use { clients ->
            val menus = EvidenceActionChoices(clients)
            val menu = menus.assetActions(view, unavailable).associateBy { it.id }
            assertEquals(
                setOf(
                    "asset.inspect",
                    "asset.preview",
                    "asset.source",
                    "asset.dependencies",
                    "asset.import",
                    "asset.reimport",
                    "asset.convert",
                    "asset.open-native",
                ),
                menu.keys,
            )
            assertTrue(
                menu.values.all {
                    it.candidates
                        .single()
                        .evidence
                        ?.ref == asset
                },
            )
            assertEquals(prerequisite, menu.getValue("asset.open-native").diagnostic)
            for (choice in listOf(import, reimport, convert)) {
                val matched = menu.getValue("asset.${choice.action}").candidates.single()
                assertEquals(choice, matched.evidence?.assetRecipe)
                assertEquals(choice.prerequisites.firstOrNull(), matched.diagnostic)
            }

            val withoutSource =
                view.copy(
                    asset = asset.copy(source = null),
                    previews = emptyList(),
                    recipes = emptyList(),
                )
            val supported =
                target.copy(
                    capabilities = target.capabilities.copy(available = setOf("assets.editor.open")),
                )
            val unlinked = menus.assetActions(withoutSource, supported).associateBy { it.id }
            assertEquals(setOf("asset.inspect", "asset.dependencies", "asset.open-native"), unlinked.keys)
            assertNull(unlinked.getValue("asset.open-native").diagnostic)
            val provenance = AssetProvenance(listOf(source.uri), emptyList(), emptyList(), emptyList(), true, true)
            val linked =
                menus
                    .assetActions(
                        withoutSource.copy(provenance = provenance),
                        supported,
                    ).associateBy { it.id }
            assertEquals(
                withoutSource.asset,
                linked
                    .getValue("asset.source")
                    .candidates
                    .single()
                    .evidence
                    ?.ref,
            )
            assertFalse("asset.preview" in linked)
        }
    }

    @Test
    fun restrictsSavedPackageEntriesToThePublishedRoleAndKeepsSdkPrerequisites() {
        val launch =
            LaunchArtefact(listOf(":course-play", ":course-menu"), listOf("client"), "development", "unreal-packaged")
        val packageRef = retained("Course.app", "sarga.artifact.uri", "course-package").copy(launch = launch)
        val game = GameTarget(":course", "client", "Mac", "arm64", "unreal-packaged", "course-macos-arm64")
        val published = PublishedGameTarget("unreal", "unreal-5.8.4-58902052", game)
        val supported =
            target.copy(
                capabilities = target.capabilities.copy(available = setOf("run.plan")),
                gameTarget = published,
            )
        val selection = candidate(supported).copy(evidence = ContextualEvidenceChoice(packageRef))
        val unavailable =
            Diagnostic(
                "UNREAL_DESTINATION_REQUIRED",
                "error",
                "Select an installed desktop destination.",
                null,
                null,
                null,
            )
        val gated = supported.copy(capabilities = CapabilitySet(emptySet(), mapOf("run.plan" to unavailable), "graph"))

        SargaClientComposition().use { clients ->
            val menus = EvidenceActionChoices(clients)
            val offered = menus.savedLaunchChoices(packageRef, supported, selection)
            assertEquals(launch.entries, offered.map { it.entryId })
            assertTrue(offered.all { it.target == targetRef && it.role == "client" && it.evidence?.ref == packageRef })
            assertTrue(offered.all { it.diagnostic == null })
            assertEquals(
                offered.map { it.copy(diagnostic = unavailable) },
                menus.savedLaunchChoices(packageRef, gated, selection),
            )

            val cases =
                listOf(
                    supported.copy(gameTarget = published.copy(target = game.copy(role = "editor"))) to packageRef,
                    supported to packageRef.copy(launch = launch.copy(entries = emptyList())),
                )
            for ((owner, ref) in cases) {
                val rejected = menus.savedLaunchChoices(ref, owner, selection).single()
                assertNull(rejected.role)
                assertNull(rejected.entryId)
                assertEquals("actions.prerequisite", rejected.diagnostic?.code)
            }

            val legacy = menus.savedLaunchChoices(packageRef, supported.copy(gameTarget = null), selection).single()
            assertNull(legacy.role)
            assertNull(legacy.entryId)
            assertNull(legacy.diagnostic)
        }
    }

    private fun retained(
        name: String,
        format: String,
        id: String,
    ): ArtefactRef =
        ArtefactRef(
            workspace.root.resolve("build/$name"),
            format,
            "a".repeat(64),
            targetRef,
            "course",
            null,
            receiptId = id,
        )

    private fun recipe(
        id: String,
        action: String,
    ): AssetRecipe =
        AssetRecipe(
            id,
            "beacon-review",
            action,
            "unreal-editor",
            "course",
            emptyList(),
            emptyList(),
            emptyMap(),
            emptyList(),
        )
}
