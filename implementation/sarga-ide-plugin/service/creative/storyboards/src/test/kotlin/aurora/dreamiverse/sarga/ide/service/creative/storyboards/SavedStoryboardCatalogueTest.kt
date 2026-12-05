package aurora.dreamiverse.sarga.ide.service.creative.storyboards

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import javax.imageio.ImageIO

class SavedStoryboardCatalogueTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun opensTheRegisteredHarbourBoardWithAuthoredHoldsMediaAndGroups() {
        val target = target()
        val saved = SavedStoryboardCatalogue()
        val declarations = install()
        val first = value(saved.boards(target, null))
        val board = first.items.single()
        assertEquals("Harbour arrival", board.title)
        assertEquals("storyboard-json", board.board.format)
        assertEquals(listOf("arrival", "reflection"), board.shots.map { it.id })
        val shot = board.shots.first()
        assertEquals("Arrive at the harbour", shot.title)
        assertEquals(Duration.ofMillis(1500), shot.length)
        assertNull(shot.start)
        assertEquals(listOf("Wide", "Boat approaches", "Slow pan", "arrival-note"), shot.annotations)
        assertEquals(listOf("waves", "arrival-line"), shot.cues)
        assertEquals(root.resolve("art/harbour.png").toRealPath().toUri(), shot.media.single().uri)
        assertEquals(listOf("arrival", "reflection"), board.groups.single().entries)
        assertEquals(board, value(saved.open(board.board, target)))
        assertTrue(board.diagnostics.any { it.code == "storyboard.media-unavailable" })

