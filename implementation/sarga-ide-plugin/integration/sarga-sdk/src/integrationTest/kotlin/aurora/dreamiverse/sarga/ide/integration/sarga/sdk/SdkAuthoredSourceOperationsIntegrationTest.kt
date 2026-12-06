package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@Timeout(180)
class SdkAuthoredSourceOperationsIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_BUILD_ADMISSION_PROJECT", matches = ".+")
    fun bindsTheExactUnrealEntryAndRejectsChangedSourceAndSupportingFiles() {
        val root = fixture("SARGA_UNREAL_BUILD_ADMISSION_PROJECT")
        val workspace = WorkspaceRef("course-source-operations", root.toUri(), 1)
        SargaSdkAdapter().use { sdk ->
            val target = target(workspace, "course")
            val path = root.resolve("src/main/sarga/example/Course.sarga")
            val source = source(target, path)
            val point = source.text.indexOf("val calls").also { check(it >= 0) } + "val ".length
            val range = Range(point, point)
            val selected = checkNotNull(value(sdk.nativeSourceEntry(source, range)))
            assertEquals(":course-play", selected.entryId)
            assertEquals("editor", selected.role)
            assertEquals(path.toUri(), selected.location?.uri)
            assertEquals(range, selected.location?.range)
            assertEquals(source.version, selected.location?.revision)
            val action = value(sdk.actions(target)).single { it.id == "unreal-package-course" }
            assertEquals(action, selected.build)

            val changed = source.text.replace("class CoursePlan", "class ChangedPlan")
            check(changed != source.text)
            assertNull(value(sdk.nativeSourceEntry(source.copy(version = 2, text = changed), range)))
            val helper = source(target, path.resolveSibling("Support.sarga"))
            assertNull(value(sdk.nativeSourceEntry(helper, null)))
            assertEquals(action, value(sdk.actions(target)).single { it.id == action.id })
            assertEquals(source.text, Files.readString(path))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_BUILD_ADMISSION_PROJECT", matches = ".+")
    fun resolvesTheRegisteredCoursePipelineFromItsSavedDefinition() {
        val root = fixture("SARGA_UNREAL_BUILD_ADMISSION_PROJECT")
        val workspace = WorkspaceRef("course-pipeline-definition", root.toUri(), 1)
        SargaSdkAdapter().use { sdk ->
            val target = target(workspace, "course")
            val definition = source(target, root.resolve("course-artefacts.yaml"))
            val uses = value(sdk.sourcePipelineUses(definition, null, ownsSource = false))
            assertEquals(listOf(":course-artefacts"), uses.map { it.pipelineId })
            assertEquals(PipelineSourceRelation.DEFINITION, uses.single().relation)
            assertEquals(target, uses.single().target)
            val registration = source(target, root.resolve("sarga.run.json"))
            assertTrue(value(sdk.sourcePipelineUses(registration, null, ownsSource = false)).isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun attributesTheLotusPlanToItsQualifiedTypeAndSelectedDeclaration() {
        val root = fixture("SARGA_LOTUSRING_PROJECT").resolve("lotus-ring").toRealPath()
        val workspace = WorkspaceRef("lotus-source-operations", root.toUri(), 1)
        SargaSdkAdapter().use { sdk ->
            val target = target(workspace, "component-band")
            val path = root.resolve("src/main/sarga/artwork/lotus/assembly/LotusRingModel.sarga")
            val source = source(target, path)
            val offset = source.text.indexOf("class LotusBandPlan").also { check(it >= 0) } + "class ".length
            val entry = value(sdk.sourceRunEntries(source, Range(offset, offset))).single()
            assertEquals(":band", entry.selector)
            assertEquals("artwork.lotus.assembly.LotusBandPlan", entry.className)
            assertEquals(path.toUri(), entry.declaration.uri)
            assertEquals(source.version, entry.declaration.revision)
            assertTrue(entry.planEntry && entry.launchable && !entry.operationSource)
            assertEquals("ring-workspace", entry.instanceId)
            assertTrue(value(sdk.sourceRunEntries(source, Range(0, 0))).isEmpty())

            val renamed = source.text.replace("package artwork.lotus.assembly", "package artwork.lotus.scratch")
            check(renamed != source.text)
            assertTrue(value(sdk.sourceRunEntries(source.copy(version = 2, text = renamed), null)).isEmpty())
            assertEquals(source.text, Files.readString(path))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
    fun linksTheLotusAssemblyOnlyToPipelinesThatBindItsOwnedInstance() {
        val root = fixture("SARGA_LOTUSRING_PROJECT").resolve("lotus-ring").toRealPath()
        val workspace = WorkspaceRef("lotus-pipeline-consumers", root.toUri(), 1)
        SargaSdkAdapter().use { sdk ->
            val target = target(workspace, "direct-ring")
            val assembly = root.resolve("src/main/sarga/artwork/lotus/assembly")
            val authored = source(target, assembly.resolve("LotusRingAssembly.sarga"))
            val operation = value(sdk.sourceRunEntries(authored, null)).single()
            assertEquals(":lotus-ring-assembly-direct", operation.selector)
            assertTrue(operation.operationSource && !operation.planEntry)
            val uses = value(sdk.sourcePipelineUses(authored, null, ownsSource = true))
            val ring = uses.single { it.pipelineId == ":lotus-m1-ring" }
            assertEquals(PipelineSourceRelation.CONSUMER, ring.relation)
            assertEquals(target, ring.target)
            assertTrue(uses.none { it.pipelineId == ":lotus-photoshoot" })
            assertTrue(value(sdk.sourcePipelineUses(authored, null, ownsSource = false)).isEmpty())
            val schema = source(target, assembly.resolve("LotusRingAssemblySchema.sarga"))
            assertTrue(value(sdk.sourcePipelineUses(schema, null, ownsSource = true)).isEmpty())
        }
    }

    private fun fixture(variable: String): Path = Path.of(checkNotNull(System.getenv(variable))).toRealPath()

    private fun target(
        workspace: WorkspaceRef,
        target: String,
    ): TargetRef {
        val declarations = Path.of(workspace.root).resolve("sarga.project.json")
        val project = ObjectMapper().readTree(declarations.toFile())
        check(project.required("targets").any { it.required("id").textValue() == ":$target" })
        return TargetRef(
            workspace,
            ":",
            target,
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(declarations),
            SourceDialect.KOTLIN,
        )
    }

    private fun source(
        target: TargetRef,
        path: Path,
    ): SourceSnapshot = SourceSnapshot(target, path.toUri(), 1, Files.readString(path))

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
