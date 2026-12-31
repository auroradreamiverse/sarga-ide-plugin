package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildHierarchyKind
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DependencyView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SdkBuildHierarchyTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun relatesThePublishedLotusRingAssemblyAndVersionedBandInBothDirections() {
        val project = project(":ring:assemblies:complete-ring", ":ring:components:band")
        Files.writeString(
            root.resolve("sarga.run.json"),
            """
            {
              "pipelines": [{"id": ":lotus-m1-ring", "source": "lotus-m1-ring.yaml"}],
              "operations": [
                {"role":"assembly","class":"artwork.lotus.assembly.LotusRingAssembly","declaration":{
                  "task":{"projectPath":":","localId":"lotus-ring-assembly-direct"},
                  "modelTarget":":ring:assemblies:complete-ring:main","outputs":[{"outputKey":"ring"}]
                }},
                {"class":"artwork.lotus.models.band.RingBand","declaration":{
                  "task":":band","modelTarget":":ring:components:band:main","outputs":[{"outputKey":"component"}]
                }}
              ]
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("lotus-m1-ring.yaml"),
            """
            pipeline: lotus-m1-ring
            steps:
              - id: band
                component: band@1.0.0
                outputs:
                  component: {path: build/results/band.blend}
              - id: assembly
                assembly: lotus-ring-assembly-direct
                inputs:
                  band: {step: band, output: component}
            """.trimIndent(),
        )

        val graph = (SdkBuildHierarchy().read(project) as Result.Success).value
        val items = graph.items.associateBy { it.selector }
        val pipeline = items.getValue(":lotus-m1-ring")
        val assembly = items.getValue(":lotus-ring-assembly-direct")
        val band = items.getValue(":band")
        assertTrue(graph.diagnostics.isEmpty())
        assertEquals(BuildHierarchyKind.PIPELINE, pipeline.kind)
        assertEquals(BuildHierarchyKind.ASSEMBLY, assembly.kind)
        assertEquals(BuildHierarchyKind.COMPONENT, band.kind)
        assertEquals(listOf(assembly.id), band.usedBy.filterNot { it == pipeline.id })
        assertEquals(listOf(band.id), assembly.uses)
        assertEquals(listOf(pipeline.id), assembly.usedBy)
        assertEquals(":ring:components:band:main", band.targetId)
        assertEquals("artwork.lotus.models.band.RingBand", band.sourceType)
        assertEquals(listOf("component"), band.outputs)
        assertEquals(root.toRealPath().resolve("lotus-m1-ring.yaml").toUri(), pipeline.source)
    }

    @Test
    fun retainsBeaconCourseProducerEvenWhenThePipelineSelectsOnlyTheAssembly() {
        val project = project(":assemblies:beacon-course", ":components:beacon", ":game")
        Files.writeString(
            root.resolve("sarga.run.json"),
            """
            {
              "pipelines": [{"id": ":beacon-package", "source": "beacon-package.yaml"}],
              "operations": [
                {"role":"component","declaration":{
                  "task":":beacon-prop","modelTarget":":components:beacon:main","outputs":[{"outputKey":"artifact"}]
                }},
                {"role":"assembly","declaration":{
                  "task":":beacon-content","modelTarget":":assemblies:beacon-course:main",
                  "inputs":[{"slotId":"beacon","source":{"kind":"executionArtifact","ref":{
                    "producer":{"projectPath":":","localId":"beacon-prop"},"outputKey":"artifact"
                  }}}],"outputs":[{"outputKey":"map"}]
                }}
              ]
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("beacon-package.yaml"),
            "pipeline: beacon-package\nsteps: [{id: beacon-course, assembly: beacon-content}]\n",
        )

        val target = beaconGame(project)
        val graph = (SdkBuildHierarchy().read(project.copy(targets = listOf(target))) as Result.Success).value
        val items = graph.items.associateBy { it.selector }
        val assembly = items.getValue(":beacon-content")
        val component = items.getValue(":beacon-prop")
        val pipeline = items.getValue(":beacon-package")
        assertEquals(listOf(assembly.id), pipeline.uses)
        assertEquals(listOf(component.id), assembly.uses)
        val native = items.getValue(":beacon-game")
        assertEquals(":game:main", native.targetId)
        assertEquals(listOf(assembly.id), native.uses)
        assertEquals(setOf(pipeline.id, native.id), assembly.usedBy.toSet())
        assertEquals("beacon-course", pipeline.stages.single().id)
        assertEquals("beacon-content", pipeline.stages.single().selector)
        assertEquals(listOf(assembly.id), component.usedBy)
    }

    private fun beaconGame(project: ProjectSnapshot): TargetModel {
        val game = GameTarget(":beacon-game", "editor", "macos", "arm64", "unreal-mac", "profile-1")
        return TargetModel(
            ref = TargetRef(project.workspace, ":game", "main", "sdk", "graph", project.dialect),
            sources = emptyList(),
            outputs = emptyList(),
            dependencies =
                listOf(
                    DependencyView(":assemblies:beacon-course:main", "projectComponent", null, null, "compile"),
                ),
            profileIds = listOf(game.toolProfileId),
            capabilities = CapabilitySet(emptySet(), emptyMap(), "capabilities"),
            gameTarget = PublishedGameTarget("unreal", "5.8.4", game),
        )
    }

    private fun project(vararg modules: String): ProjectSnapshot {
        for (module in modules) Files.createDirectories(root.resolve(directory(module)))
        val projects =
            (listOf(":") + modules).joinToString(",") { path ->
                """{"projectPath":"$path","directory":"${directory(path)}"}"""
            }
        val targets = modules.joinToString(",") { path -> """{"id":"$path:main"}""" }
        Files.writeString(
            root.resolve("sarga.project.json"),
            """{"schemaVersion":1,"projects":[$projects],"targets":[$targets]}""",
        )
        return ProjectSnapshot(
            WorkspaceRef("hierarchy", root.toRealPath().toUri(), 1),
            SourceDialect.KOTLIN,
            emptyList(),
            null,
            emptyList(),
        )
    }

    private fun directory(module: String) = module.trimStart(':').replace(':', '/')
}
