package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackState
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

class StandalonePresentationIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun opensTheAuthoredBoardAndInvalidatesItsPlaybackAfterClosingTheHost() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val summary = boards(route, project)
            val opened = route.open(summary).verified()
            val board = checkNotNull(opened.presentationBoard)
            val timing = checkNotNull(opened.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            assertEquals(240L, timeline.clock.ticksPerSecond)
            assertEquals(18L, timeline.range.endExclusive)
            assertEquals(listOf("wide"), opened.shots.map { it.id })
            assertEquals(
                StoryboardTickRange(6, 12),
                route.resolveTimeline(PresentationTimelineQuery(timing, StoryboardTickRange(6, 12))).verified().window,
            )

            val panel = route.open(board.copy(entryId = "wide")).verified()
            assertNotNull(route.openView(PresentationViewSelection(checkNotNull(panel.presentationBoard))).verified().viewUri)
            val binding = route.nativeBindings(checkNotNull(panel.presentationBoard)).verified().getValue("unreal.game.animatic")
            assertEquals("src/main/storyboards/arrival/storyboard.yaml", binding.document.path)
            assertEquals(panel.presentationBoard?.entryRevision, binding.entries.single().entryRevision)

            val view = route.openView(PresentationViewSelection(board, timing, timeline.timelineDigest)).verified()
            val snapshot = checkNotNull(view.playback)
            val sought = route.controlPlayback(PresentationPlaybackRequest(
                snapshot.ref, PresentationPlaybackCommand.Seek(9), snapshot.stateRevision,
            )).verified()
            assertEquals(9L, sought.tick)
            assertNotEquals(snapshot.stateRevision, sought.stateRevision)
            assertEquals(
                "PLAYBACK_STATE_STALE",
                route.controlPlayback(
                    PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Seek(8), snapshot.stateRevision),
                ).failureCode(),
            )
            val loop = StoryboardTickRange(0, 15)
            val looping = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.SetLoop(loop), sought.stateRevision),
            ).verified()
            assertEquals(loop, looping.loop)
            val cleared = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.ClearLoop, looping.stateRevision),
            ).verified()
            assertEquals(null, cleared.loop)
            val current = route.controlPlayback(
                PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot),
            ).verified()
            assertEquals(cleared.stateRevision, current.stateRevision)
            adapter.close(project)
            val stale = route.controlPlayback(PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot))
            assertEquals("OWNER_EXPIRED", assertInstanceOf(Result.Failure::class.java, stale).diagnostics.single().code)
        }
    }

    @Test
    fun reopensTheReviewedAnimaticInAFreshStandaloneHost() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val board = route.open(boards(route, project)).verified()
            val timing = checkNotNull(board.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val selection = PresentationExportSelection(
                timing, timeline.timelineDigest, timeline.range,
                PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null),
                "build/presentation/animatics/arrival.mp4",
            )
            val plan = route.exportPlan(selection).verified()
            val review = PresentationExportReview(
                plan, ActionGrant(project, "export-animatic", true, plan.planRevision, "Export Arrival"),
            )
            val untrusted = review.copy(grant = review.grant.copy(trusted = false))
            val rejected = route.export(untrusted).events().use { records -> records.toList().last().terminal }
            assertEquals("PRESENTATION_RESPONSE_INVALID", checkNotNull(rejected).failureCode())
            assertTrue(Files.notExists(Path.of(project.root).resolve(plan.destination)))
            val terminal = route.export(review).events().use { records ->
                records.toList().last().terminal
            }
            val receipt = checkNotNull(terminal).verified()
            assertEquals(StoryboardReceiptOwner.PRESENTATION, receipt.ownerKind)
            assertTrueFile(project, plan.destination)
            val output = Path.of(project.root).resolve(plan.destination)
            val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(output))
            assertEquals(HexFormat.of().formatHex(digest), receipt.digest)
            adapter.close(project)
            val reopened = route.openReceipt(project, receipt).verified()
            assertEquals(receipt, reopened.receipt)
            assertEquals("current", reopened.availability)
            assertNotNull(reopened.viewUri)
            val scopedTarget = TargetRef(project, ":", "main", "unselected", "arrival-graph", SourceDialect.KOTLIN)
            assertEquals("PRESENTATION_RESPONSE_INVALID", adapter.openStoryboardSdkReceipt(scopedTarget, receipt).failureCode())
            assertEquals(
                "PRESENTATION_RESPONSE_INVALID",
                route.openReceipt(project, receipt.copy(ownerKind = StoryboardReceiptOwner.SDK)).failureCode(),
            )
            val other = project.copy(root = Files.createDirectory(temp.resolve("other")).toUri())
            assertEquals("PRESENTATION_RESPONSE_INVALID", route.openReceipt(other, receipt).failureCode())
        }
    }

    @Test
    fun refusesToSubstituteAnActiveHostForAnUninstalledWorkspaceLock() {
        val project = workshop()
        val lock = Files.createDirectories(temp.resolve("gradle")).resolve("presentation.lock.json")
        val missing = "a".repeat(64)
        Files.writeString(lock, """
            {"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
             "version":"99.0.0-missing","manifestSha256":"$missing"}
        """.trimIndent())

        SargaSdkAdapter().use { adapter ->
            val facts = adapter.presentationInstallation(project).verified()
            assertEquals("99.0.0-missing", facts.version)
            assertEquals(missing, facts.manifestDigest)
            assertEquals(false, facts.available)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", adapter.presentationStoryboards.boards(project, null).failureCode())
            Files.writeString(lock, Files.readString(lock).replace(missing, "malformed"))
            assertEquals("PRESENTATION_PIN_INVALID", adapter.presentationInstallation(project).failureCode())
            assertEquals("PRESENTATION_PIN_INVALID", adapter.presentationStoryboards.boards(project, null).failureCode())
        }
    }

    @Test
    fun keepsCatalogueBoardSelectionAndHostRevisionTogether() {
        val project = workshop()
        SargaSdkAdapter().use { adapter ->
            val route = adapter.presentationStoryboards
            val selection = boards(route, project)
            val facts = adapter.presentationInstallation(project).verified()
            assertEquals(selection.session.presentationRevision, facts.version)
            assertEquals(selection.session.manifestDigest, facts.manifestDigest)
            assertTrue(facts.available)
            assertEquals("STORYBOARD_NOT_FOUND", route.open(selection.copy(boardId = "workshop/design/missing/1.0")).failureCode())
            adapter.close(project)
            val fresh = boards(route, project)
            assertNotEquals(selection.session.hostGeneration, fresh.session.hostGeneration)
            assertEquals(selection.boardId, fresh.boardId)
            assertEquals("OWNER_EXPIRED", route.open(selection).failureCode())
            assertEquals("Arrival", route.open(fresh).verified().title)
        }
    }

    @Test
    fun readsExactBoardPagesAndTheAuthoredPanelFromTheStandaloneProcess() {
        val project = workshop()
        val document = Path.of(project.root).resolve("src/main/storyboards/arrival/storyboard.yaml")
        Files.writeString(
            document,
            Files
                .readString(document)
                .replace("panels:", "groups: [{id: approach, title: Approach, description: Arrival sequence}]\npanels:")
                .replace("id: wide, image:", "id: wide, group: approach, caption: Wide arrival, image:"),
        )

        PresentationHost.start(project, application(project)).use { host ->
            val records = PresentationStoryboardRecords(host.ref)
            val catalogue = records.catalogue(host.query("storyboards.query", emptyMap()).verified())
            val summary = catalogue.items.single()
            val selection = checkNotNull(summary.presentationBoard)
            assertEquals("workshop/design/arrival/1.0", selection.boardId)
            assertEquals(document.toUri(), summary.board.uri)
            val first = host.query("storyboards.query", selection.wire() + ("limit" to 1)).verified()
            val cursor = checkNotNull(first.storyboardCursor())
            val second =
                host
                    .query(
                        "storyboards.query",
                        selection.wire() + mapOf("limit" to 1, "cursor" to cursor),
                        first.requiredText("revision"),
                    ).verified()
            val board = records.board(selection, summary, listOf(first, second))
            assertEquals(listOf("approach"), board.groups.map { it.id })
            assertEquals(listOf("wide"), board.groups.single().entries)
            assertEquals("Arrival sequence", board.groups.single().description)
            assertEquals("Wide arrival", board.shots.single().title)
            val exact = checkNotNull(board.presentationBoard)
            val request = exact.wire() + ("entryId" to "wide")
            val panel =
                records.board(
                    exact.copy(entryId = "wide"),
                    summary,
                    listOf(host.query("storyboards.query", request, exact.boardRevision).verified()),
                )
            assertEquals("wide", panel.presentationBoard?.entryId)
            assertNotNull(panel.presentationBoard?.entryRevision)
            val image =
                panel.shots
                    .single()
                    .media
                    .single()
            HttpClient.newHttpClient().use { client ->
                val response =
                    client.send(
                        HttpRequest.newBuilder(image.uri).timeout(Duration.ofSeconds(5)).build(),
                        HttpResponse.BodyHandlers.ofByteArray(),
                    )
                assertEquals(200, response.statusCode())
                assertArrayEquals(Files.readAllBytes(document.parent.resolve("media/arrival.png")), response.body())
            }
            val binding = host.query("storyboards.native.bindings", request, exact.boardRevision).verified()
            val authored = records.binding(binding.items("items").single().required("boardBinding"))
            assertEquals(panel.presentationBoard?.entryRevision, authored.entries.single().entryRevision)
            assertEquals(exact.sourceDigest, authored.document.pin.sha256)

            val stale = host.query("storyboards.query", selection.wire() + mapOf("limit" to 2, "cursor" to cursor))
            assertEquals("CURSOR_EXPIRED", stale.failureCode())
            val missing = host.query("storyboards.query", exact.wire() + ("entryId" to "missing"), exact.boardRevision)
            assertEquals("STORYBOARD_ENTRY_NOT_FOUND", missing.failureCode())
        }
    }

    @Test
    fun observesTheReviewedExportAndReopensItsReceiptThroughTheRealProcess() {
        val project = workshop()
        val release = application(project)
        val output = "build/presentation/animatics/arrival.mp4"
        val receipt =
            PresentationHost.start(project, release).use { host ->
                val records = PresentationStoryboardRecords(host.ref)
                val summary = records.catalogue(host.query("storyboards.query", emptyMap()).verified()).items.single()
                val selected = checkNotNull(summary.presentationBoard)
                val board =
                    records.board(
                        selected,
                        summary,
                        listOf(host.query("storyboards.query", selected.wire()).verified()),
                    )
                val timing = checkNotNull(board.presentationTiming)
                val timelineReply =
                    host
                        .query(
                            "storyboards.timeline.resolve",
                            mapOf("selection" to timing.wire()),
                            timing.timingRevision,
                        ).verified()
                val timeline = records.timeline(timing, timelineReply)
                assertEquals(StoryboardTickRange(0, 18), timeline.range)
                val exact = timing.board
                val choice =
                    mapOf(
                        "timelineDigest" to timeline.timelineDigest,
                        "destination" to output,
                        "window" to timeline.range.wire(),
                        "encoding" to
                            mapOf(
                                "container" to "mp4",
                                "videoCodec" to "av1",
                                "width" to 64,
                                "height" to 64,
                                "frameRate" to mapOf("numerator" to 24, "denominator" to 1),
                            ),
                    )
                val actions =
                    host
                        .query(
                            "storyboards.actions.list",
                            exact.wire() + ("exportSelection" to choice),
                            exact.boardRevision,
                        ).verified()
                val plan = actions.items("items").single().required("reviewPlan")
                assertEquals(output, plan.required("selection").requiredText("destination"))
                val pin =
                    mapOf("planId" to plan.requiredText("planId"), "planRevision" to plan.requiredText("planRevision"))
                val approval = host.query("review.approve", pin).verified()
                val review = pin + ("authorizationRef" to approval.requiredText("authorizationRef"))
                val admitted =
                    host
                        .query(
                            "storyboards.produce",
                            mapOf("actionId" to "export-animatic", "review" to review),
                            accepted = true,
                        ).verified()
                val reference =
                    listOf("hostKind", "hostGeneration", "operationId", "admittedRevision")
                        .associateWith(admitted::requiredText)
                assertEquals(host.ref.hostGeneration, reference["hostGeneration"])
                val frames = mutableListOf<JsonNode>()
                val terminal = host.observe(reference, frames::add).verified()
                assertEquals(reference["operationId"], frames.first().required("operation").requiredText("operationId"))
                assertTrue(frames.drop(1).all { it.requiredText("type") == "event" })
                assertTrue(frames.size > 1)
                assertEquals("ok", terminal.requiredText("status"))
                val encoding = PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null)
                val reviewed =
                    PresentationExportPlan(
                        PresentationExportSelection(timing, timeline.timelineDigest, timeline.range, encoding, output),
                        pin.getValue("planId"),
                        pin.getValue("planRevision"),
                        plan.required("selection").requiredText("inputDigest"),
                        output,
                        null,
                        timeline.clock,
                    )
                val operationId = reference.getValue("operationId")
                val published = records.exportedReceipt(reviewed, operationId, terminal)
                val wrongFields =
                    mapOf(
                        "operationId" to "earlier-export",
                        "boardId" to "workshop/design/earlier/1.0",
                        "boardRevision" to "a".repeat(64),
                        "timelineDigest" to "a".repeat(64),
                        "inputDigest" to "a".repeat(64),
                        "receiptId" to "earlier-receipt",
                        "uri" to
                            Path
                                .of(project.root)
                                .resolve("earlier.mp4")
                                .toUri()
                                .toASCIIString(),
                    )
                for ((field, value) in wrongFields) {
                    val altered = terminal.deepCopy<ObjectNode>()
                    (altered.items("receipts").single() as ObjectNode).put(field, value)
                    assertThrows<IllegalArgumentException>(
                        field,
                    ) { records.exportedReceipt(reviewed, operationId, altered) }
                }
                val changedFields =
                    listOf(
                        "clock" to "ticksPerSecond",
                        "selectedRange" to "endExclusive",
                        "encoding" to "width",
                    )
                for ((objectName, field) in changedFields) {
                    val altered = terminal.deepCopy<ObjectNode>()
                    val nested = altered.items("receipts").single().required(objectName) as ObjectNode
                    nested.put(field, nested.required(field).intValue() + 1)
                    assertThrows<IllegalArgumentException>(objectName) {
                        records.exportedReceipt(reviewed, operationId, altered)
                    }
                }
                val foreign = terminal.deepCopy<ObjectNode>()
                (foreign.required("result").required("receipt") as ObjectNode).put("ownerKind", "sdk")
                (foreign.items("receipts").single() as ObjectNode).put("ownerKind", "sdk")
                assertThrows<IllegalArgumentException> { records.exportedReceipt(reviewed, operationId, foreign) }
                published
            }
        assertEquals(StoryboardReceiptOwner.PRESENTATION, receipt.ownerKind)
        val file = Path.of(project.root).resolve(output)
        assertTrue(Files.size(file) > 0)
        assertEquals(artefactDigest(file), receipt.digest)
        PresentationHost.start(project, release).use { host ->
            val pin = mapOf("ownerKind" to "presentation", "receiptId" to receipt.receiptId, "digest" to receipt.digest)
            val opened = host.query("receipts.open", mapOf("receipt" to pin)).verified()
            assertEquals(receipt, PresentationStoryboardRecords(host.ref).receipt(opened.required("receipt")))
            assertEquals("current", opened.requiredText("availability"))
            assertEquals(
                "RECEIPT_SCOPE_MISMATCH",
                host
                    .query(
                        "receipts.open",
                        mapOf("receipt" to pin + ("ownerKind" to "sdk")),
                    ).failureCode(),
            )
        }
    }

    @Test
    fun validatesTheTransportAndKeepsTheHostAvailableAfterRejectedRequests() {
        val project = workshop()
        val release = application(project)
        val host = PresentationHost.start(project, release)
        host.use {
            assertTrue(host.isAlive)
            assertEquals(
                "PRESENTATION_REQUEST_FAILED",
                host.query("storyboards.query", mapOf("cursor" to "a".repeat(4 * 1024 * 1024))).failureCode(),
            )
            val invalidObservation = host.observe(emptyMap()) { error("An invalid operation cannot emit events.") }
            assertEquals("MALFORMED_REQUEST", invalidObservation.failureCode())
            assertTrue(
                host.query("capabilities.list", emptyMap()).verified().items("features").any {
                    it.asText() == "storyboardDocuments/1"
                },
            )
        }
        assertFalse(host.isAlive)
        assertEquals("PRESENTATION_REQUEST_FAILED", host.query("storyboards.query", emptyMap()).failureCode())

        val wrongVersion = release.copy(selection = release.selection.copy(version = "9.0.0"))
        assertThrows<IllegalArgumentException> { PresentationHost.start(project, wrongVersion).close() }
    }

    @Test
    fun replacesAnEndedSessionAndRechecksThePinnedReleaseBeforeReportingAvailability() {
        val project = workshop()
        val release = application(project)
        var available = true
        writeLock(project, release.selection)

        PresentationBindings(resolveRelease = { pin ->
            if (available && pin == release.selection) Result.success(release) else missingRelease(pin)
        }).use { binding ->
            val first = binding.open(project).verified()
            assertEquals(first.ref, binding.open(project).verified().ref)
            assertTrue(binding.inspect(project).verified().available)
            first.close()
            available = false
            assertFalse(binding.inspect(project).verified().available)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", binding.open(project).failureCode())

            available = true
            val reopened = binding.open(project).verified()
            assertNotEquals(first.ref.hostGeneration, reopened.ref.hostGeneration)
            assertEquals("OWNER_EXPIRED", binding.bound(first.ref).failureCode())

            val newerWorkspace = project.copy(revision = project.revision + 1)
            val renewed = binding.open(newerWorkspace).verified()
            assertEquals(newerWorkspace, renewed.ref.workspace)
            assertFalse(reopened.isAlive)

            val unavailable = release.selection.copy(manifestDigest = "0".repeat(64))
            writeLock(project, unavailable)
            val facts = binding.inspect(newerWorkspace).verified()
            assertEquals(unavailable.manifestDigest, facts.manifestDigest)
            assertFalse(facts.available)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", binding.open(newerWorkspace).failureCode())
            assertFalse(renewed.isAlive)
        }
    }

    @Test
    fun keepsOtherWorkspacesRunningWhenAWorkspaceLockBecomesInvalid() {
        val project = workshop()
        val release = application(project)
        val otherDirectory = Files.createDirectory(temp.resolve("other-workspace"))
        val sameIdElsewhere = project.copy(root = otherDirectory.toUri())
        val sameDirectoryOtherId = project.copy(id = "arrival-second-window")
        val lock = Path.of(project.root).resolve("gradle/presentation.lock.json")
        writeLock(project, release.selection)
        writeLock(sameIdElsewhere, release.selection)

        PresentationBindings(resolveRelease = { pin ->
            if (pin == release.selection) Result.success(release) else missingRelease(pin)
        }).use { binding ->
            val first = binding.open(project).verified()
            val elsewhere = binding.open(sameIdElsewhere).verified()
            val otherWindow = binding.open(sameDirectoryOtherId).verified()

            Files.writeString(lock, "{}")
            assertEquals("PRESENTATION_PIN_INVALID", binding.inspect(project).failureCode())
            assertEquals("PRESENTATION_PIN_INVALID", binding.open(project).failureCode())
            assertFalse(first.isAlive)
            assertTrue(otherWindow.isAlive)
            assertTrue(elsewhere.isAlive)
            assertEquals(elsewhere.ref, binding.open(sameIdElsewhere).verified().ref)

            writeLock(project, release.selection)
            val reopened = binding.open(project).verified()
            assertNotEquals(first.ref.hostGeneration, reopened.ref.hostGeneration)
            assertEquals("OWNER_EXPIRED", binding.bound(first.ref).failureCode())
            assertEquals(otherWindow.ref, binding.open(sameDirectoryOtherId).verified().ref)
        }
    }

    @Test
    fun rejectsADamagedInstallReceiptAndReportsTheLockedReleaseAsMissingAfterRemoval() {
        val project = workshop()
        val release = application(project)
        writeLock(project, release.selection)
        val store = temp.resolve("presentation-store")
        val selected =
            store
                .resolve(
                    "releases",
                ).resolve(release.selection.version)
                .resolve(release.selection.manifestDigest)
        val receipt = Files.createDirectories(selected).resolve("presentation-install.json")
        Files.writeString(receipt, "{")
        val installer = PresentationInstallation(mapOf("SARGA_PRESENTATION_HOME" to store.toString()))

        PresentationBindings(installer).use { binding ->
            assertEquals("PRESENTATION_PIN_INVALID", binding.inspect(project).failureCode())
            assertEquals("PRESENTATION_PIN_INVALID", binding.open(project).failureCode())
            Files.delete(receipt)
            val facts = binding.inspect(project).verified()
            assertEquals(release.selection.manifestDigest, facts.manifestDigest)
            assertFalse(facts.available)
            assertEquals("PRESENTATION_PIN_NOT_INSTALLED", binding.open(project).failureCode())
        }
    }

    @Test
    fun routesStaticViewsAndExactBoardBindingsThroughTheStandaloneHost() {
        val project = workshop()
        val root = Path.of(project.root).resolve("src/main/storyboards")
        val library = root.resolve("library.yaml")
        Files.writeString(
            library,
            Files
                .readString(library)
                .lineSequence()
                .filterNot { "cover:" in it }
                .joinToString("\n"),
        )

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val selected = boards(route, project)
            assertEquals(
                "STORYBOARD_NOT_FOUND",
                route.open(selected.copy(boardId = "workshop/design/other/1.0")).failureCode(),
            )
            val board = checkNotNull(route.open(selected).verified().presentationBoard)
            assertEquals(
                "PRESENTATION_VIEW_UNAVAILABLE",
                route.openView(PresentationViewSelection(board)).failureCode(),
            )
            assertEquals("STORYBOARD_ENTRY_NOT_FOUND", route.open(board.copy(entryId = "unwritten")).failureCode())
            val panel = route.open(board.copy(entryId = "wide")).verified()
            val exactPanel = checkNotNull(panel.presentationBoard)
            val view = route.openView(PresentationViewSelection(exactPanel)).verified()
            assertEquals(exactPanel, view.board)
            assertEquals(null, view.playback)
            HttpClient.newHttpClient().use { client ->
                val response =
                    client.send(
                        HttpRequest.newBuilder(view.viewUri).timeout(Duration.ofSeconds(5)).build(),
                        HttpResponse.BodyHandlers.ofByteArray(),
                    )
                assertEquals(200, response.statusCode())
                assertArrayEquals(Files.readAllBytes(root.resolve("arrival/media/arrival.png")), response.body())
            }
            val action = route.nativeBindings(exactPanel).verified().getValue("unreal.game.animatic")
            assertEquals(exactPanel.sourceDigest, action.document.pin.sha256)
            assertEquals(exactPanel.entryRevision, action.entries.single().entryRevision)
            assertEquals(
                "PRESENTATION_RESPONSE_INVALID",
                route.nativeBindings(exactPanel.copy(sourceDigest = "f".repeat(64))).failureCode(),
            )
        }
    }

    @Test
    fun keepsTimelineContinuationBoundToTheSameAuthoredWindow() {
        val project = workshop()
        val document = Path.of(project.root).resolve("src/main/storyboards/arrival/storyboard.yaml")
        val panels = (1..55).map { "panel-$it" }
        val entries = panels.joinToString("\n") { "  - {id: $it, caption: Arrival $it}" }
        val holds = panels.joinToString("\n") { "    - {panel: $it, seconds: \"1/240\"}" }
        Files.writeString(
            document,
            "schemaVersion: 3\nmetadata: {id: arrival}\npanels:\n$entries\n" +
                "timing:\n  mode: timed\n  ticksPerSecond: 240\n  holds:\n$holds\n",
        )

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val opened = route.open(boards(route, project)).verified()
            val timing = checkNotNull(opened.presentationTiming)
            val window = StoryboardTickRange(0, 55)
            val first = route.resolveTimeline(PresentationTimelineQuery(timing, window)).verified()
            val cursor = checkNotNull(first.items.next)
            val next = route.resolveTimeline(PresentationTimelineQuery(timing, window, cursor)).verified()

            assertEquals(50, first.items.items.size)
            assertEquals(5, next.items.items.size)
            assertEquals(null, next.items.next)
            assertEquals(first.timelineDigest, next.timelineDigest)
            assertEquals(first.items.revision, next.items.revision)
            assertEquals(window, next.window)
            val kept =
                (first.items.items + next.items.items).map {
                    (it as PresentationTimelineItem.Entry).entryId
                }
            assertEquals(panels, kept)
            val otherWindow = StoryboardTickRange(1, 55)
            assertEquals(
                "CURSOR_EXPIRED",
                route.resolveTimeline(PresentationTimelineQuery(timing, otherWindow, cursor)).failureCode(),
            )
        }
    }

    @Test
    fun keepsTheBoardCoverDistinctFromAnAuthoredPanelWithoutAnImage() {
        val project = workshop()
        val folder = Path.of(project.root).resolve("src/main/storyboards/arrival")
        val document = folder.resolve("storyboard.yaml")
        Files.writeString(
            document,
            Files.readString(document).replace(
                "id: wide, image: media/arrival.png",
                "id: wide, caption: An unillustrated arrival",
            ),
        )

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val board = checkNotNull(route.open(boards(route, project)).verified().presentationBoard)
            val view = route.openView(PresentationViewSelection(board)).verified()
            assertEquals(board, view.board)
            assertEquals(null, view.playback)
            HttpClient.newHttpClient().use { client ->
                val response = client.send(
                    HttpRequest.newBuilder(view.viewUri).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofByteArray(),
                )
                assertEquals(200, response.statusCode())
                assertArrayEquals(Files.readAllBytes(folder.resolve("media/arrival.png")), response.body())
            }
            val panel = route.open(board.copy(entryId = "wide")).verified()
            assertTrue(panel.shots.single().media.isEmpty())
            val selection = PresentationViewSelection(checkNotNull(panel.presentationBoard))
            assertEquals("PRESENTATION_VIEW_UNAVAILABLE", route.openView(selection).failureCode())
            val native = route.nativeBindings(board).verified().getValue("unreal.game.animatic")
            assertEquals(listOf("wide"), native.entries.map { it.entryId })
            assertEquals(board.sourceDigest, native.document.pin.sha256)
        }
    }

    @Test
    fun routesRevisionBoundPlaybackControlsAndDisposesTheLease() {
        val project = workshop()
        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val current = route.open(boards(route, project)).verified()
            val timing = checkNotNull(current.presentationTiming)
            val window = StoryboardTickRange(6, 12)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing, window)).verified()
            assertEquals(window, timeline.window)
            val all = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val view = route.openView(PresentationViewSelection(timing.board, timing, all.timelineDigest, 4)).verified()
            val initial = checkNotNull(view.playback)
            assertEquals(4L, initial.tick)
            assertEquals(PresentationPlaybackState.PAUSED, initial.state)

            var snapshot = initial

            fun apply(command: PresentationPlaybackCommand) {
                snapshot =
                    route
                        .controlPlayback(
                            PresentationPlaybackRequest(snapshot.ref, command, snapshot.stateRevision),
                        ).verified()
            }

            apply(PresentationPlaybackCommand.Seek(9))
            assertEquals(9L, snapshot.tick)
            assertEquals(
                "PLAYBACK_STATE_STALE",
                route
                    .controlPlayback(
                        PresentationPlaybackRequest(
                            snapshot.ref,
                            PresentationPlaybackCommand.Step(true),
                            initial.stateRevision,
                        ),
                    ).failureCode(),
            )
            apply(PresentationPlaybackCommand.Step(false))
            assertEquals(0L, snapshot.tick)
            apply(PresentationPlaybackCommand.Step(true))
            assertEquals(0L, snapshot.tick)
            val loop = StoryboardTickRange(3, 12)
            apply(PresentationPlaybackCommand.SetLoop(loop))
            assertEquals(loop, snapshot.loop)
            assertEquals(3L, snapshot.tick)
            apply(PresentationPlaybackCommand.Play)
            assertTrue(
                snapshot.state in
                    setOf(
                        PresentationPlaybackState.WAITING_FOR_OUTPUT,
                        PresentationPlaybackState.PLAYING,
                    ),
            )
            apply(PresentationPlaybackCommand.Pause)
            assertEquals(PresentationPlaybackState.PAUSED, snapshot.state)
            apply(PresentationPlaybackCommand.ClearLoop)
            assertEquals(null, snapshot.loop)
            val currentState =
                route.controlPlayback(
                    PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot),
                )
            assertEquals(snapshot, currentState.verified())
            apply(PresentationPlaybackCommand.Close)
            assertEquals(PresentationPlaybackState.CLOSED, snapshot.state)
            assertEquals(
                "OWNER_EXPIRED",
                route
                    .controlPlayback(
                        PresentationPlaybackRequest(snapshot.ref, PresentationPlaybackCommand.Snapshot),
                    ).failureCode(),
            )
            binding.release(project)
            assertEquals("OWNER_EXPIRED", route.open(timing.board).failureCode())
        }
    }

    @Test
    fun approvesOnlyTheExactExportAndReopensTheSavedOutputInANewSession() {
        val project = workshop()
        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val board = route.open(boards(route, project)).verified()
            val timing = checkNotNull(board.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val output = "build/presentation/animatics/reviewed-arrival.mp4"
            val selection =
                PresentationExportSelection(
                    timing,
                    timeline.timelineDigest,
                    timeline.range,
                    PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null),
                    output,
                )
            val plan = route.exportPlan(selection).verified()
            assertEquals(output, plan.destination)
            assertEquals(null, plan.previousOutputDigest)
            val grant = ActionGrant(project, "export-animatic", true, plan.planRevision, "Export the reviewed Arrival")
            val changes =
                listOf(
                    grant.copy(trusted = false),
                    grant.copy(action = "open"),
                    grant.copy(selectionFingerprint = "different-plan"),
                    grant.copy(confirmation = ""),
                )
            val path = Path.of(project.root).resolve(output)
            for (changed in changes) {
                val rejected = route.export(PresentationExportReview(plan, changed)).events().use { it.toList().last() }
                assertEquals("PRESENTATION_RESPONSE_INVALID", checkNotNull(rejected.terminal).failureCode())
                assertTrue(Files.notExists(path))
            }

            val events = route.export(PresentationExportReview(plan, grant)).events().use { it.toList() }
            assertTrue(events.any { it.phase == OperationPhase.RUNNING })
            assertEquals(OperationPhase.COMPLETED, events.last().phase)
            val receipt = checkNotNull(events.last().terminal).verified()
            assertEquals(StoryboardReceiptOwner.PRESENTATION, receipt.ownerKind)
            assertEquals(artefactDigest(path), receipt.digest)
            assertEquals(receipt.digest, route.exportPlan(selection).verified().previousOutputDigest)
            binding.release(project)
            val reopened = route.openReceipt(project, receipt).verified()
            assertEquals("current", reopened.availability)
            assertNotNull(reopened.viewUri)
            assertEquals(
                "RECEIPT_DIGEST_MISMATCH",
                route.openReceipt(project, receipt.copy(digest = "0".repeat(64))).failureCode(),
            )
            Files.writeString(path, "modified export")
            val changed = route.openReceipt(project, receipt).verified()
            assertEquals("stale", changed.availability)
            assertEquals(null, changed.viewUri)
            Files.delete(path)
            assertEquals("missing", route.openReceipt(project, receipt).verified().availability)
        }
    }

    @Test
    fun combinesConsecutivePagesOfAnAuthoredBoardAndRejectsAnOldRevision() {
        val project = workshop()
        val document = Path.of(project.root).resolve("src/main/storyboards/arrival/storyboard.yaml")
        val panelIds = (1..53).map { "arrival-beat-$it" }
        val panels = panelIds.joinToString("\n") { "  - {id: $it, caption: $it}" }
        Files.writeString(document, "schemaVersion: 3\nmetadata: {id: arrival}\npanels:\n$panels\n")
        val library = document.parent.parent.resolve("library.yaml")
        val entries = Files.readString(library).lineSequence().filterNot { "cover:" in it }
        Files.writeString(library, entries.joinToString("\n"))

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val selected = boards(route, project)
            val opened = route.open(selected).verified()
            val board = checkNotNull(opened.presentationBoard)
            assertEquals(panelIds, opened.shots.map { it.id })
            assertEquals(null, opened.presentationTiming)
            assertEquals(
                panelIds.last(),
                route
                    .open(board.copy(entryId = panelIds.last()))
                    .verified()
                    .shots
                    .single()
                    .id,
            )
            Files.writeString(
                document,
                Files.readString(document).replace("caption: arrival-beat-53", "caption: Final frame"),
            )
            assertEquals("STORYBOARD_TIMING_STALE", route.open(board).failureCode())
            val refreshed = route.open(boards(route, project)).verified()
            assertEquals("Final frame", refreshed.shots.last().title)
            assertNotEquals(board.boardRevision, refreshed.presentationBoard?.boardRevision)
        }
    }

    @Test
    fun refusesToReplaceAnAnimaticWhenTheDestinationOrAuthoredMediaChangesAfterReview() {
        val project = workshop()
        val workspace = Path.of(project.root)
        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val opened = route.open(boards(route, project)).verified()
            val timing = checkNotNull(opened.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val output = "build/presentation/animatics/reviewed-arrival.mp4"
            val selection =
                PresentationExportSelection(
                    timing,
                    timeline.timelineDigest,
                    timeline.range,
                    PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, null, null),
                    output,
                )
            assertEquals(
                "STORYBOARD_TIMING_STALE",
                route.exportPlan(selection.copy(timelineDigest = "0".repeat(64))).failureCode(),
            )
            val path = workspace.resolve(output)
            val approved = route.exportPlan(selection).verified()

            fun submit(plan: PresentationExportPlan): Result<*> {
                val grant = ActionGrant(project, "export-animatic", true, plan.planRevision, "Review Arrival")
                val events = route.export(PresentationExportReview(plan, grant)).events().use { it.toList() }
                assertEquals(OperationPhase.FAILED, events.last().phase)
                return checkNotNull(events.last().terminal)
            }

            Files.createDirectories(path.parent)
            Files.writeString(path, "Retained animation")
            val original = artefactDigest(path)
            assertEquals("EXPORT_DESTINATION_STALE", submit(approved).failureCode())
            assertEquals(original, artefactDigest(path))
            assertEquals("EXPORT_REVIEW_STALE", submit(approved).failureCode())

            val refreshed = route.exportPlan(selection).verified()
            assertEquals(original, refreshed.previousOutputDigest)
            val still = workspace.resolve("src/main/storyboards/arrival/media/arrival.png")
            val updated = ImageIO.read(still.toFile())
            updated.setRGB(0, 0, 0xc42239)
            check(ImageIO.write(updated, "png", still.toFile()))
            assertEquals("STORYBOARD_TIMING_STALE", submit(refreshed).failureCode())
            assertEquals(original, artefactDigest(path))
        }
    }

    @Test
    fun resolvesAnAuthoredBoardOnTheNextCataloguePageAndRejectsTheExpiredCursor() {
        val project = workshop()
        val catalogue = Path.of(project.root).resolve("src/main/storyboards")
        val library = catalogue.resolve("library.yaml")
        val original = Files.readString(library)
        val added =
            (1..52).joinToString("\n") { number ->
                val id = "board-${number.toString().padStart(2, '0')}"
                val directory = Files.createDirectory(catalogue.resolve(id))
                Files.writeString(
                    directory.resolve("storyboard.yaml"),
                    "schemaVersion: 3\nmetadata: {id: $id}\npanels: [{id: overview, caption: Review $number}]\n",
                )
                """
                - moduleId: design
                  id: $id
                  version: "1.0"
                  title: Review $number
                  subject: {namespace: workshop, id: $id, version: "1.0"}
                  type: technical-design
                  aspect: design
                  document: $id/storyboard.yaml
                """.trimIndent().prependIndent("  ")
            }
        Files.writeString(library, "$original\n$added\n")

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val first = route.boards(project, null).verified()
            val cursor = checkNotNull(first.next)
            val next = route.boards(project, cursor).verified()
            assertEquals(53, first.items.size + next.items.size)
            assertEquals(null, next.next)
            val selected = checkNotNull(next.items.last().presentationBoard)
            assertTrue(first.items.none { it.presentationBoard?.boardId == selected.boardId })
            val board = route.open(selected).verified()
            assertEquals(next.items.last().title, board.title)
            assertEquals(listOf("overview"), board.shots.map { it.id })
            val exact = checkNotNull(board.presentationBoard)
            assertTrue(route.nativeBindings(exact).verified().isEmpty())

            Files.writeString(library, Files.readString(library).replace("title: Review 52", "title: Final Review"))
            assertEquals("CURSOR_EXPIRED", route.boards(project, cursor).failureCode())
            val refreshed = route.boards(project, null).verified()
            assertNotEquals(first.revision, refreshed.revision)
        }
    }

    @Test
    fun keepsTheResolvedAudioCueAndItsEncodingInThePublishedAnimatic() {
        val project = workshop()
        val directory = Path.of(project.root).resolve("src/main/storyboards/arrival")
        val document = directory.resolve("storyboard.yaml")
        Files.writeString(
            document,
            Files.readString(document) + "\n" +
                """
                tracks:
                  - {id: narration, kind: audio, gain: 0.8}
                cues:
                  - {id: greeting, panel: wide, track: narration, audio: media/greeting.wav, durationSeconds: "1/20", gain: 0.5}
                """.trimIndent().prependIndent("  ") + "\n",
        )
        val samples = 4800
        val pcm = ByteBuffer.allocate(samples * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        repeat(samples) { frame -> pcm.putShort((if (frame % 96 < 48) 1200 else -1200).toShort()) }
        val format = AudioFormat(48_000f, 16, 1, true, false)
        AudioInputStream(ByteArrayInputStream(pcm.array()), format, samples.toLong()).use { audio ->
            assertTrue(
                AudioSystem.write(audio, AudioFileFormat.Type.WAVE, directory.resolve("media/greeting.wav").toFile()) >
                    0,
            )
        }

        isolatedBindings(project).use { binding ->
            val route = RoutedPresentationStoryboards(binding)
            val board = route.open(boards(route, project)).verified()
            val timing = checkNotNull(board.presentationTiming)
            val timeline = route.resolveTimeline(PresentationTimelineQuery(timing)).verified()
            val cue =
                timeline.items.items
                    .filterIsInstance<PresentationTimelineItem.Cue>()
                    .single()
            assertEquals("greeting", cue.position.cueId)
            assertEquals(12L, cue.position.durationTicks)
            val view =
                route
                    .openView(
                        PresentationViewSelection(timing.board, timing, timeline.timelineDigest, 4),
                    ).verified()
            val active = checkNotNull(view.playback).activeCues.single()
            assertEquals("greeting", active.cueId)
            assertEquals(4L, active.sourceTick)
            assertEquals(0.4, active.effectiveGain, 0.00001)

            val encoding = PresentationExportEncoding("mp4", "av1", 64, 64, 24, 1, "aac", 48_000)
            val output = "build/presentation/animatics/arrival-with-greeting.mp4"
            val plan =
                route
                    .exportPlan(
                        PresentationExportSelection(timing, timeline.timelineDigest, timeline.range, encoding, output),
                    ).verified()
            val review =
                PresentationExportReview(
                    plan,
                    ActionGrant(project, "export-animatic", true, plan.planRevision, "Export Arrival with narration"),
                )
            val events = route.export(review).events().use { it.toList() }
            val receipt = checkNotNull(events.last().terminal).verified()
            val pin = mapOf("ownerKind" to "presentation", "receiptId" to receipt.receiptId, "digest" to receipt.digest)
            val opened =
                binding
                    .open(project)
                    .verified()
                    .query("receipts.open", mapOf("receipt" to pin))
                    .verified()
            val published = opened.required("receipt")
            assertEquals(sdkIdeJson.valueToTree<JsonNode>(encoding.wire()), published.required("encoding"))
            assertEquals(published.long("frameCount") * 2000, published.long("audioSampleCount"))
            assertTrue(published.long("audioSampleCount") > 0)
        }
    }

    @Test
    fun refusesBoardRecordsThatLoseTheReviewedDocumentOrEntryIdentity() {
        val project = workshop()
        PresentationHost.start(project, application(project)).use { host ->
            val records = PresentationStoryboardRecords(host.ref)
            val summary = records.catalogue(host.query("storyboards.query", emptyMap()).verified()).items.single()
            val selected = checkNotNull(summary.presentationBoard)
            val page = host.query("storyboards.query", selected.wire()).verified()
            val current = checkNotNull(records.board(selected, summary, listOf(page)).presentationBoard)
            val wrongHeader = page.deepCopy<ObjectNode>()
            (wrongHeader.required("board") as ObjectNode).put("title", "A different board header")
            assertThrows<IllegalArgumentException> { records.board(current, summary, listOf(page, wrongHeader)) }

            val wrongRevision = page.deepCopy<ObjectNode>().put("revision", "d".repeat(64))
            assertThrows<IllegalArgumentException> { records.board(current, summary, listOf(page, wrongRevision)) }
            assertThrows<IllegalArgumentException> {
                records.board(current.copy(boardRevision = "d".repeat(64)), summary, listOf(page))
            }
            assertThrows<IllegalArgumentException> {
                records.board(current.copy(sourceDigest = "d".repeat(64)), summary, listOf(page))
            }

            val entry = current.copy(entryId = "wide")
            val panel =
                host
                    .query(
                        "storyboards.query",
                        entry.wire() + ("entryId" to "wide"),
                        entry.boardRevision,
                    ).verified()
            assertEquals(
                "wide",
                records
                    .board(entry, summary, listOf(panel))
                    .shots
                    .single()
                    .id,
            )
            assertThrows<IllegalArgumentException> {
                records.board(entry.copy(entryId = "different-panel"), summary, listOf(panel))
            }
            assertThrows<IllegalArgumentException> {
                records.board(entry.copy(entryRevision = "d".repeat(64)), summary, listOf(panel))
            }
            val external = panel.deepCopy<ObjectNode>()
            (external.items("items").single() as ObjectNode).put("imageUri", "http://example.invalid:8311/frame")
            assertThrows<IllegalArgumentException> { records.board(entry, summary, listOf(external)) }
        }
    }

    @Test
    fun rejectsChangedTimelineAndPlaybackPinsInRealHostRecords() {
        val project = workshop()
        PresentationHost.start(project, application(project)).use { host ->
            val records = PresentationStoryboardRecords(host.ref)
            val summary = records.catalogue(host.query("storyboards.query", emptyMap()).verified()).items.single()
            val selected = checkNotNull(summary.presentationBoard)
            val page = host.query("storyboards.query", selected.wire()).verified()
            val timing = checkNotNull(records.board(selected, summary, listOf(page)).presentationTiming)
            val request = mapOf("selection" to timing.wire())
            val reply = host.query("storyboards.timeline.resolve", request, timing.timingRevision).verified()
            val timeline = records.timeline(timing, reply)
            for (field in listOf("boardId", "boardRevision", "sourceDigest", "timingRevision")) {
                val changed = reply.deepCopy<ObjectNode>()
                (changed.required("selection") as ObjectNode).put(field, "e".repeat(64))
                assertThrows<IllegalArgumentException>(field) { records.timeline(timing, changed) }
            }
            val unknownItem = reply.deepCopy<ObjectNode>()
            (unknownItem.items("items").first() as ObjectNode).put("kind", "unexpected-timeline-item")
            assertThrows<IllegalStateException> { records.timeline(timing, unknownItem) }

            val view =
                host
                    .query(
                        "storyboards.playback.open",
                        request + ("timelineDigest" to timeline.timelineDigest),
                        timing.timingRevision,
                    ).verified()
            val snapshot = view.required("snapshot")
            assertEquals(PresentationPlaybackState.PAUSED, records.playback(timing.board, snapshot).state)
            for (field in listOf("hostKind", "hostGeneration", "boardId", "boardRevision")) {
                val changed = snapshot.deepCopy<ObjectNode>()
                (changed.required("playback") as ObjectNode).put(field, "another-selection")
                assertThrows<IllegalArgumentException>(field) { records.playback(timing.board, changed) }
            }
            val unknownState = snapshot.deepCopy<ObjectNode>().put("state", "future-mode")
            assertThrows<IllegalStateException> { records.playback(timing.board, unknownState) }
        }
    }

    private fun isolatedBindings(project: WorkspaceRef): PresentationBindings {
        val release = application(project)
        if (System.getenv("SARGA_TEST_PRESENTATION_APPLICATION") == null) return PresentationBindings()
        // The installer boundary needs a current signed bundle. Use the retained, verified executable only
        // for the process checks. Workspace pin selection, startup, requests, and teardown remain real.
        writeLock(project, release.selection)
        return PresentationBindings(resolveRelease = { pin ->
            if (pin == release.selection) Result.success(release) else missingRelease(pin)
        })
    }

    private fun writeLock(
        project: WorkspaceRef,
        pin: PresentationSelection,
    ) {
        val directory = Files.createDirectories(Path.of(project.root).resolve("gradle"))
        val fields =
            mapOf(
                "schemaVersion" to 1,
                "pluginId" to "aurora.dreamiverse.sarga.presentation",
                "version" to pin.version,
                "manifestSha256" to pin.manifestDigest,
            )
        Files.write(directory.resolve("presentation.lock.json"), sdkIdeJson.writeValueAsBytes(fields))
    }

    private fun missingRelease(pin: PresentationSelection): Result<PresentationRelease> =
        sdkFailure(
            "PRESENTATION_PIN_NOT_INSTALLED",
            "Presentation ${pin.version} (${pin.manifestDigest}) is unavailable.",
        )

    private fun application(workspace: WorkspaceRef): PresentationRelease {
        val fixture = System.getenv("SARGA_TEST_PRESENTATION_APPLICATION")
        if (fixture == null) {
            val installation = PresentationInstallation()
            val release =
                when (val pin = installation.selection(workspace)) {
                    is Result.Success -> installation.discover(pin.value)
                    is Result.Failure -> pin
                }
            assumeTrue(
                release !is Result.Failure || release.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "A standalone Presentation application is required for process checks.",
            )
            return release.verified()
        }
        // The application fixture is verified against its signed inventory before running this task.
        // Direct process checks do not exercise setup or write a Presentation installation receipt.
        val root = Path.of(fixture).toRealPath()
        val manifest = root.parent.resolve("presentation-manifest.json")
        val version = sdkIdeJson.readTree(manifest.toFile()).requiredText("version")
        val digest = artefactDigest(manifest)
        val jars =
            Files.list(root.resolve("lib")).use { entries ->
                entries.filter { it.fileName.toString().endsWith(".jar") }.sorted().toList()
            }
        assertTrue(jars.any { it.fileName.toString() == "sarga-presentation-core-$version.jar" })
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val java = Path.of(System.getProperty("java.home"), "bin", executable)
        return PresentationRelease(PresentationSelection(version, digest), java, jars)
    }

    private fun boards(route: PresentationStoryboardAccess, project: WorkspaceRef) =
        route.boards(project, null).let { result ->
            assumeTrue(result !is Result.Failure || result.diagnostics.none { it.code == "PRESENTATION_PIN_NOT_INSTALLED" },
                "The local standalone Presentation application is required for this integration test.")
            checkNotNull(result.verified().items.single().presentationBoard)
        }

    private fun <T> Result<T>.verified(): T = when (this) {
        is Result.Success -> value
        is Result.Failure -> error(diagnostics.joinToString { "${it.code}: ${it.message}" })
    }

    private fun Result<*>.failureCode(): String =
        assertInstanceOf(Result.Failure::class.java, this).diagnostics.single().code

    private fun assertTrueFile(project: WorkspaceRef, relative: String) {
        org.junit.jupiter.api.Assertions.assertTrue(Files.size(Path.of(project.root).resolve(relative)) > 0)
    }

    private fun workshop(): WorkspaceRef {
        val root = temp.toRealPath()
        val board = Files.createDirectories(root.resolve("src/main/storyboards/arrival"))
        Files.writeString(board.parent.resolve("library.yaml"), """
            schemaVersion: 2
            library: {id: workshop, title: Workshop}
            modules:
              - {id: design, title: Design}
            boards:
              - moduleId: design
                id: arrival
                version: "1.0"
                title: Arrival
                subject: {namespace: workshop, id: arrival, version: "1.0"}
                type: technical-design
                aspect: design
                document: arrival/storyboard.yaml
                cover: media/arrival.png
        """.trimIndent())
        Files.writeString(board.resolve("storyboard.yaml"), """
            schemaVersion: 3
            metadata: {id: arrival}
            panels:
              - {id: wide, image: media/arrival.png}
            nativeActions:
              - {actionId: unreal.game.animatic, entryIds: [wide]}
            timing:
              mode: timed
              ticksPerSecond: 240
              holds:
                - {panel: wide, seconds: "3/40"}
        """.trimIndent())
        val media = Files.createDirectories(board.resolve("media"))
        val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until image.width) {
            for (y in 0 until image.height) image.setRGB(x, y, if (y < x) 0x387da4 else 0xe9bb6f)
        }
        check(ImageIO.write(image, "png", media.resolve("arrival.png").toFile()))
        return WorkspaceRef("arrival", root.toUri(), 1)
    }
}
