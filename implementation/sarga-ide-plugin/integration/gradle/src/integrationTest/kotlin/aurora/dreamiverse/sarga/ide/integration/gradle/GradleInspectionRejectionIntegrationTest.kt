package aurora.dreamiverse.sarga.ide.integration.gradle

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class GradleInspectionRejectionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @TestFactory
    fun rejectsRepliesThatDoNotIdentifyTheRequestedInspection(): List<DynamicTest> {
        val headers =
            mapOf(
                "record in place of header" to
                    sourceHeader.replace("sarga.build.inspection", "sarga.build.inspection.record"),
                "unsupported schema" to sourceHeader.replace("\"schemaVersion\":1", "\"schemaVersion\":2"),
                "different module" to sourceHeader.replace("\"projectPath\":\":\"", "\"projectPath\":\":textures\""),
                "different target" to sourceHeader.replace("\"localId\":\"main\"", "\"localId\":\"review\""),
                "different field" to sourceHeader.replace("sourceRoots", "resourceRoots"),
                "different offset" to sourceHeader.replace("\"offset\":\"0\"", "\"offset\":\"1\""),
                "missing record" to sourceHeader.replace("\"returned\":\"1\"", "\"returned\":\"2\""),
            )
        return headers.map { (name, header) ->
            DynamicTest.dynamicTest(name) {
                assertRejected(
                    "Unexpected Sarga inspection response",
                    mapOf(SOURCE_PAGE to listOf(header, sourceRecord)),
                )
            }
        }
    }

    @TestFactory
    fun rejectsMalformedInspectionRecords(): List<DynamicTest> =
        listOf(
            DynamicTest.dynamicTest("header in place of record") {
                assertRejected(
                    "Unexpected Sarga inspection record",
                    mapOf(SOURCE_PAGE to listOf(sourceHeader, sourceHeader)),
                )
            },
            DynamicTest.dynamicTest("numeric source root instead of a path") {
                val wrongType = sourceRecord.replace("\"src/main/sarga\"", "4")
                assertRejected(
                    "Expected a text value for Sarga inspection field 'sargaRoot'",
                    mapOf(SOURCE_PAGE to listOf(sourceHeader, wrongType)),
                )
            },
            DynamicTest.dynamicTest("unknown library kind in the API lane") {
                val lane = sourceHeader.replace("sourceRoots", "apiLibraries")
                val unknownLibrary =
                    """
                    {"kind":"sarga.build.inspection.record","index":"0","value":{"kind":"externalFile"}}
                    """.trimIndent()
                assertRejected(
                    "Unsupported Sarga dependency kind: externalFile",
                    mapOf(
                        SOURCE_PAGE to listOf(sourceHeader, sourceRecord),
                        "apiLibraries-0" to listOf(lane, unknownLibrary),
                    ),
                )
            },
        )

    @TestFactory
    fun rejectsIncompleteOrInconsistentTargetDeclarations(): List<DynamicTest> =
        listOf(
            DynamicTest.dynamicTest("non-inspection JSON from an older task") {
                val taskSummary = """{"kind":"legacy.project"}"""
                assertRejected("No Sarga inspection response", mapOf(SOURCE_PAGE to listOf(taskSummary)))
            },
            DynamicTest.dynamicTest("record assigned to another page") {
                val wrongIndex = sourceRecord.replace("\"index\":\"0\"", "\"index\":\"1\"")
                assertRejected(
                    "Unexpected Sarga inspection record",
                    mapOf(SOURCE_PAGE to listOf(sourceHeader, wrongIndex)),
                )
            },
            DynamicTest.dynamicTest("source root outside the module") {
                val source = sourceRecord.replace("src/main/sarga", "../other/src/sarga")
                assertRejected("Sarga source root lies outside", mapOf(SOURCE_PAGE to listOf(sourceHeader, source)))
            },
            DynamicTest.dynamicTest("incorrect cursor for the next page") {
                val header =
                    sourceHeader
                        .replace(
                            "\"count\":\"1\"",
                            "\"count\":\"3\"",
                        ).replace("\"nextOffset\":null", "\"nextOffset\":\"2\"")
                assertRejected("Invalid Sarga inspection cursor", mapOf(SOURCE_PAGE to listOf(header, sourceRecord)))
            },
            DynamicTest.dynamicTest("more records than the reported total") {
                val shortTotal = sourceHeader.replace("\"count\":\"1\"", "\"count\":\"0\"")
                assertRejected(
                    "Invalid Sarga inspection cursor",
                    mapOf(SOURCE_PAGE to listOf(shortTotal, sourceRecord)),
                )
            },
            DynamicTest.dynamicTest("empty page that would repeat at the same offset") {
                val repeat =
                    sourceHeader
                        .replace("\"returned\":\"1\"", "\"returned\":\"0\"")
                        .replace("\"nextOffset\":null", "\"nextOffset\":\"0\"")
                assertRejected("Invalid Sarga inspection cursor", mapOf(SOURCE_PAGE to listOf(repeat)))
            },
            DynamicTest.dynamicTest("catalogue changes between pages") {
                val twoRecords = sourceHeader.replace("\"count\":\"1\"", "\"count\":\"2\"")
                val first = twoRecords.replace("\"nextOffset\":null", "\"nextOffset\":\"1\"")
                val second = twoRecords.replace("\"offset\":\"0\"", "\"offset\":\"1\"").replace("current", "updated")
                val secondRecord = sourceRecord.replace("\"index\":\"0\"", "\"index\":\"1\"")
                val pages =
                    mapOf(
                        SOURCE_PAGE to listOf(first, sourceRecord),
                        "sourceRoots-1" to listOf(second, secondRecord),
                    )
                assertRejected("Sarga changed sourceRoots during import", pages)
            },
        )

    private fun assertRejected(
        message: String,
        replies: Map<String, List<String>>,
    ) {
        val directory = Files.createTempDirectory(root, "inspection-").toRealPath()
        Files.writeString(directory.resolve("settings.gradle"), "rootProject.name = 'preview'")
        Files.writeString(directory.resolve("build.gradle"), inspectionTask)
        val fixtures = Files.createDirectory(directory.resolve("inspection"))
        for ((request, rows) in replies) {
            Files.writeString(fixtures.resolve("$request.ndjson"), rows.joinToString("\n", postfix = "\n"))
        }
        val workspace = WorkspaceRef("preview", directory.toUri(), 1L)
        val grant = ActionGrant(workspace, "gradle.import", true, "", "reviewed import")
        GradleAdapter().use { adapter ->
            val terminal = adapter.readModel(workspace, grant).events().use { it.toList().last() }
            val failure = terminal.terminal as Result.Failure
            assertEquals(OperationPhase.FAILED, terminal.phase)
            val diagnostic = failure.diagnostics.single()
            assertEquals("gradle.failed", diagnostic.code)
            assertTrue(diagnostic.message.contains(message), diagnostic.message)
        }
    }

    private companion object {
        const val SOURCE_PAGE = "sourceRoots-0"

        val sourceHeader =
            """
            {"kind":"sarga.build.inspection","schemaVersion":1,"target":{"projectPath":":","localId":"main"},
            "field":"sourceRoots","offset":"0","returned":"1","count":"1","contentId":"current","nextOffset":null}
            """.trimIndent().replace("\n", "")

        val sourceRecord =
            """
            {"kind":"sarga.build.inspection.record","index":"0",
            "value":{"sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}}
            """.trimIndent().replace("\n", "")

        val inspectionTask =
            """
            import org.gradle.api.tasks.options.Option

            class FileInspection extends DefaultTask {
                private String field
                private String offset

                @Option(option = 'field', description = 'Field to inspect')
                void receiveField(String value) { field = value }

                @Option(option = 'offset', description = 'Page starting offset')
                void receiveOffset(String value) { offset = value }

                @Option(option = 'limit', description = 'Maximum records')
                void receiveLimit(String value) { assert value == '100' }

                @TaskAction
                void inspect() {
                    print project.file('inspection/' + field + '-' + offset + '.ndjson').text
                }
            }
            tasks.register('sargaInspect__main', FileInspection)
            """.trimIndent()
    }
}
