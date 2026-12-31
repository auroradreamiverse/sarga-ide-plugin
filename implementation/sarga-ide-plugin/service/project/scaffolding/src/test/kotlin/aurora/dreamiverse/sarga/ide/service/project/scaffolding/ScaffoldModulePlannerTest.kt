package aurora.dreamiverse.sarga.ide.service.project.scaffolding

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleApproval
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldModuleSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

internal class ScaffoldModulePlannerTest {
    @TempDir
    lateinit var root: Path

    private val catalogue = ScaffoldCatalogue.bundled()

    @Test
    fun previewsAnEmptyModuleInItsDeclaredOwnerAndKeepsExistingDeclarations() {
        val project = game()
        val path = Path.of(project.workspace.root)
        val wrapper = Files.writeString(path.resolve("gradlew"), "# exact existing launcher")
        val settings = path.resolve("settings.gradle")
        val before = Files.readString(settings)
        val declaration = path.resolve("sarga.project.json")
        val declared = Files.readAllBytes(declaration)
        val original = moduleJson.readTree(declared)
        val selection = draft(project)
        val planner = ScaffoldModulePlanner(catalogue)
        val preview = planner.prepare(project, selection)
        val rows = preview.review.files.associateBy { it.relativePath }

        assertEquals(":levels:course:gameplay", preview.review.module.id)
        assertEquals("alias/maps/gameplay", preview.review.module.directory)
        assertNull(preview.review.module.targetId)
        assertEquals(setOf("alias/maps/gameplay/build.gradle.kts", "settings.gradle", "sarga.project.json"), rows.keys)
        assertEquals(scaffoldDigest(declared), rows.getValue("sarga.project.json").before?.digest)
        val planned = plannedText(preview, path, "settings.gradle")
        assertTrue(planned.startsWith(before))
        assertTrue(planned.contains("include(\":levels:course:gameplay\")\r\n"))
        assertTrue(
            planned.contains("project(\":levels:course:gameplay\").projectDir = file(\"alias/maps/gameplay\")\r\n"),
        )
        val graph = moduleJson.readTree(plannedText(preview, path, "sarga.project.json"))
        for (field in listOf(
            "targets",
            "projectMetadata",
            "dialect",
        )) {
            assertEquals(original.path(field), graph.path(field))
        }
        assertEquals(
            "alias/maps/gameplay",
            graph
                .path("projects")
                .last()
                .path("directory")
                .asText(),
        )
        assertEquals(preview.review, planner.prepare(project, selection).review)
        assertEquals(before, Files.readString(settings))
        assertEquals(declared.decodeToString(), Files.readString(declaration))
        assertEquals("# exact existing launcher", Files.readString(wrapper))
        assertFalse(Files.exists(Path.of(preview.review.destination)))
    }

    @Test
    fun previewsTheExactJavaSourceAndSargaTargetForAContentAssembly() {
        val project = game()
        val root = Path.of(project.workspace.root)
        val selection = draft(project).copy(layoutId = "content-assembly", name = "castle-yard")
        val plan = ScaffoldModulePlanner(catalogue).prepare(project, selection)
        val directory = "alias/maps/castle-yard"

        assertEquals(":levels:course:castle-yard:main", plan.review.module.targetId)
        assertTrue("$directory/unreal" in plan.review.directories)
        assertTrue("$directory/pipeline" in plan.review.directories)
        assertTrue("$directory/src/main/resources/measurement-sets" in plan.review.directories)
        val source = "$directory/src/main/sarga/sargaproject/m_castle_yard/StarterModel.sarga"
        assertTrue(plannedText(plan, root, source).contains("implements CreativeModelProvider"))
        val gradle = plannedText(plan, root, "$directory/build.gradle.kts")
        assertTrue(gradle.contains("GradleSourceDialect.JAVA"))
        assertTrue(gradle.contains("sargaproject.m_castle_yard.StarterModel"))
        val graph = moduleJson.readTree(plannedText(plan, root, "sarga.project.json"))
        val target = graph.path("targets").last()
        assertEquals(":levels:course:castle-yard:main", target.path("id").asText())
        assertEquals(
            "java",
            target
                .path("sourceRoots")
                .first()
                .path("dialect")
                .asText(),
        )
        assertFalse(Files.exists(Path.of(plan.review.destination)))
    }

    @Test
    fun rejectsADuplicateGradleRegistrationAndAChangedParentBeforePlanningAnyWrites() {
        val project = game()
        val root = Path.of(project.workspace.root)
        val plan = ScaffoldModulePlanner(catalogue)
        val original = draft(project)
        val settings = root.resolve("settings.gradle")
        val initialSettings = Files.readString(settings)
        Files.writeString(settings, initialSettings + "include ':levels:course:gameplay', ':other'\r\n")
        val duplicate = assertThrows(IllegalArgumentException::class.java) { plan.prepare(project, original) }
        assertTrue(duplicate.message.orEmpty().contains("already register module"))
        Files.writeString(settings, initialSettings)
        val before = plan.prepare(project, original).review
        Files.writeString(settings, initialSettings + "// author added a note\r\n")
        assertNotEquals(before.revision, plan.prepare(project, original).review.revision)

        Files.createDirectory(root.resolve("alias/other"))
        val declaration = root.resolve("sarga.project.json")
        Files.writeString(declaration, Files.readString(declaration).replace("alias/maps", "alias/other"))
        val changed = assertThrows(IllegalArgumentException::class.java) { plan.prepare(project, original) }
        assertTrue(changed.message.orEmpty().contains("Project declarations or starter layouts changed"))
        assertFalse(Files.exists(root.resolve("alias/maps/gameplay")))
        assertFalse(Files.exists(root.resolve("alias/other/gameplay")))
    }