        Files.writeString(declarations, board("harbour").replace("Harbour arrival", "Harbour dusk"))
        assertEquals("storyboard.revision", errorCode(saved.open(board.board, target)))
        val current = value(saved.boards(target, null))
        assertEquals("Harbour dusk", current.items.single().title)
    }

    @Test
    fun readsYamlCataloguesAndContinuesOnlyTheSameSavedRevision() {
        val target = target()
        val saved = SavedStoryboardCatalogue()
        assertTrue(value(saved.boards(target, null)).items.isEmpty())
        val ids = (1..26).map { "harbour-${it.toString().padStart(2, '0')}" }
        install(ids, catalogueFormat = "YAML")
        val first = value(saved.boards(target, null))
        assertEquals(
            ids.take(25),
            first.items.map {
                Path
                    .of(it.board.uri)
                    .fileName
                    .toString()
                    .removeSuffix(".json")
            },
        )
        val next = checkNotNull(first.next)
        val last = value(saved.boards(target, next)).items.single()
        assertEquals("harbour-26.json", Path.of(last.board.uri).fileName.toString())
        assertNull(value(saved.boards(target, next)).next)
        val badCursors =
            listOf("earlier/25", "${first.revision}/1", "${first.revision}/100", "${first.revision}/not-a-number")
        for (invalid in badCursors) {
            assertEquals("storyboard.cursor", errorCode(saved.boards(target, invalid)))
        }
        assertTrue(value(saved.boards(target.copy(target = "preview"), null)).items.isEmpty())
        Files.writeString(
            root.resolve("boards/harbour-26.json"),
            board("harbour-26").replace("Harbour arrival", "Final harbour shot"),
        )
        assertEquals("storyboard.cursor", errorCode(saved.boards(target, next)))
    }

    @Test
    fun rejectsStaleSchemasAndUnregisteredOrUnsafeBoardSources() {
        val saved = SavedStoryboardCatalogue()
        val target = target()
        val board = install()
        val project = root.resolve("sarga.project.json")
        val declaration = Files.readString(project)
        val library = root.resolve("boards/library.json")
        val originalLibrary = Files.readString(library)
        val invalids =
            listOf(
                project to declaration.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
                project to declaration.replace("\"projectPath\":\":\"", "\"projectPath\":\":unregistered\""),
                project to declaration.replace("\"rootId\":\"boards\"", "\"rootId\":\"unreviewed\""),
                project to declaration.replace("\"format\":\"JSON\"", "\"format\":\"unknown\""),
                library to originalLibrary.replace("boards/harbour.json", "../harbour.json"),
                library to originalLibrary.replace("boards/harbour.json", board.toString()),
                library to originalLibrary.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
                library to originalLibrary.replace("boards/harbour.json", "boards"),
                board to board("harbour").replace("\"id\":\"harbour\"", "\"id\":\"renamed\""),
            )
        for ((file, content) in invalids) {
            val original = Files.readString(file)
            Files.writeString(file, content)
            assertEquals("storyboard.declaration", errorCode(saved.boards(target, null)))
            Files.writeString(file, original)
        }
        Files.writeString(library, originalLibrary.replace("boards/harbour.json", "boards/missing.json"))
        assertEquals("storyboard.read", errorCode(saved.boards(target, null)))
        Files.writeString(library, originalLibrary.replace("\"tag\":\"file\"", "\"tag\":\"model\""))
        assertTrue(value(saved.boards(target, null)).items.isEmpty())
        Files.writeString(library, originalLibrary.replace("\"tag\":\"structuredDocument\"", "\"tag\":\"model\""))
        assertTrue(value(saved.boards(target, null)).items.isEmpty())
        Files.writeString(project, declaration.replace("\"role\":\"CATALOGUE\"", "\"role\":\"INPUT\""))
        assertTrue(value(saved.boards(target, null)).items.isEmpty())
    }

    @Test
    fun reportsMalformedYamlCatalogueAtItsDeclaredPath() {
        val saved = SavedStoryboardCatalogue()
        install(catalogueFormat = "YAML")
        val library = root.resolve("boards/library.yaml")
        Files.writeString(library, "schemaVersion: 1\ndocuments: [\n")
        assertEquals("storyboard.declaration", errorCode(saved.boards(target(), null)))
    }

    @Test
    fun rejectsInvalidBoardStructureAndUnrepresentableShotHolds() {
        val saved = SavedStoryboardCatalogue()
        val target = target()
        val file = install()
        val valid = board("harbour")
        val invalids =
            listOf(
                valid.replace("\"schemaVersion\":2", "\"schemaVersion\":1"),
                valid.replace("\"entries\":[", "\"unregistered\":["),
                valid.replace("\"id\":\"reflection\",\"panel\"", "\"id\":\"arrival\",\"panel\""),
                valid.replace("\"order\":[\"arrival\",\"reflection\"]", "\"order\":[\"arrival\"]"),
                valid.replace("\"order\":[\"arrival\",\"reflection\"]", "\"order\":[\"reflection\",\"reflection\"]"),
                valid.replace("\"panel\":\"key-frame\"", "\"panel\":\"unknown-panel\""),
                valid.replace("\"members\":[\"arrival\",\"reflection\"]", "\"members\":[\"unknown\" ]"),
                valid.replace("\"denominator\":2", "\"denominator\":0"),
                valid.replace("\"numerator\":3", "\"numerator\":-3"),
                valid.replace("\"numerator\":3", "\"numerator\":\"1000000000000000000000000000\""),
            )
        for (invalid in invalids) {
            check(invalid != valid)
            Files.writeString(file, invalid)
            assertEquals("storyboard.declaration", errorCode(saved.boards(target, null)))
        }
        Files.writeString(file, "{} {}")
        assertEquals("storyboard.read", errorCode(saved.boards(target, null)))
    }

    @Test
    fun usesTheAuthoredPanelHoldAndReportsImagesOutsideRegisteredRoots() {
        val target = target()
        val saved = SavedStoryboardCatalogue()
        val file = install()
        val changed =
            board("harbour")
                .replace("\"holdOverrides\"", "\"previousHoldOverrides\"")
                .replace("\"caption\":\"Arrive at the harbour\",", "")
                .replace("\"title\":\"Harbour arrival\"", "\"title\":\"\"")
                .replace("\"path\":\"details.png\"", "\"path\":\"../details.png\"")
        Files.writeString(file, changed)
        val result = value(saved.boards(target, null)).items.single()
        assertEquals("harbour", result.title)
        val arrival = result.shots.first()
        assertEquals("key-frame", arrival.title)
        assertEquals(Duration.ofSeconds(1), arrival.length)
        assertTrue(
            result.shots
                .last()
                .media
                .isEmpty(),
        )
        assertTrue(result.diagnostics.any { it.code == "storyboard.media-unavailable" })

        val manifest = root.resolve("sarga.project.json")
        val project = Files.readString(manifest)
        Files.writeString(manifest, project.replace("\"id\":\"art\"", "\"id\":\"another-root\""))
        val missing = value(saved.boards(target, null)).items.single()
        assertTrue(missing.shots.all { it.media.isEmpty() })
    }

    private fun install(
        ids: List<String> = listOf("harbour"),
        catalogueFormat: String = "JSON",
    ): Path {
        val libraryName = if (catalogueFormat == "YAML") "library.yaml" else "library.json"
        Files.writeString(root.resolve("sarga.project.json"), project(libraryName, catalogueFormat))
        val boards = Files.createDirectory(root.resolve("boards"))
        val art = Files.createDirectory(root.resolve("art"))
        ImageIO.write(BufferedImage(5, 6, BufferedImage.TYPE_INT_RGB), "png", art.resolve("harbour.png").toFile())
        for (id in ids) Files.writeString(boards.resolve("$id.json"), board(id))
        val documents =
            ids.joinToString(",\n") { id ->
                """
                {"id":"$id","selectedSource":{"tag":"file","format":"JSON",
                  "owner":{"tag":"structuredDocument","source":"boards/$id.json"}}}
                """.trimIndent()
            }
        Files.writeString(boards.resolve(libraryName), """{"schemaVersion":1,"documents":[$documents]}""")
        return boards.resolve("${ids.first()}.json")
    }

    private fun project(
        libraryName: String,
        format: String,
    ): String =
        """
        {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],"targets":[
          {"id":":main","resourceRoots":[{"id":"art","path":"art"}],"storyboardCatalogues":[
            {"binding":{"role":"CATALOGUE","rootId":"boards","relativePath":"$libraryName"},
             "format":"$format","projectResourceRoot":{"id":"boards","path":"boards"}}
          ]}
        ]}
        """.trimIndent()

    private fun board(id: String): String =
        """
        {"schemaVersion":2,"id":"$id","metadata":{"title":"Harbour arrival"},
         "entries":[{"id":"arrival","panel":"key-frame"},{"id":"reflection","panel":"details"}],
         "panels":[
           {"id":"key-frame","image":"harbour-image","notes":{"caption":"Arrive at the harbour",
            "framing":"Wide","action":"Boat approaches","camera":"Slow pan"},
            "annotations":[{"id":"arrival-note"}],"audioCues":[{"id":"waves"}],
            "dialogueLinks":[{"id":"arrival-line"}],"hold":{"tag":"duration","value":{"numerator":1,"denominator":1}}},
           {"id":"details","image":"unavailable"}
         ],
         "images":[{"id":"harbour-image","resource":{"rootId":"art","path":"harbour.png"}},
                   {"id":"unavailable","resource":{"rootId":"art","path":"details.png"}}],
         "order":["arrival","reflection"],
         "playback":{"holdOverrides":[{"entryId":"arrival","hold":{"numerator":3,"denominator":2}}]},
         "groups":[{"id":"arrival","title":"Arrival","members":["arrival","reflection"]}]
        }
        """.trimIndent()

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("harbour", root.toUri(), 1)
        return TargetRef(workspace, ":", "main", "sarga", "harbour-graph", SourceDialect.KOTLIN)
    }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
