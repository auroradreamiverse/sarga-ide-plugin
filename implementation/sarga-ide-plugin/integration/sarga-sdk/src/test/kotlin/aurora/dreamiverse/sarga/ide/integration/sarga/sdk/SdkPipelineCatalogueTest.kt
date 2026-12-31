package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

/** Boundary tests for malformed catalogue responses and changes between native pages. */
class SdkPipelineCatalogueTest {
    @TempDir
    lateinit var root: Path

    private lateinit var project: Path
    private lateinit var target: TargetRef
    private lateinit var declarations: Path

    @BeforeEach
    fun registerTheLotusRingPipeline() {
        project = Files.createDirectory(root.resolve("lotus-ring")).toRealPath()
        val workspace = WorkspaceRef("lotus-ring", project.toUri(), 1)
        target =
            TargetRef(workspace, ":", "main", project.resolve("sarga").toString(), "lotus-graph", SourceDialect.KOTLIN)
        declarations =
            Files.writeString(
                project.resolve("sarga.run.json"),
                """{"pipelines":[{"id":":lotus-m1-ring","definitionId":"artwork.lotus.ring","version":1}]}""",
            )
    }

    @Test
    fun followsTheCursorUntilItFindsTheExactRegistration() {
        withCatalogue { catalogue ->
            val pages = mutableListOf<String>()
            val selected =
                catalogue
                    .find(target, ":lotus-m1-ring") { arguments ->
                        assertEquals(listOf("search", ":lotus-m1-ring"), arguments.subList(4, 6))
                        val page = arguments.last()
                        pages.add(page)
                        if (page == "1") {
                            reply(1, 26, earlierSearchMatches())
                        } else {
                            reply(2, 26, listOf(lotusRow()))
                        }
                    }.presentationValue()

            assertEquals(listOf("1", "2"), pages)
            assertEquals(":lotus-m1-ring", selected?.id)
            assertEquals(declarations.toUri(), selected?.ref?.uri)
            assertEquals(artefactDigest(declarations), selected?.ref?.identity)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "empty", "no page", "first page", "negative",
            "overflow", "foreign pin", "changed term", "changed target",
        ],
    )
    fun checksTheCatalogueCursorBeforeStartingTheNextProcess(scenario: String) {
        withCatalogue { catalogue ->
            val first =
                catalogue
                    .page(
                        target,
                        "lotus",
                        null,
                    ) { reply(1, 26, earlierSearchMatches()) }
                    .presentationValue()
            val cursor = checkNotNull(first.next)
            val pin = cursor.substringBefore(':')
            val requested =
                when (scenario) {
                    "empty" -> ""
                    "no page" -> pin
                    "first page" -> "$pin:1"
                    "negative" -> "$pin:-2"
                    "overflow" -> "$pin:2147483648"
                    "foreign pin" -> "${"e".repeat(64)}:2"
                    else -> cursor
                }
            val selected = if (scenario == "changed target") target.copy(target = "preview") else target
            val term = if (scenario == "changed term") "petal" else "lotus"
            val result =
                catalogue.page(selected, term, requested) {
                    error("An expired cursor must be rejected before invoking the SDK.")
                }
            val failure = (result as Result.Failure).diagnostics.single()
            assertEquals("pipeline.cursor", failure.code)
            assertEquals("The pipeline catalogue or search selection has changed.", failure.message)
        }
    }

    @Test
    fun explainsWhenTheSdkNoLongerHasTheRequestedPage() {
        withCatalogue { catalogue ->
            val first = catalogue.page(target, null, null) { reply(1, 26, earlierSearchMatches()) }.presentationValue()
            val result =
                catalogue.page(target, null, checkNotNull(first.next)) { arguments ->
                    assertEquals("2", arguments.last())
                    reply(2, 1, emptyList())
                }
            assertEquals(
                "The requested pipeline page is no longer available.",
                (result as Result.Failure).diagnostics.single().message,
            )
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "blank definition version", "runnable text version", "missing registration origin", "source directory",
            "foreign source", "invalid source", "invalid runnable", "duplicate ID", "changed registration",
        ],
    )
    fun rejectsInvalidNativeCatalogueData(scenario: String) {
        withCatalogue { catalogue ->
            val row = lotusRow()
            when (scenario) {
                "blank definition version" -> {
                    row.put("runnable", false).put("version", " ")
                }

                "runnable text version" -> {
                    row.put("version", "1")
                }

                "missing registration origin" -> {
                    row.put("origin", "builtin")
                }

                "source directory" -> {
                    row.put("source", project.toString())
                }

                "foreign source" -> {
                    row.put(
                        "source",
                        Files.writeString(root.resolve("other.yaml"), "version: 1").toString(),
                    )
                }

                "invalid source" -> {
                    row.put("source", 1)
                }

                "invalid runnable" -> {
                    row.put("runnable", "true")
                }
            }
            val rows = if (scenario == "duplicate ID") listOf(row, row) else listOf(row)
            val result =
                catalogue.page(target, null, null) {
                    if (scenario == "changed registration") Files.writeString(declarations, """{"pipelines":[]}""")
                    reply(1, rows.size, rows)
                }
            val expected =
                if (scenario ==
                    "changed registration"
                ) {
                    "pipeline.catalogue-changed"
                } else {
                    "pipeline.catalogue"
                }
            assertEquals(expected, (result as Result.Failure).diagnostics.single().code)
        }
    }