    @Test
    fun createsADeclarationForAnEmptyLegacyProjectInThePreviewAndRejectsAnOccupiedDestination() {
        val path = root.toRealPath()
        Files.writeString(path.resolve("settings.gradle.kts"), "rootProject.name = \"Studio\"\n")
        val project =
            ProjectSnapshot(
                WorkspaceRef("legacy", path.toUri(), 1),
                SourceDialect.KOTLIN,
                emptyList(),
                null,
                emptyList(),
            )
        val options = ScaffoldModuleChoices(catalogue).context(project)
        val draft =
            ScaffoldModuleSelection(
                project.workspace,
                options.catalogueRevision,
                options.declarationRevision,
                options.parents.single(),
                "empty-module",
                "models",
            )
        val planner = ScaffoldModulePlanner(catalogue)
        val preview = planner.prepare(project, draft)
        val declaration = preview.review.files.single { it.relativePath == "sarga.project.json" }
        assertNull(declaration.before)
        val graph = moduleJson.readTree(plannedText(preview, path, "sarga.project.json"))
        assertEquals(listOf(":", ":models"), graph.path("projects").map { it.path("projectPath").asText() })
        assertTrue(graph.path("targets").isEmpty)
        assertFalse(Files.exists(path.resolve("sarga.project.json")))

        val folder = Files.createDirectory(Path.of(preview.review.destination))
        val owned = Files.writeString(folder.resolve("notes.txt"), "existing authored notes")
        assertThrows(IllegalArgumentException::class.java) { planner.prepare(project, draft) }
        assertEquals("existing authored notes", Files.readString(owned))
        assertFalse(Files.exists(path.resolve("sarga.project.json")))
    }

    @Test
    fun createsTheReviewedModuleAndRetainsUnrelatedProjectFiles() {
        val project = game()
        val path = Path.of(project.workspace.root)
        val wrapper = Files.writeString(path.resolve("gradlew"), "# exact existing launcher")
        val unrelated = Files.writeString(path.resolve("alias/maps/README.md"), "Course notes")
        val service = ScaffoldingService()
        val selection = draft(project).copy(layoutId = "content-assembly")
        val plan = (service.reviewModule(project, selection) as Result.Success).value

        val created = service.createModule(project, ScaffoldModuleApproval(selection, plan.revision))
        assertEquals(plan.destination, (created as Result.Success).value)
        for (change in plan.files) {
            assertEquals(change.after, ScaffoldValidator.hash(path.resolve(change.relativePath)))
        }
        assertTrue(plan.directories.all { Files.isDirectory(path.resolve(it)) })
        assertEquals("# exact existing launcher", Files.readString(wrapper))
        assertEquals("Course notes", Files.readString(unrelated))
        assertTrue(service.createModule(project, ScaffoldModuleApproval(selection, plan.revision)) is Result.Failure)
    }

    @Test
    fun leavesTheWorkspaceUntouchedWhenSettingsChangedAfterReview() {
        val project = game()
        val path = Path.of(project.workspace.root)
        val service = ScaffoldingService()
        val selection = draft(project)
        val plan = (service.reviewModule(project, selection) as Result.Success).value
        val settings = path.resolve("settings.gradle")
        val earlier = Files.readString(settings)
        val updated = earlier + "// authored after review"
        Files.writeString(settings, updated)

        val failure = service.createModule(project, ScaffoldModuleApproval(selection, plan.revision)) as Result.Failure
        assertTrue(failure.diagnostics.any { "preview changed" in it.message })
        assertEquals(updated, Files.readString(settings))
        assertEquals(
            plan.files
                .single {
                    it.relativePath == "sarga.project.json"
                }.before,
            ScaffoldValidator.hash(path.resolve("sarga.project.json")),
        )
        assertFalse(Files.exists(Path.of(plan.destination)))
    }

    private fun game(): ProjectSnapshot {
        val path = root.toRealPath()
        Files.createDirectories(path.resolve("alias/maps"))
        Files.writeString(
            path.resolve("settings.gradle"),
            "rootProject.name = 'Beacon'\r\ninclude(':levels:course')\r\n" +
                "project(':levels:course').projectDir = file('alias/maps')\r\n",
        )
        Files.writeString(
            path.resolve("sarga.ide.yaml"),
            "schemaVersion: 1\nprojectType: game\nlayout: game\nlayoutRevision: 1\n",
        )
        Files.writeString(
            path.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "java",
              "projectMetadata": {"label": "Beacon"},
              "projects": [{"projectPath": ":", "directory": ""}, {"projectPath": ":levels:course", "directory": "alias/maps"}],
              "targets": [{"id": ":levels:course:main", "kind": "LIBRARY", "providerClass": "example.Course"}]
            }
            """.trimIndent(),
        )
        return ProjectSnapshot(
            WorkspaceRef("beacon", path.toUri(), 2),
            SourceDialect.JAVA,
            emptyList(),
            null,
            emptyList(),
        )
    }

    private fun draft(project: ProjectSnapshot): ScaffoldModuleSelection {
        val choices = ScaffoldModuleChoices(catalogue).context(project)
        val parent = choices.parents.single { it.id == ":levels:course" }
        return ScaffoldModuleSelection(
            project.workspace,
            choices.catalogueRevision,
            choices.declarationRevision,
            parent,
            "empty-module",
            "gameplay",
        )
    }

    private fun plannedText(
        plan: LocalModulePlan,
        root: Path,
        relative: String,
    ): String =
        plan.changes
            .single { Path.of(it.path) == root.resolve(relative) }
            .after
            .toByteArray()
            .decodeToString()
}
