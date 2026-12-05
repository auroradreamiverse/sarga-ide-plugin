package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI

class SdkRuntimeRecordsTest {
    @Test
    fun keepsWorldReplicationAndGameplayInNativeTraceOrder() {
        val observation = recorded("course-game-records.json")
        val facts = SdkRuntimeRecords.game(query(observation), observation)
        assertEquals(listOf("world", "replication", "gameplay"), facts.map { it.topic })
        assertEquals(listOf(0L, 167057L, 168733L), facts.map { it.ordinal })
        assertEquals("/Game/Course", facts.first().values["world"])
        assertEquals("LogNet", facts[1].values["category"])
        assertTrue(facts[1].source?.file?.endsWith("/player.log") == true)
        assertNull(facts.first().source)
        val unrecorded = observation.deepCopy().apply { remove("gameRecords") }
        assertTrue(SdkRuntimeRecords.game(query(unrecorded), unrecorded).isEmpty())
    }

    @Test
    fun rejectsTraceFactsOutsideTheReviewedTopicOrEntity() {
        val observation = recorded("course-game-records.json")
        val request = query(observation)
        for (selection in listOf(
            request.copy(topics = setOf("world")),
            request.copy(entity = "/Game/Course/Player"),
        )) {
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    SdkRuntimeRecords.game(selection, observation)
                }
            assertEquals("Sarga returned a different runtime record.", failure.message)
        }
    }

    @Test
    fun rejectsMissingValuesAndRepeatedTraceOrdinals() {
        val observation = recorded("course-game-records.json")
        val request = query(observation)
        val emptyWorld =
            observation.deepCopy().apply {
                (path("gameRecords")[0] as ObjectNode).putObject("values")
            }
        val empty =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.game(request, emptyWorld)
            }
        assertEquals("Sarga returned a different runtime record.", empty.message)
        val repeated =
            observation.deepCopy().apply {
                (path("gameRecords")[1] as ObjectNode).put("ordinal", 0)
            }
        val order =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.game(request, repeated)
            }
        assertEquals("The native runtime record order did not advance.", order.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["-1", "\"0\"", "0.5", "18446744073709551616", "null"])
    fun refusesAnOrdinalThatWouldChangeTraceOrdering(number: String) {
        val observation = recorded("course-game-records.json")
        (observation.path("gameRecords")[0] as ObjectNode).set<JsonNode>("ordinal", sdkIdeJson.readTree(number))
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.game(query(observation), observation)
            }
        assertEquals("Sarga returned an invalid ordinal.", failure.message)
    }

    @Test
    fun retainsTheInstalledSdksReviewedInsightsOption() {
        val observation = recorded("course-runtime-observation.json")
        val capture = SdkRuntimeRecords.options(observation, null).single()
        assertEquals("unreal-insights.open", capture.id)
        assertEquals("sarga-unreal-insights", capture.format)
        assertEquals("retained", capture.selectionMode)
        assertEquals("supported", capture.state)
        assertEquals(observation.path("captureOptions")[0].path("reviewRevision").textValue(), capture.reviewRevision)
        assertTrue(capture.prerequisites.isEmpty())
        assertNull(capture.frame)
        assertTrue(SdkRuntimeRecords.options(observation.remove("captureOptions"), null).isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["2", "1.5", "\"1\"", "18446744073709551617", "null"])
    fun refusesCaptureVersionsOtherThanTheProtocolInteger(number: String) {
        val observation = recorded("course-runtime-observation.json")
        (observation.path("captureOptions")[0] as ObjectNode).set<JsonNode>("version", sdkIdeJson.readTree(number))
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.options(observation, null)
            }
        assertEquals("Sarga returned an unsupported capture option.", failure.message)
    }

    @Test
    fun requiresAnExactRevisionAndFrameForEachOption() {
        val mutations =
            listOf<(ObjectNode) -> Unit>(
                { it.remove("reviewRevision") },
                { it.put("reviewRevision", " ") },
                { it.put("frame", 8) },
                { it.put("state", "unsupported") },
                { it.put("state", "missingPrerequisites") },
            )
        for (mutate in mutations) {
            val observation = recorded("course-runtime-observation.json")
            mutate(observation.path("captureOptions")[0] as ObjectNode)
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    SdkRuntimeRecords.options(observation, 8)
                }
            assertEquals("Sarga reviewed a different capture or frame.", failure.message)
        }
        val observation = recorded("course-runtime-observation.json")
        val frame = observation.path("captureOptions")[0] as ObjectNode
        frame
            .put("id", "unreal-frame")
            .put("selectionMode", "live")
            .put("format", "png")
            .put("frame", 8)
        assertEquals(8L, SdkRuntimeRecords.options(observation, 8).single().frame)
        assertThrows(IllegalArgumentException::class.java) { SdkRuntimeRecords.options(observation, 9) }
    }

    @Test
    fun rejectsUnsupportedModesAndAmbiguousOptions() {
        val observation = recorded("course-runtime-observation.json")
        val options = observation.withArray("captureOptions")
        val choice = options[0] as ObjectNode
        for ((key, value) in listOf("selectionMode" to "cached", "state" to "unknown")) {
            val altered = observation.deepCopy()
            (altered.path("captureOptions")[0] as ObjectNode).put(key, value)
            val failure =
                assertThrows(IllegalArgumentException::class.java) {
                    SdkRuntimeRecords.options(altered, null)
                }
            assertEquals("Sarga returned an unsupported capture option.", failure.message)
        }
        options.add(choice.deepCopy())
        val duplicate =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.options(observation, null)
            }
        assertEquals("Sarga repeated a capture option.", duplicate.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["unsupported", "missingPrerequisites"])
    fun retainsAnUnavailableInsightsChoiceWithItsNativePrerequisite(state: String) {
        val observation = recorded("course-runtime-observation.json")
        val option = observation.items("captureOptions").single() as ObjectNode
        option.put("state", state).remove("reviewRevision")
        option
            .putArray("prerequisites")
            .addObject()
            .put("code", "RUNTIME_INSIGHTS_UNAVAILABLE")
            .put("message", "The end of the original Course trace was not recorded.")

        val choice = SdkRuntimeRecords.options(observation, null).single()

        assertEquals("unreal-insights.open", choice.id)
        assertEquals(state, choice.state)
        assertNull(choice.reviewRevision)
        assertEquals("RUNTIME_INSIGHTS_UNAVAILABLE", choice.prerequisites.single().code)
    }

    @ParameterizedTest
    @ValueSource(strings = ["unadvertised topic", "missing ordinal", "unreadable source"])
    fun rejectsAnIncompleteCourseRuntimeFactRatherThanReplacingIt(reason: String) {
        val observation = recorded("course-game-records.json")
        val replication = observation.items("gameRecords")[1] as ObjectNode
        when (reason) {
            "unadvertised topic" -> replication.put("topic", "process")
            "missing ordinal" -> replication.remove("ordinal")
            else -> replication.putObject("source").put("file", " ")
        }
        val selection = query(observation).copy(topics = query(observation).topics + "process")

        if (reason == "missing ordinal") {
            assertThrows(IllegalStateException::class.java) { SdkRuntimeRecords.game(selection, observation) }
        } else {
            assertThrows(IllegalArgumentException::class.java) { SdkRuntimeRecords.game(selection, observation) }
        }
    }

    @Test
    fun retainsAScopedEntityAndTheExactLocationOfItsRuntimeFact() {
        val observation = recorded("course-game-records.json")
        val replication = observation.items("gameRecords")[1].deepCopy<ObjectNode>()
        val entity = "/Game/Course/Player"
        replication.put("entityId", entity)
        val pin = replication.required("source") as ObjectNode
        pin.put("line", 112).put("column", 9)
        observation.putArray("gameRecords").add(replication)
        val request = query(observation).copy(entity = entity, topics = setOf("replication"))

        val result = SdkRuntimeRecords.game(request, observation).single()

        assertEquals(entity, result.entity)
        assertEquals(167057L, result.ordinal)
        assertEquals("LogNet", result.values["category"])
        assertEquals(112, result.source?.line)
        assertEquals(9, result.source?.column)
        replication.put("entityId", "")

        val rejected =
            assertThrows(IllegalArgumentException::class.java) {
                SdkRuntimeRecords.game(request.copy(entity = null), observation)
            }
        assertEquals("Sarga did not return entityId.", rejected.message)
    }

    private fun query(observation: JsonNode): InspectionQuery {
        val binding = observation.required("binding")
        val run =
            RunRef(
                "course-standalone",
                ArtefactRef(
                    URI("file:///course/Course.app"),
                    "unreal-package",
                    sdkIdeText(binding, "buildFingerprint"),
                    null,
                    null,
                    null,
                ),
                sdkIdeText(binding, "destinationId"),
                sdkIdeText(binding, "roleId"),
                sdkIdeText(binding, "processRef"),
                nativeRunId = sdkIdeText(binding, "runId"),
            )
        return InspectionQuery(
            run,
            sdkIdeText(binding, "worldId"),
            null,
            setOf("world", "gameplay", "replication"),
            null,
        )
    }

    private fun recorded(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-batch/$name")).use { sdkIdeJson.readTree(it) as ObjectNode }
}