    @Test
    fun preservesTheVersionOfAnUnregisteredBuiltinWithoutMakingItRunnable() {
        withCatalogue { catalogue ->
            val row = lotusRow().put("runnable", false).put("origin", "builtin").put("version", "1")
            val page = catalogue.page(target, null, null) { reply(1, 1, listOf(row)) }.presentationValue()
            val definition = page.items.single()
            assertEquals("1", definition.version)
            assertFalse(definition.runnable)
            assertNull(definition.ref)
            assertNull(page.next)
        }
    }

    @Test
    fun usesTheExactSavedYamlWhenTheCataloguePointsAtRunDeclarations() {
        val source = Files.writeString(project.resolve("lotus-m1-ring.yaml"), "pipeline: lotus-m1-ring\nsteps: []\n")
        Files.writeString(
            declarations,
            """{"pipelines":[{"id":":lotus-m1-ring","source":"lotus-m1-ring.yaml"}]}""",
        )
        withCatalogue { catalogue ->
            val row = lotusRow().also { it.remove(listOf("runnable", "version", "definitionId")) }
            val entry =
                catalogue
                    .page(
                        target,
                        null,
                        null,
                    ) { reply(1, 1, listOf(row)) }
                    .presentationValue()
                    .items
                    .single()
            assertEquals("", entry.version)
            assertTrue(entry.runnable)
            assertEquals(source.toUri(), entry.ref?.uri)
            assertEquals(artefactDigest(source), entry.ref?.identity)
        }
    }

    @Test
    fun preservesNativeDiscoveryDiagnosticsWithoutReturningAnotherResult() {
        withCatalogue { catalogue ->
            val result =
                catalogue.find(
                    target,
                    ":lotus-m1-ring",
                ) { SdkReply(2, "", "The project registration is invalid.") }
            val failure = (result as Result.Failure).diagnostics.single()
            assertEquals("sdk.command", failure.code)
            assertEquals("The project registration is invalid.", failure.message)
        }
    }

    private fun withCatalogue(check: (SdkPipelineCatalogue) -> Unit) {
        val sdk = Path.of(checkNotNull(target.sdk))
        val commands = setOf("run pipeline list", "run pipeline search")
        SdkConnection(sdk, target.workspace, "installed-sdk", commands, emptySet()).use { channel ->
            check(SdkPipelineCatalogue(channel, SdkResultMapper(), project))
        }
    }

    private fun earlierSearchMatches(): List<ObjectNode> =
        (1..25).map { index ->
            lotusRow().put("id", ":lotus-m1-ring-preview-$index").put("name", "Lotus ring preview $index")
        }

    private fun lotusRow(): ObjectNode =
        sdkIdeJson
            .createObjectNode()
            .put("definitionId", "artwork.lotus.ring")
            .put("id", ":lotus-m1-ring")
            .put("name", "artwork.lotus.ring")
            .put("origin", "sarga.run.json")
            .put("runnable", true)
            .put("type", "pipeline")
            .put("version", 1)

    private fun reply(
        page: Int,
        total: Int,
        rows: List<ObjectNode>,
    ): SdkReply {
        val envelope =
            sdkIdeJson
                .createObjectNode()
                .put("page", page)
                .put("pageSize", 25)
                .put("pageCount", (total + 24) / 25)
                .put("totalCount", total)
        envelope.putArray("rows").addAll(rows)
        return SdkReply(0, sdkIdeJson.writeValueAsString(envelope), "")
    }
}
