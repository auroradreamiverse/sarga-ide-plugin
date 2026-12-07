package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportEncoding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationExportSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationPlaybackRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationStoryboardAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationTimelineQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationViewSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardTickRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.JsonNode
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
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import javax.imageio.ImageIO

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
                records.receipt(terminal.required("result").required("receipt"))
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
