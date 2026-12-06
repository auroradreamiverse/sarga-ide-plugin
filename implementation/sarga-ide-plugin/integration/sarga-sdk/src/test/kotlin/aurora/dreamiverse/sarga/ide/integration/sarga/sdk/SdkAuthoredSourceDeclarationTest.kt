package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkAuthoredSourceDeclarationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun keepsAnEmptyOrUnrelatedRunRegistrationFromOfferingAPlan() {
        val course = course()
        val source = source(course, "src/main/sarga/example/Course.sarga")
        connection(course).use { sdk ->
            val runs = SdkSourceRunEntries(sdk)
            val pipelines = SdkSourcePipelineUses(sdk)
            assertTrue(value(runs.read(source, null)).isEmpty())
            assertTrue(value(pipelines.read(source, null, ownsSource = true)).isEmpty())

            val unrelated = operation("example.OtherCourse", model = "other-course")
            publish(course, """{"operations":[$unrelated],"pipelines":[]}""")
            assertTrue(value(runs.read(source, null)).isEmpty())
            assertTrue(value(pipelines.read(source, null, ownsSource = true)).isEmpty())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["example..CoursePlan", "example.3Course", "example.Course/Plan", "example.Course Plan"])
    fun refusesToPassAnInvalidPublishedClassNameToEditorNavigation(name: String) {
        val course = course()
        val source = source(course, "src/main/sarga/example/Course.sarga")
        publish(course, """{"operations":[${operation(name)}]}""")
        connection(course).use { sdk ->
            val result = SdkSourceRunEntries(sdk).read(source, null)
            assertDiagnostic("sdk.source-run-declarations", result)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["duplicate task", "qualified local id", "nonarray operations"])
    fun rejectsAnInvalidPublishedRunSelection(reason: String) {
        val course = course()
        val source = source(course, "src/main/sarga/example/Course.sarga")
        val registered = operation("example.CoursePlan")
        val operations =
            when (reason) {
                "duplicate task" -> "[$registered,$registered]"
                "qualified local id" -> "[${operation("example.CoursePlan", task = ":course-play")}]"
                else -> "{}"
            }
        publish(course, """{"operations":$operations}""")
        connection(course).use { sdk ->
            assertDiagnostic("sdk.source-run-declarations", SdkSourceRunEntries(sdk).read(source, null))
        }
    }

    @Test
    fun linksTheSavedPipelineDefinitionAndADeclaredProjectInput() {
        val course = course()
        val yaml = source(course, "pipelines/course-artefacts.yaml")
        val material = source(course, "media/Beacon.png")
        publish(
            course,
            """
            {
              "pipelines":[{
                "id":":course-artefacts","source":"pipelines/course-artefacts.yaml",
                "inputs":[{"path":"media/Beacon.png"}]
              }]
            }
            """.trimIndent(),
        )
        connection(course).use { sdk ->
            val pipelines = SdkSourcePipelineUses(sdk)
            val definition = value(pipelines.read(yaml, null, ownsSource = false)).single()
            val consumer = value(pipelines.read(material, null, ownsSource = false)).single()
            assertEquals(PipelineSourceRelation.DEFINITION, definition.relation)
            assertEquals(PipelineSourceRelation.CONSUMER, consumer.relation)
            assertEquals(definition.pipelineId, consumer.pipelineId)
            assertEquals(course, consumer.target)
        }
    }

    @Test
    fun skipsPipelineLocatorsThatAreAbsoluteOrNormalizeAcrossADirectory() {
        val course = course()
        val asset = source(course, "media/Beacon.png")
        val absolute = sdkIdeJson.writeValueAsString(Path.of(asset.uri).toString())
        publish(
            course,
            """
            {"pipelines":[
              {"id":":absolute","source":$absolute},
              {"id":":noncanonical","inputs":[{"path":"pipelines/../media/Beacon.png"}]}
            ]}
            """.trimIndent(),
        )
        connection(course).use { sdk ->
            assertTrue(value(SdkSourcePipelineUses(sdk).read(asset, null, ownsSource = false)).isEmpty())
        }
    }

    @Test
    fun refusesToOfferAnOwningPipelineWhenItsModelRegistrationIsInvalid() {
        val course = course()
        val source = source(course, "src/main/sarga/example/Course.sarga")
        publish(
            course,
            """
            {
              "operations":{},
              "pipelines":[{"id":":course-artefacts","models":{"project":{"target":":course"}}}]
            }
            """.trimIndent(),
        )
        connection(course).use { sdk ->
            val result = SdkSourcePipelineUses(sdk).read(source, null, ownsSource = true)
            assertDiagnostic("sdk.source-run-declarations", result)
        }
    }

    private fun course(): TargetRef {
        val root = sandbox.toRealPath()
        val manifest = root.resolve("sarga.project.json")
        Files.writeString(
            manifest,
            """
            {"schemaVersion":1,"projects":[{"projectPath":":","directory":""}],"targets":[{"id":":course"}]}
            """.trimIndent(),
        )
        val workspace = WorkspaceRef("course", root.toUri(), 1)
        return TargetRef(
            workspace,
            ":",
            "course",
            root.resolve("sarga").toString(),
            artefactDigest(manifest),
            SourceDialect.KOTLIN,
        )
    }

    private fun source(
        target: TargetRef,
        path: String,
    ): SourceSnapshot = SourceSnapshot(target, Path.of(target.workspace.root).resolve(path).toUri(), 1, "")

    private fun publish(
        target: TargetRef,
        text: String,
    ) {
        Files.writeString(Path.of(target.workspace.root).resolve("sarga.run.json"), text)
    }

    private fun operation(
        plan: String,
        task: String = "course-play",
        model: String = "course",
    ): String =
        """
        {
          "planEntry":"$plan",
          "declaration":{
            "task":{"projectPath":":","localId":"$task"},
            "modelTarget":{"projectPath":":","localId":"$model"}
          }
        }
        """.trimIndent()

    private fun connection(target: TargetRef): SdkConnection =
        SdkConnection(Path.of(target.sdk), target.workspace, "unstarted", emptySet(), emptySet())

    private fun <T> value(result: Result<T>): T = (result as Result.Success).value

    private fun assertDiagnostic(
        code: String,
        result: Result<*>,
    ) {
        val failure = assertInstanceOf(Result.Failure::class.java, result)
        assertEquals(code, failure.diagnostics.single().code)
    }
}
