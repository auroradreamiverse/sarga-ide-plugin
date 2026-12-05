package aurora.dreamiverse.sarga.ide.service.execution.build

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ARTEFACT_PROJECT", matches = ".+")
@Timeout(COURSE_GENERATE_TIMEOUT_SECONDS)
class NativeUnrealGenerationIntegrationTest {
    @TempDir
    lateinit var sandbox: Path
    private val json = ObjectMapper()

    @Test
    fun generatesTheReviewedCourseDescriptorWithItsNativeReceipt() {
        val root = sandbox.toRealPath()
        val baseline = installedBaseline()
        val target = arrangeCourse(root, baseline)
        SargaSdkAdapter().use { sdk ->
            GradleAdapter().use { gradle ->
                val build = BuildService(gradle, sdk)
                val offered = value(build.actions(target)).single { it.id == ACTION }
                val native = checkNotNull(offered.native)
                assertEquals(baseline, native.engineBaseline)
                assertEquals("editor", native.role)
                assertEquals(listOf("generate"), offered.stages)
                assertTrue(native.inputIds.isEmpty())
                val grant = ActionGrant(target.workspace, ACTION, true, offered.selectionFingerprint, "approved")
                val request =
                    BuildRequest(
                        target,
                        offered.variant,
                        native.role,
                        offered.platform,
                        offered.architecture,
                        offered.profile,
                        ACTION,
                        grant,
                        offered,
                    )
                val prerequisites = value(build.validate(request))
                val events = build.build(request).events().use { it.toList() }
                val terminal = events.last()
                if (prerequisites.isNotEmpty()) {
                    assertEquals(OperationPhase.FAILED, terminal.phase)
                    assertTrue(terminal.outputs.isEmpty())
                    assertEquals(prerequisites, terminal.diagnostics)
                } else {
                    val result = value(checkNotNull(terminal.terminal))
                    assertEquals(OperationPhase.COMPLETED, terminal.phase)
                    val receipt = result.produced.single { Path.of(it.uri).fileName.toString() == "Course.uproject" }
                    val evidence = checkNotNull(receipt.buildEvidence)
                    assertEquals("descriptor", evidence.stageId)
                    assertEquals("unreal", evidence.toolchain)
                    assertTrue(Files.isRegularFile(Path.of(receipt.uri)))
                    assertTrue(events.any { it.stage == "descriptor/generate" && receipt in it.outputs })

                    val withUnexpectedInput = request.copy(inputReceipts = mapOf("project" to receipt))
                    val updatedGrant = grant.copy(selectionFingerprint = withUnexpectedInput.approvalFingerprint)
                    val reviewed = withUnexpectedInput.copy(grant = updatedGrant)
                    val declined = build.build(reviewed).events().use { it.toList().single() }
                    assertEquals(OperationPhase.FAILED, declined.phase)
                    assertEquals("build.inputs", declined.diagnostics.single().code)
                    assertTrue(declined.outputs.isEmpty())
                }
            }
        }
    }

    private fun arrangeCourse(
        root: Path,
        baseline: String,
    ): TargetRef {
        val source = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_ARTEFACT_PROJECT")))
        val plans = Files.createDirectories(root.resolve("build/plans"))
        Files.copy(source.resolve("build/plans/course-descriptor.splan"), plans.resolve("course-descriptor.splan"))
        Files.copy(source.resolve("sarga.build.json"), root.resolve("sarga.build.json"))
        Files.walk(source.resolve("src")).use { paths ->
            paths.forEach { path -> Files.copy(path, root.resolve(source.relativize(path))) }
        }
        val project = json.readTree(source.resolve("sarga.project.json").toFile())
        val declared = project.path("targets").single { it.path("id").asText() == ":course" } as ObjectNode
        declared.set<ObjectNode>(
            "gameTarget",
            json
                .createObjectNode()
                .put("engine", "unreal")
                .put("engineBaseline", baseline)
                .put("role", "editor")
                .put("platform", "Mac")
                .put("abi", "arm64")
                .put("toolProfileId", "unreal-editor")
                .put("toolProfileRevision", baseline),
        )
        json.writeValue(root.resolve("sarga.project.json").toFile(), project)
        Files.writeString(root.resolve("sarga.run.json"), declarations)
        Files.writeString(root.resolve("course-artefacts.yaml"), workflow)
        val workspace = WorkspaceRef("course-native-generate", root.toUri(), 1)
        return TargetRef(
            workspace,
            ":",
            "course",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            "course-native-generate",
            SourceDialect.KOTLIN,
        )
    }

    private fun installedBaseline(): String {
        val home = System.getenv("SARGA_UNREAL_HOME") ?: "/Users/Shared/Epic Games/UE_5.8"
        val version = json.readTree(Path.of(home, "Engine", "Build", "Build.version").toFile())
        val parts =
            listOf(
                "MajorVersion",
                "MinorVersion",
                "PatchVersion",
            ).joinToString(".") { version.required(it).asText() }
        return "unreal-$parts-${version.required("Changelist").asText()}"
    }

    private companion object {
        const val ACTION = "unreal-generate-course"

        fun <T> value(result: Result<T>): T =
            when (result) {
                is Result.Success -> result.value
                is Result.Failure -> error(result.diagnostics.joinToString { it.message })
            }

        val declarations =
            """
            {
              "pipelines": [{
                "id": ":course-artefacts", "source": "course-artefacts.yaml", "resultsRoot": "build/results/course-artefacts",
                "catalogues": [{"capabilityId": "sarga.unreal", "id": "sarga.unreal.game", "version": 1}]
              }],
              "nativeBuildActions": [{
                "id": "unreal-generate-course", "target": ":course", "variant": "development",
                "pipeline": ":course-artefacts", "stage": "descriptor", "kinds": ["generate"], "entries": []
              }]
            }
            """.trimIndent()

        val workflow =
            """
            schema_version: 1
            pipeline:
              id: course-artefacts
              version: 1
              steps:
                descriptor:
                  uses: {id: sarga.unreal.project, version: 1}
                  bindings:
                    plan:
                      literal:
                        type: {id: sarga.artifact.uri, version: 1}
                        payload: build/plans/course-descriptor.splan
              outputs:
                descriptor:
                  binding: {step: descriptor, output: project}
                  destination: Course.uproject
            """.trimIndent()
    }
}

private const val COURSE_GENERATE_TIMEOUT_SECONDS = 120L
