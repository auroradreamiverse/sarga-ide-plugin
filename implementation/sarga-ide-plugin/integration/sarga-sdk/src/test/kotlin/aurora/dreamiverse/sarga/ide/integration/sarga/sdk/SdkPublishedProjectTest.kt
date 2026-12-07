package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkPublishedProjectTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun rejectsRunDeclarationsReplacedAfterTheCourseTargetWasResolved() {
        val root = course()
        val path = root.resolve("sarga.run.json")
        val registered = """{"operations":[],"pipelines":[],"nativeBuildActions":[]}"""
        Files.writeString(path, registered)
        val project = checkNotNull(SdkPublishedProject.open(root))
        assertEquals(sdkIdeJson.readTree(registered), project.runDeclarations())
        assertTrue(project.isCurrent())

        Files.writeString(path, """{"pipelines":[{"id":":course-artefacts","source":"course-artefacts.yaml"}]}""")
        assertFalse(project.isCurrent())
        val stale = assertThrows(IllegalArgumentException::class.java) { project.runDeclarations() }
        assertEquals("Sarga changed its run declarations during discovery.", stale.message)
        assertTrue(checkNotNull(SdkPublishedProject.open(root)).isCurrent())
    }

    @Test
    fun repinsAnIdentityOnlyWorkspaceWhenItsRunDeclarationsArePublished() {
        val root = course()
        val project = checkNotNull(SdkPublishedProject.open(root))
        assertNull(project.runDeclarations())
        assertEquals(mapOf(":" to root, ":assets" to root.resolve("assets")), project.modules)

        Files.writeString(root.resolve("sarga.run.json"), """{"pipelines":[]}""")
        assertFalse(project.isCurrent())
        assertEquals(
            sdkIdeJson.readTree("""{"pipelines":[]}"""),
            checkNotNull(SdkPublishedProject.open(root)).runDeclarations(),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["sarga.build.json", "sarga.run.json"])
    fun rejectsMetadataThatDoesNotDeclareAnObject(file: String) {
        val root = course()
        Files.writeString(root.resolve(file), "[]")

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertEquals("Sarga published an invalid $file declaration.", rejected.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["0", "2", "1.0", "null", "\"1\""])
    fun rejectsAnUnsupportedProjectDeclarationVersion(version: String) {
        val root = course()
        change(root) { set<ObjectNode>("schemaVersion", sdkIdeJson.readTree(version)) }

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertEquals("Unsupported Sarga project declaration schema.", rejected.message)
    }

    @ParameterizedTest
    @ValueSource(strings = ["course", ":assets:", ":unregistered:course", ":editor"])
    fun rejectsInvalidAndDuplicateCourseTargetIds(id: String) {
        val root = course()
        change(root) { withArray("targets").addObject().put("id", id) }

        assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun refusesToResolveAProjectModuleThroughASymbolicLink() {
        val root = course()
        Files.createSymbolicLink(root.resolve("alias"), root.resolve("assets"))
        change(root) { withArray("projects").addObject().put("projectPath", ":alias").put("directory", "alias") }

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertTrue(rejected.message.orEmpty().contains("outside its canonical workspace"))
    }

    @Test
    fun rejectsTwoDirectoriesRegisteredToTheSameModule() {
        val root = course()
        Files.createDirectory(root.resolve("maps"))
        change(root) { withArray("projects").addObject().put("projectPath", ":assets").put("directory", "maps") }

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertEquals("Sarga published duplicate module :assets.", rejected.message)
    }

    @Test
    fun rejectsAProjectWhoseRootModuleRegistrationIsMissing() {
        val root = course()
        change(root) { withArray("projects").remove(0) }

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertEquals("Sarga project declarations must select their own root directory.", rejected.message)
    }

    @Test
    fun rejectsAResourceOnlyFlagThatIsNotBoolean() {
        val root = course()
        change(root) { (withArray("targets")[1] as ObjectNode).put("resourceOnly", "true") }

        val rejected = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }

        assertEquals("Sarga published an invalid resourceOnly value for :assets:court-library.", rejected.message)
    }

    @Test
    fun rejectsDirectoryAndOversizedRunDeclarationsBeforeParsing() {
        val root = course()
        val path = Files.createDirectory(root.resolve("sarga.run.json"))
        val directory = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }
        assertTrue(directory.message.orEmpty().contains("Sarga declaration must be a regular file"))

        Files.delete(path)
        Files.writeString(path, " ".repeat(4 * 1024 * 1024 + 1))
        val oversized = assertThrows(IllegalArgumentException::class.java) { SdkPublishedProject.open(root) }
        assertTrue(oversized.message.orEmpty().contains("Sarga declaration exceeds the SDK document limit"))
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(strings = ["target", "workspace"])
    fun preservesTheSdkDenialEvenWhenDiscoveringATargetlessWorkspace(scope: String) {
        val root = course()
        if (scope == "workspace") change(root) { putArray("targets") }
        SdkRequestReplay(root, "editor").use { replay ->
            replay.announceSession("recorded-project-discovery")
            replay.fail("capabilities.list", "PROJECT_TARGET_NOT_AVAILABLE")

            val result = SdkDeclaredTargets(replay.channel).read(SourceDialect.KOTLIN) as Result.Failure

            assertEquals("PROJECT_TARGET_NOT_AVAILABLE", result.diagnostics.single().code)
            assertEquals(1L, replay.requestCount())
            val payload = replay.payload(0)
            if (scope == "workspace") {
                assertEquals(listOf("editor.analyze"), payload.strings("operationIds"))
            } else {
                assertFalse(payload.has("operationIds"))
            }
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun rejectsADiscoveryResponseWithoutPublishedFactsForTheSelectedTarget() {
        val root = course()
        SdkRequestReplay(root, "editor").use { replay ->
            replay.announceSession("recorded-project-discovery")
            val requests = replay.channel.ide.projectRequests(replay.target)
            val page = sdkIdeJson.createObjectNode().put("revision", "course-target-facts")
            val operation =
                page
                    .putArray("items")
                    .addObject()
                    .put("operationId", "editor.analyze")
                    .put("state", "supported")
                    .put("contractVersion", SDK_IDE_SCHEMA)
            val effective = operation.putObject("effectiveScope").put("revision", "course-target-facts")
            requests.exportScope.second.forEach { (key, value) -> effective.put(key, value) }
            replay.respond("capabilities.list", page)

            val result = SdkDeclaredTargets(replay.channel).read(SourceDialect.KOTLIN) as Result.Failure

            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.project-declarations", diagnostic.code)
            assertTrue(diagnostic.message.contains("did not return published project facts for :editor"))
            assertEquals(1L, replay.requestCount())
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun rejectsAnSdkThatCannotSupplyPublishedTargetFacts() {
        val root = course()
        SdkRequestReplay(root, "editor", commands = setOf("compile")).use { replay ->
            val result = SdkDeclaredTargets(replay.channel).read(SourceDialect.KOTLIN) as Result.Failure

            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.unsupported", diagnostic.code)
            assertTrue(diagnostic.message.contains("published project target facts"))
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX, OS.MAC)
    fun reportsThePublishedModuleDirectoryThatNoLongerExists() {
        val root = course()
        Files.move(root.resolve("assets"), root.resolve("old-assets"))
        SdkRequestReplay(root, "editor").use { replay ->
            val result = SdkDeclaredTargets(replay.channel).read(SourceDialect.KOTLIN) as Result.Failure

            val diagnostic = result.diagnostics.single()
            assertEquals("sdk.project-declarations", diagnostic.code)
            assertTrue(diagnostic.message.contains(root.resolve("assets").toString()))
            assertEquals(0L, replay.requestCount())
        }
    }

    @Test
    fun keepsThePublishedComponentKindAndTheVerifiedArchiveOnBothDependencyScopes() {
        val root = course()
        val target = checkNotNull(SdkPublishedProject.open(root)).targets.last()
        val libs = Files.createDirectory(root.resolve("libs"))
        val archive = libs.resolve("court-geometry.jar")
        val original = checkNotNull(javaClass.getResourceAsStream("/sdk-build-observations/plan.jar"))
        original.use { Files.copy(it, archive) }
        val facts = recordedFacts()
        val library =
            sdkIdeJson
                .createObjectNode()
                .put("id", "course.scenes:court-geometry:1")
                .put("kind", "component")
                .put("archivePath", "libs/court-geometry.jar")
                .put("sha256", artefactDigest(archive))
        facts.putArray("compileLibraries").add(library)
        facts.putArray("runtimeLibraries").add(library)

        val model = SdkDeclaredTargetFacts(root, target).model(targetRef(root, target), facts, available())

        assertEquals(listOf("compile", "runtime"), model.dependencies.map { it.scope })
        for (export in model.dependencies) {
            assertEquals("moduleComponent", export.kind)
            assertEquals(archive.toUri(), export.binary?.uri)
            assertEquals(artefactDigest(archive), export.binary?.identity)
        }
    }

    @ParameterizedTest
    @EnabledOnOs(OS.LINUX, OS.MAC)
    @ValueSource(strings = ["absolute", "sibling", "linked"])
    fun rejectsPublishedSourceRootsThatEscapeTheOwningModule(locator: String) {
        val root = course()
        val target = checkNotNull(SdkPublishedProject.open(root)).targets.last()
        val shared = Files.createDirectory(root.resolve("shared"))
        val facts = recordedFacts()
        val source = facts.withArray("sourceSets").first() as ObjectNode
        val path =
            when (locator) {
                "absolute" -> {
                    target.directory.resolve("src/main/sarga").toString()
                }

                "sibling" -> {
                    "../shared"
                }

                else -> {
                    Files.createSymbolicLink(target.directory.resolve("shared"), shared)
                    "shared/scene"
                }
            }
        source.put("sargaRoot", path)

        val denied =
            assertThrows(IllegalArgumentException::class.java) {
                SdkDeclaredTargetFacts(root, target).model(targetRef(root, target), facts, available())
            }

        val message = if (locator == "linked") "path linked outside" else "path outside"
        assertTrue(denied.message.orEmpty().contains(message))
    }

    @Test
    fun rejectsAnUnknownPublishedDependencyKindBeforeOfferingAnAttachment() {
        val root = course()
        val target = checkNotNull(SdkPublishedProject.open(root)).targets.last()
        val facts = recordedFacts()
        facts
            .putArray("compileLibraries")
            .addObject()
            .put("id", "course:unknown")
            .put("kind", "native-object")

        val denied =
            assertThrows(IllegalStateException::class.java) {
                SdkDeclaredTargetFacts(root, target).model(targetRef(root, target), facts, available())
            }

        assertEquals("Sarga returned an unknown declared dependency kind.", denied.message)
    }

    private fun recordedFacts(): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-runtime-replies/course-capability-pages.json")).use {
            sdkIdeJson.readTree(it).first().required("projectFacts") as ObjectNode
        }

    private fun targetRef(
        root: Path,
        target: SdkPublishedTarget,
    ): TargetRef =
        TargetRef(
            WorkspaceRef("course", root.toUri(), 1),
            target.module,
            target.name,
            root.resolve("sarga").toString(),
            "course-graph",
            SourceDialect.KOTLIN,
            target.directory.toUri(),
        )

    private fun available(): CapabilitySet = CapabilitySet(setOf("editor.analyze"), emptyMap(), "course-facts")

    private fun course(): Path {
        val root = temporary.toRealPath()
        Files.createDirectory(root.resolve("assets"))
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion":1,
              "projects":[{"projectPath":":","directory":""},{"projectPath":":assets","directory":"assets"}],
              "targets":[{"id":":editor"},{"id":":assets:court-library","resourceOnly":true}]
            }
            """.trimIndent(),
        )
        return root
    }

    private fun change(
        root: Path,
        update: ObjectNode.() -> Unit,
    ) {
        val path = root.resolve("sarga.project.json")
        val manifest = sdkIdeJson.readTree(path.toFile()) as ObjectNode
        manifest.update()
        sdkIdeJson.writeValue(path.toFile(), manifest)
    }
}
