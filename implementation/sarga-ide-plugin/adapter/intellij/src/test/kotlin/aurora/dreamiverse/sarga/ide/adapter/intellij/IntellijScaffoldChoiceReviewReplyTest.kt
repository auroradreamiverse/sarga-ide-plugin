package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Bytes
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.FileHash
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameStarterSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PublishedGameTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldFileReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRegistration
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldToolchain
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StarterGameCombination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.VfsUtil
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijScaffoldChoiceReviewReplyTest : IntellijNativeReplyTestCase() {
    private val controls get() = IntellijScaffoldChoices(requests)
    private val projects get() = project.service<IntellijProjectActions>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val capabilities = CapabilitySet(emptySet(), emptyMap(), "registered")
    private val snapshot =
        ProjectSnapshot(
            workspace,
            target.dialect,
            listOf(TargetModel(target, emptyList(), emptyList(), emptyList(), emptyList(), capabilities)),
            target,
            emptyList(),
            mapOf(":" to workspace.root, ":creative" to workspace.root.resolve("creative/")),
        )
    private val starter =
        ScaffoldStarter(
            "starter",
            3,
            "sdk-toolchain",
            "verified",
            listOf(":creative", ":course"),
            listOf(":course:client"),
            emptyList(),
            toolchain = ScaffoldToolchain("sdk-revision", "package-sha256", "9.7", "2.3", 21),
        )
    private val game = GameTarget(":course:client", "client", "macos", "arm64", "unreal-mac", "unreal-r9")
    private val desktop = GameStarterSelection("desktop", "unreal", "5.8.4", listOf(":course"), listOf(game))
    private val mobile =
        desktop.copy(
            combinationId = "android",
            targets = listOf(game.copy(targetId = ":course:tablet", platform = "android")),
        )
    private val unqualified =
        Diagnostic("PROFILE_MISSING", "error", "Register the tested Unreal profile.", null, null, null)

    fun testNewGameStarterShowsExactDesktopAndMobileEngineCombinationsAndSelectsNativeFacts() {
        val offered =
            starter.copy(
                gameCombinations =
                    listOf(
                        StarterGameCombination(desktop, SourceDialect.entries, emptyList()),
                        StarterGameCombination(mobile, listOf(SourceDialect.KOTLIN), listOf(unqualified)),
                    ),
            )
        val query = catalog("project", listOf(offered, starter.copy(wrapperMode = "preserve")))
        select("Sarga Starter") { labels ->
            assertEquals(3, labels.size)
            assertTrue(labels[0].contains("desktop · 5.8.4 · :course:client (macos)"))
            assertTrue(labels[1].contains("android · 5.8.4 · :course:tablet (android)"))
            assertTrue(labels[1].contains(unqualified.message))
            labels.first()
        }
        val selection = checkNotNull(interact { controls.starter(query) })
        assertEquals(desktop, selection.gameSelection)
        assertEquals(offered, selection.starter)
        assertEmpty(selection.prerequisites)
    }

    fun testStarterAndCombinationPrerequisitesAreBothReportedBeforeAnUnqualifiedGameCanBeSelected() {
        val issue = unqualified.copy(code = "GRADLE_MISSING", message = "Install the reviewed Gradle toolchain.")
        val offered =
            starter.copy(
                prerequisites = listOf(issue),
                gameCombinations = listOf(StarterGameCombination(mobile, SourceDialect.entries, listOf(unqualified))),
            )
        val query = catalog("project", listOf(offered))
        select("Sarga Starter") { labels -> labels.first() }
        val result = interact { runCatching { controls.starter(query) }.exceptionOrNull() }
        assertEquals("${issue.message}\n${unqualified.message}", result?.message)
    }

    fun testEmptyFallbackIsOfferedOnlyWhenTheSdkHasNoEmptyStarter() {
        val query = catalog("project", emptyList())
        select("Sarga Starter") { labels -> labels.single().also { assertEquals("Empty project", it) } }
        val choice = checkNotNull(interact { controls.starter(query) })
        assertNull(choice.starter)
        assertNull(choice.gameSelection)
    }

    fun testSdkEmptyStarterRetainsItsRevisionAndDoesNotCreateAnotherFallback() {
        val candidate = starter.copy(id = "empty", targetIds = emptyList())
        val query = catalog("project", listOf(candidate, starter))
        select("Sarga Starter") { labels ->
            assertEquals(2, labels.size)
            assertTrue(labels.last().contains("Gradle 9.7"))
            assertTrue(labels.last().contains(":course:client"))
            labels.single { it == "Empty project" }
        }
        assertEquals(candidate, interact { controls.starter(query) }?.starter)
    }

    fun testModuleOnlyOffersPreservedWrappersAndPermittedParent() {
        val module = starter.copy(wrapperMode = "preserve", parentModuleIds = listOf(":creative"))
        val query =
            catalog(
                "submodule",
                listOf(starter, module, module.copy(id = "foreign", parentModuleIds = listOf(":outside"))),
            )
        select("Sarga Starter") { labels ->
            assertEquals(listOf("starter · sdk-toolchain · Gradle 9.7 · preserve wrapper", "Empty submodule"), labels)
            labels.first()
        }
        assertEquals(module, interact { controls.starter(query, ":creative") }?.starter)
    }

    fun testSdkEmptyStarterWithIncompatibleWrapperDoesNotMaskMissingChoicesAsFallback() {
        val query = catalog("project", listOf(starter.copy(id = "empty", wrapperMode = "preserve")))
        withReview({ note ->
            assertEquals("Sarga returned no eligible selections.", note)
            0
        }) {
            assertNull(interact { controls.starter(query) })
        }
    }

    fun testOptionalSdkParentSelectionUsesPublishedTargetlessAndOwnedModulePaths() {
        select("Parent Gradle Module") { labels ->
            assertEquals(listOf(":creative", ":course"), labels)
            labels.first()
        }
        assertEquals(":creative", interact { controls.parent(snapshot, null, null) })
    }

    fun testExactParentQualifierDoesNotSubstituteTheTopLevelOrAnotherModule() {
        val choices = starter.copy(parentModuleIds = listOf(":", ":creative", ":course"))
        select("Parent Gradle Module") { labels -> labels.single().also { assertEquals(":course", it) } }
        assertEquals(":course", interact { controls.parent(snapshot, choices, ":course") })
        for (invalid in listOf(":", ":unknown", ":course:absent")) {
            val result = interact { runCatching { controls.parent(snapshot, choices, invalid) }.exceptionOrNull() }
            assertEquals("Choose an eligible published parent module for this starter.", result?.message)
        }
    }

    fun testParentSelectionAndStandaloneStarterCanBothBeCancelled() {
        select("Parent Gradle Module", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
        assertNull(interact { controls.parent(snapshot, starter, null) })
        val query = catalog("project", listOf(starter))
        select("Sarga Starter", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.last() }
        assertNull(interact { controls.starter(query) })
    }

    fun testScaffoldReviewShowsThePublishedToolchainParentGameTargetsAndDialect() {
        val approved = ScaffoldSelection("submodule", SourceDialect.JAVA, starter, ":creative", desktop)
        val registration =
            ScaffoldRegistration(":course", listOf(game.targetId), listOf(PublishedGameTarget("unreal", "5.8.4", game)))
        val plan =
            ScaffoldPlan(
                workspace,
                workspace.root.resolve("course/"),
                "review-r9",
                emptyList(),
                emptyList(),
                ScaffoldReview(emptyList(), listOf(registration), approved),
            )
        val proposed = controls.detail(plan)
        assertEquals(
            listOf(
                "starter (revision 3) · Java syntax · sdk-toolchain · Gradle 9.7 · verified wrapper · desktop · Parent :creative",
                "Register :course · :course:client",
                ":course:client · client · macos arm64 · 5.8.4 · unreal-mac",
            ),
            proposed.lines(),
        )
    }

    fun testLegacyAndCurrentScaffoldReviewsShowTheExactFilesThatWouldChange() {
        val generated = workspace.root.resolve("creative/Arrival.sarga")
        val settings = workspace.root.resolve("settings.gradle.kts")
        val prior = FileHash("sha256", "a".repeat(64))
        val next = FileHash("sha256", "b".repeat(64))
        val legacy =
            ScaffoldPlan(
                workspace,
                workspace.root.resolve("creative/"),
                "review-r9",
                listOf(
                    FileChange(generated, null, Bytes("fun arrival() = 8\n".encodeToByteArray())),
                    FileChange(settings, prior, Bytes("include(\":creative\")\n".encodeToByteArray())),
                ),
                emptyList(),
            )
        val files = listOf("Create ${Path.of(generated)}", "Update ${Path.of(settings)}")
        assertEquals(files, controls.detail(legacy).lines())

        val selected = ScaffoldSelection("module", SourceDialect.KOTLIN, starter.copy(toolchain = null), null)
        val current =
            legacy.copy(
                changes = emptyList(),
                review =
                    ScaffoldReview(
                        listOf(ScaffoldFileReview(generated, null, next), ScaffoldFileReview(settings, prior, next)),
                        emptyList(),
                        selected,
                    ),
            )
        assertEquals(
            listOf("starter (revision 3) · Kotlin syntax · sdk-toolchain · verified wrapper") + files,
            controls.detail(current).lines(),
        )
    }

    fun testScaffoldReviewCannotShowAnIncompleteSdkPlanAsApproved() {
        val rejected =
            ScaffoldPlan(
                workspace,
                workspace.root,
                "review-r9",
                emptyList(),
                listOf(unqualified, unqualified.copy(message = "Select the current wrapper.")),
            )
        val result = runCatching { controls.detail(rejected) }.exceptionOrNull()
        assertEquals("Register the tested Unreal profile.\nSelect the current wrapper.", result?.message)
    }

    fun testNewProjectAtAnInventoryModuleUsesItsExactPublishedDirectory() {
        val node = IntellijInventoryNode("Creative", snapshot, ":creative")
        nativeRead("currentProject", snapshot) { assertEquals(workspace, decode<WorkspaceRef>(it)) }
        nativeRead("projectStarters", listOf(starter)) { payload ->
            val offered = decode<ScaffoldStarterQuery>(payload)
            assertEquals(snapshot.declaredModules.getValue(":creative"), offered.parent)
            assertEquals(SourceDialect.JAVA, offered.dialect)
            assertEquals("project", offered.kind)
        }
        select("Sarga Project Dialect") { choices -> choices.single { it == "JAVA" } }
        select("Sarga Starter", DialogWrapper.CANCEL_EXIT_CODE) { it.first() }
        interact { projects.create("project", null, node) }
    }

    fun testNewProjectCannotUseAnArbitraryFileAsItsParentDirectory() {
        val scratch = Files.createTempDirectory("sarga-scaffold-parent-").toRealPath()
        val document = Files.writeString(scratch.resolve("notes.txt"), "Course notes")
        try {
            nativeRead("openProject", snapshot)
            select("Sarga Project Dialect") { choices -> choices.single { it == "KOTLIN" } }
            val file = checkNotNull(VfsUtil.findFile(document, true))
            val failure = interact { runCatching { projects.create("project", file) }.exceptionOrNull() }
            assertEquals("Select a folder for the new Sarga project.", failure?.message)
        } finally {
            Files.delete(document)
            Files.delete(scratch)
        }
    }

    fun testClickedFileChoosesTheDeepestDeclaredTargetlessSubmodule() =
        withNestedModules { model, file ->
            val exact = ":creative:lighting"
            val preserved =
                starter.copy(
                    wrapperMode = "preserve",
                    parentModuleIds = listOf(":creative", exact, ":course"),
                )
            nativeRead("openProject", model)
            nativeRead("projectStarters", listOf(preserved)) {
                assertEquals(
                    ScaffoldStarterQuery(model.workspace, model.workspace.root, "submodule", "sdk", model.dialect),
                    decode<ScaffoldStarterQuery>(it),
                )
            }
            select("Sarga Starter") { labels -> labels.single { it.startsWith("starter ·") } }
            select("Parent Gradle Module", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(exact), labels)
                labels.single()
            }
            interact { projects.create("submodule", file) }
            assertEquals("Lighting notes", Files.readString(file.toNioPath()))
        }

    fun testSelectedWorkspaceRootNeverBecomesTheParentGradleModule() =
        withNestedModules { model, _ ->
            val preserved =
                starter.copy(
                    wrapperMode = "preserve",
                    parentModuleIds = listOf(":", ":creative", ":course"),
                )
            val node = IntellijInventoryNode(model.workspace.id, model, ":")
            nativeRead("currentProject", model)
            nativeRead("projectStarters", listOf(preserved))
            select("Sarga Starter") { labels -> labels.single { it.startsWith("starter ·") } }
            select("Parent Gradle Module", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf(":creative", ":course"), labels)
                labels.last()
            }
            interact { projects.create("submodule", null, node) }
        }

    fun testProjectDeclarationUsesItsContainingFolderForTheNewProject() =
        withNestedModules { model, file ->
            val parent = file.toNioPath().parent
            val declaration = Files.writeString(parent.resolve("sarga.project.json"), "{}")
            val selected = checkNotNull(VfsUtil.findFile(declaration, true))
            nativeRead("openProject", model)
            nativeRead("projectStarters", listOf(starter)) {
                assertEquals(
                    ScaffoldStarterQuery(model.workspace, parent.toUri(), "project", "sdk", SourceDialect.JAVA),
                    decode<ScaffoldStarterQuery>(it),
                )
            }
            select("Sarga Project Dialect") { choices -> choices.single { it == "JAVA" } }
            select(
                "Sarga Starter",
                DialogWrapper.CANCEL_EXIT_CODE,
            ) { labels -> labels.single { it.startsWith("starter ·") } }
            interact { projects.create("project", selected) }
            assertEquals("{}", Files.readString(declaration))
        }

    fun testNewProjectWithoutASelectedResourceUsesTheDiscoveredWorkspaceRoot() {
        nativeRead("openProject", snapshot) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
        nativeRead("projectStarters", listOf(starter)) {
            assertEquals(
                ScaffoldStarterQuery(workspace, workspace.root, "project", "sdk", SourceDialect.KOTLIN),
                decode<ScaffoldStarterQuery>(it),
            )
        }
        select("Sarga Project Dialect") { choices -> choices.single { it == "KOTLIN" } }
        select(
            "Sarga Starter",
            DialogWrapper.CANCEL_EXIT_CODE,
        ) { labels -> labels.single { it.startsWith("starter ·") } }
        interact { projects.create("project", null) }
    }

    fun testCancellingNewProjectDialectDoesNotAskForAStarterFromTheOldDialect() {
        nativeRead("openProject", snapshot) {
            assertEquals(OpenProject(Path.of(checkNotNull(project.basePath)).toUri()), decode<OpenProject>(it))
        }
        select("Sarga Project Dialect", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf("KOTLIN", "JAVA"), labels)
            labels.last()
        }
        interact { projects.create("project", null) }
    }

    fun testNewSubmoduleWithoutAnActiveWorkspaceTargetUsesTheSelectedDeclaredParentAndDefaultSdk() {
        val noTargets = snapshot.copy(targets = emptyList(), active = null)
        val choice = IntellijInventoryNode("Creative", noTargets, module = ":creative")
        nativeRead("currentProject", noTargets) { assertEquals(workspace, decode<WorkspaceRef>(it)) }
        nativeRead(
            "projectStarters",
            listOf(starter.copy(wrapperMode = "preserve", parentModuleIds = listOf(":creative"))),
        ) {
            assertEquals(
                ScaffoldStarterQuery(workspace, workspace.root, "submodule", "sarga", SourceDialect.KOTLIN),
                decode<ScaffoldStarterQuery>(it),
            )
        }
        select("Sarga Starter") { labels -> labels.single { it.startsWith("starter ·") } }
        select("Parent Gradle Module", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
            assertEquals(listOf(":creative"), labels)
            labels.single()
        }
        interact { projects.create("submodule", null, choice) }
    }

    fun testCancellingModuleNameAfterStarterReviewDoesNotAskForAWriteApproval() {
        val selected = starter.copy(wrapperMode = "preserve")
        nativeRead("openProject", snapshot)
        catalog("module", listOf(selected))
        select("Sarga Starter") { labels -> labels.single { it.startsWith("starter ·") } }
        val dialogs =
            com.intellij.openapi.ui.TestDialogManager.setTestInputDialog { message ->
                assertEquals("Directory name", message)
                null
            }
        try {
            interact { projects.create("module", null) }
        } finally {
            com.intellij.openapi.ui.TestDialogManager
                .setTestInputDialog(dialogs)
        }
    }

    fun testInvalidDirectoryNameIsRejectedBeforeReviewingAChangeToTheProject() {
        val selected = starter.copy(wrapperMode = "preserve")
        nativeRead("openProject", snapshot)
        catalog("module", listOf(selected))
        select("Sarga Starter") { labels -> labels.single { it.startsWith("starter ·") } }
        val dialogues =
            com.intellij.openapi.ui.TestDialogManager
                .setTestInputDialog { "../creative" }
        try {
            val failure = interact { runCatching { projects.create("module", null) }.exceptionOrNull() }
            assertEquals("Use letters, digits, hyphens, or underscores in the directory name.", failure?.message)
        } finally {
            com.intellij.openapi.ui.TestDialogManager
                .setTestInputDialog(dialogues)
        }
    }

    private fun withNestedModules(exercise: (ProjectSnapshot, com.intellij.openapi.vfs.VirtualFile) -> Unit) {
        val root = Files.createTempDirectory("sarga-scaffold-parents-").toRealPath()
        val creative = Files.createDirectory(root.resolve("creative"))
        val lighting = Files.createDirectory(creative.resolve("lighting"))
        val notes = Files.writeString(lighting.resolve("notes.txt"), "Lighting notes")
        val owner = WorkspaceRef("course", root.toUri(), 9)
        val current = target.copy(workspace = owner)
        val model =
            snapshot.copy(
                workspace = owner,
                targets = snapshot.targets.map { it.copy(ref = current) },
                active = current,
                declaredModules =
                    mapOf(
                        ":" to owner.root,
                        ":creative" to creative.toUri(),
                        ":creative:lighting" to lighting.toUri(),
                    ),
            )
        try {
            exercise(model, checkNotNull(VfsUtil.findFile(notes, true)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun catalog(
        kind: String,
        candidates: List<ScaffoldStarter>,
    ): ScaffoldStarterQuery {
        val query = ScaffoldStarterQuery(workspace, workspace.root, kind, "sdk", SourceDialect.KOTLIN)
        nativeRead("projectStarters", candidates) { assertEquals(query, decode<ScaffoldStarterQuery>(it)) }
        return query
    }
}
