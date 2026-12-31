package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SdkBuildMeasurementsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun keepsExactBandInputsAndShowsOneValueGroupAtATime() {
        val (query, canonical, alternate) = lotusBand()
        val result = (SdkBuildMeasurements().read(query) as Result.Success).value

        assertEquals("Shank geometry", result.title)
        assertEquals(listOf("production", "alternate-band"), result.variants.map { it.label })
        assertEquals(listOf(canonical.toUri(), alternate.toUri()), result.variants.map { it.binding.variant })
        assertEquals(listOf(query, query), result.variants.map { it.binding.query })
        assertEquals(
            listOf(artefactDigest(canonical), artefactDigest(alternate)),
            result.variants.map {
                it.binding.digest.digest
            },
        )
        for ((index, variant) in result.variants.withIndex()) {
            assertEquals(
                listOf(
                    "Coordinate system",
                    "Generation",
                    "Inner opening",
                    "Outer envelope",
                ),
                variant.sections.map {
                    it.title
                },
            )
            val inner = variant.sections.single { it.title == "Inner opening" }
            assertEquals(if (index == 0) "18.2" else "19.5", inner.values.single { it.name == "Width" }.value)
            assertEquals("mm", inner.values.single { it.name == "Width" }.unit)
            assertEquals("°", inner.values.single { it.name == "Start" }.unit)
        }
    }

    @Test
    fun refusesAnInputThatTheOperationDoesNotDeclare() {
        val (query, _, alternate) = lotusBand()
        val relative = root.toRealPath().relativize(alternate).toString()
        val reader = SdkBuildMeasurements()

        assertTrue(reader.read(query.copy(input = relative)) is Result.Failure)
        assertTrue(reader.read(query.copy(itemSelector = ":cup-petal")) is Result.Failure)
    }

    private fun lotusBand(): Triple<BuildMeasurementQuery, Path, Path> {
        val workspace = root.toRealPath()
        val input = BAND_ROOT + "/ring-band/shank-geometry/ring-band-measurements.json"
        val primary = writeBand(workspace, "ring-band", "18.2")
        val alternate = writeBand(workspace, "alternate-band", "19.5")
        writeBand(workspace, "different-component", "20.1", "other-band")
        Files.writeString(
            workspace.resolve("sarga.project.json"),
            """{"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],"targets":[]}""",
        )
        Files.writeString(
            workspace.resolve("sarga.run.json"),
            """
            {"operations":[{
              "role":"component",
              "declaration":{"task":":band","modelTarget":":band:main"},
              "planInputs":["$input"]
            }]}
            """.trimIndent(),
        )
        return Triple(
            BuildMeasurementQuery(WorkspaceRef("lotus-ring", workspace.toUri(), 1), ":band", input),
            primary,
            alternate,
        )
    }

    private fun writeBand(
        workspace: Path,
        variant: String,
        width: String,
        component: String = "lotus-ring-band",
    ): Path {
        val folder = Files.createDirectories(workspace.resolve("$BAND_ROOT/$variant/shank-geometry"))
        return Files.writeString(
            folder.resolve("ring-band-measurements.json"),
            """
            {
              "schema_version":1,"measurement_id":"production","component":{"id":"$component","version":"1.0.0"},
              "values":{"coordinate_system":{"ring_plane":"XZ"},"generation":{"deterministic":true},
                "parameters":{"band":{"inner_opening":{"width_mm":$width,"start_deg":0},"outer_envelope":{"width_mm":21.5}}}}
            }
            """.trimIndent(),
        )
    }

    private companion object {
        const val BAND_ROOT = "ring/components/band/src/main/resources/measurement-sets"
    }
}
