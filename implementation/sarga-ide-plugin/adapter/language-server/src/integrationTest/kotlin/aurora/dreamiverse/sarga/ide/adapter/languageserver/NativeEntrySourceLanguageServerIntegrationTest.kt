package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DestinationBuildQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceSymbolParams
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(NATIVE_SOURCE_TEST_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_LSP_V9_COURSE_PROJECT", matches = ".+")
class NativeEntrySourceLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun keepsCourseTargetTheOwnerWhenNoNativeBuildActionIsPublished() {
        val project = copyPublishedCourse()
        editNativeActions(project) { it.remove(0) }
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val snapshot = value(server.openProject(OpenProject(project.toUri())))
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val catalogue = value(server.buildActions(target))
            assertTrue(catalogue.none { it.native != null })
            val menu = value(server.actionContext(ActionContextSelection(ActionContextSubject(target = target))))
            val game = menu.actions.single { it.id == "game.build" }
            assertTrue(game.candidates.isNotEmpty())
            assertTrue(game.candidates.all { it.target == target })
            assertEquals(catalogue, game.candidates.mapNotNull { it.buildAction })
            val packages = menu.actions.single { it.id == "game.package" }
            assertTrue(packages.candidates.isEmpty())
            assertEquals("actions.prerequisite", packages.diagnostic?.code)
            for (method in listOf("game.run", "game.debug")) {
                val entry =
                    menu.actions
                        .single { it.id == method }
                        .candidates
                        .single()
                assertEquals(target, entry.target)
                assertNull(entry.entryId)
                assertNotNull(entry.diagnostic)
            }
            assertTrue(
                menu.actions
                    .single { it.id == "game.results" }
                    .candidates
                    .any { it.target == target },
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun surfacesTheNativeBuildCatalogueErrorOnTheExactCourseTarget() {
        val project = copyPublishedCourse()
        editNativeActions(project) { it.add(it[0].deepCopy()) }
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val snapshot = value(server.openProject(OpenProject(project.toUri())))
            val target = snapshot.targets.single { it.ref.target == "course" }.ref
            val rejected = await(server.buildActions(target))
            assertNull(rejected.value)
            val problem = rejected.diagnostics.first()
            assertTrue(problem.message.contains("unique", ignoreCase = true)) { problem.message }
            val menu = value(server.actionContext(ActionContextSelection(ActionContextSubject(target = target))))
            val build = menu.actions.single { it.id == "game.build" }
            val candidate = build.candidates.single()
            assertEquals(target, candidate.target)
            assertEquals(problem, candidate.diagnostic)
            assertNull(candidate.buildAction)
            assertEquals(problem, build.diagnostic)
            assertTrue(
                menu.actions
                    .single { it.id == "game.package" }
                    .candidates
                    .isEmpty(),
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun withholdsNativeSourceActionsForASavedSourceWithAnInvalidCatalogue() {
        val project = copyPublishedCourse()
        editNativeActions(project) { it.add(it[0].deepCopy()) }
        val file = project.resolve("src/main/sarga/example/Course.sarga")
        val authored = Files.readString(file)
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(project.toUri())))
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val rejected = await(server.buildActions(target))
            assertNull(rejected.value)
            val selection = ActionContextSelection(ActionContextSubject(resource = file.toUri()), opened.workspace)
            val menu = value(server.actionContext(selection))
            val owning =
                menu.actions
                    .single { it.id == "build.owning-target" }
                    .candidates
                    .single()
            assertEquals(target, owning.target)
            assertEquals(rejected.diagnostics.first(), owning.diagnostic)
            assertTrue(menu.actions.none { it.id == "game.run" || it.id == "game.debug" })
            assertEquals(authored, Files.readString(file))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun locatesSavedSymbolsAcrossMissingAndEmptyDeclaredSourceRoots() {
        val project = copyPublishedCourse()
        val authored = project.resolve("src/main/sarga/example/Course.sarga")
        val declaration = project.resolve("sarga.project.json")
        val model = JsonParser.parseString(Files.readString(declaration)).asJsonObject
        val row = model.getAsJsonArray("targets")[0].asJsonObject
        val roots = row.getAsJsonArray("sourceRoots")
        val template = roots[0].asJsonObject
        val empty = Files.createDirectories(project.resolve("review/sarga"))
        Files.writeString(empty.resolve("review-notes.md"), "# Course review")
        roots.remove(0)
        for ((key, location) in listOf("absent" to "removed", "empty" to "review")) {
            roots.add(
                template.deepCopy().apply {
                    addProperty("id", key)
                    addProperty("sargaRoot", "$location/sarga")
                    addProperty("kotlinRoot", "$location/kotlin")
                },
            )
        }
        roots.add(template)
        Files.writeString(declaration, model.toString())
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            value(server.openProject(OpenProject(project.toUri())))
            val symbols = await(server.workspaceService.symbol(WorkspaceSymbolParams("CoursePlan")))
            val saved =
                symbols.map(
                    { entries -> entries.map { Triple(it.name, it.location.uri, it.kind) } },
                    { entries ->
                        entries.map {
                            Triple(
                                it.name,
                                it.location.map({ ref -> ref.uri }, { ref -> ref.uri }),
                                it.kind,
                            )
                        }
                    },
                )
            val uri = authored.toUri().toString()
            assertEquals(Triple("CoursePlan", uri, SymbolKind.Class), saved.single { it.third == SymbolKind.Class })
            assertTrue(saved.all { it.first == "CoursePlan" && it.second == uri })
            Files.move(authored, authored.resolveSibling("Course.sarga.backup"))
            val missing = await(server.workspaceService.symbol(WorkspaceSymbolParams("CoursePlan")))
            assertTrue(missing.map({ it.isEmpty() }, { it.isEmpty() }))
        }
    }

    private fun copyPublishedCourse(): Path {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val project = sandbox.toRealPath()
        for (name in listOf(
            "sarga.build.json",
            "sarga.project.json",
            "sarga.run.json",
            "course-package-preview.yaml",
        )) {
            Files.copy(retained.resolve(name), project.resolve(name))
        }
        retained.resolve("src").toFile().copyRecursively(project.resolve("src").toFile())
        val nativeProject = project.resolve("native/Course.uproject")
        Files.createDirectories(nativeProject.parent)
        Files.copy(retained.resolve("native/Course.uproject"), nativeProject)
        return project
    }

    private fun editNativeActions(
        project: Path,
        change: (JsonArray) -> Unit,
    ) {
        val path = project.resolve("sarga.run.json")
        val model = JsonParser.parseString(Files.readString(path)).asJsonObject
        change(model.getAsJsonArray("nativeBuildActions"))
        Files.writeString(path, model.toString())
    }

    @Test
    fun bindsCourseRunAndDebugToTheSavedAuthoredPointBeforePackaging() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_V9_COURSE_PROJECT"))).toRealPath()
        val path = project.resolve("src/main/sarga/example/Course.sarga")
        val source = Files.readString(path)
        val point = source.indexOf("val calls").also { check(it >= 0) } + "val ".length
        session { server, editor ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val documents = server.textDocumentService
            val document = TextDocumentItem(path.toUri().toString(), "sarga-kotlin", 1, source)
            documents.didOpen(DidOpenTextDocumentParams(document))
            editor.diagnostics.next(NATIVE_SOURCE_RPC_SECONDS)

            val sourceSelection = ActionContextSource(path.toUri(), 1, Range(point, point))
            val selection = ActionContextSelection(ActionContextSubject(source = sourceSelection), opened.workspace)
            val context = value(server.actionContext(selection))
            val run =
                context.actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single()
            val debug =
                context.actions
                    .single { it.id == "game.debug" }
                    .candidates
                    .single()
            val built = value(server.buildActions(target)).single { it.id == "unreal-package-course" }
            assertNativeEntry(run, target, built, sourceSelection)
            assertNativeEntry(debug, target, built, sourceSelection)

            val savedSelection = ActionContextSelection(ActionContextSubject(resource = path.toUri()), opened.workspace)
            val saved =
                value(server.actionContext(savedSelection))
                    .actions
                    .single { it.id == "game.run" }
                    .candidates
                    .single()
            assertNotNull(saved.nativeEntryLocation?.contentDigest)
            assertNull(saved.nativeEntryLocation?.revision)

            val helper = path.resolveSibling("Support.sarga")
            val supporting = ActionContextSelection(ActionContextSubject(resource = helper.toUri()), opened.workspace)
            assertOwningBuildOnly(value(server.actionContext(supporting)), "supporting source")

            val changed = source.replace("class CoursePlan", "class ChangedPlan")
            check(changed != source)
            documents.didChange(
                DidChangeTextDocumentParams(
                    VersionedTextDocumentIdentifier(document.uri, 2),
                    listOf(TextDocumentContentChangeEvent(changed)),
                ),
            )
            editor.diagnostics.next(NATIVE_SOURCE_RPC_SECONDS)
            val modified = selection.copy(subject = ActionContextSubject(source = sourceSelection.copy(version = 2)))
            assertOwningBuildOnly(value(server.actionContext(modified)), "unsaved source")
            assertEquals(source, Files.readString(path))
        }
    }

    @Test
    fun keepsNativeTargetActionsScopedToThePublishedBuildRolesAndDestinations() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_V9_COURSE_PROJECT"))).toRealPath()
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(project.toUri())))
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val request = ActionContextSelection(ActionContextSubject(target = target), opened.workspace)
            val context = value(server.actionContext(request))
            assertEquals(target, context.scope.preferredTarget)
            val catalogue = value(server.buildActions(target))
            val offeredBuilds =
                context.actions
                    .single { it.id == "game.build" }
                    .candidates
                    .map { it.buildAction }
            assertEquals(catalogue, offeredBuilds)
            val packages = context.actions.single { it.id == "game.package" }.candidates
            assertEquals(
                catalogue.filter { it.stages.any(setOf("package", "sign")::contains) },
                packages.map { it.buildAction },
            )
            for (id in listOf("game.run", "game.debug")) {
                val choices = context.actions.single { it.id == id }.candidates
                val course =
                    choices.single { it.entryId == ":course-play" && it.buildAction?.id == "unreal-package-course" }
                assertEquals(target, course.target)
                assertEquals("editor", course.role)
            }

            val destinations = value(server.destinationOptions(RunDestinationQuery(target, role = "editor")))
            val options = context.actions.single { it.id == "game.destination" }.candidates
            assertEquals(destinations, options.map { it.destination })
            assertTrue(options.all { it.target == target && it.role == "editor" && it.label == it.destination?.id })
            val desktop = destinations.single { it.id == "desktop-packaged" }
            val reviewed = value(server.destinationBuildActions(DestinationBuildQuery(target, desktop.id)))
            val packaged = reviewed.single { it.id == "unreal-package-course" }
            assertEquals(listOf("editor"), packaged.roles)
            assertTrue(":course-play" in checkNotNull(packaged.native).entryIds)
            val generalBuild = catalogue.single { it.id == packaged.id }
            assertNotEquals(generalBuild.selectionFingerprint, packaged.selectionFingerprint)

            val previous = opened.workspace.copy(revision = opened.workspace.revision - 1)
            val stale = await(server.actionContext(request.copy(workspace = previous)))
            assertNull(stale.value)
            assertEquals("actions.workspace-stale", stale.diagnostics.single().code)
        }
    }

    @Test
    fun keepsTheNativeBuildVisibleAndRefreshesDestinationsWhenItsPlanIsRestored() {
        val published = Path.of(checkNotNull(System.getenv("SARGA_LSP_V9_COURSE_PROJECT"))).toRealPath()
        val project = sandbox.toRealPath()
        val projectFiles = listOf("sarga.build.json", "sarga.project.json", "sarga.run.json", "course-artefacts.yaml")
        for (name in projectFiles) {
            Files.copy(published.resolve(name), project.resolve(name))
        }
        assertTrue(published.resolve("src").toFile().copyRecursively(project.resolve("src").toFile()))

        fun inspect(check: (ContextualActionCandidate) -> Unit) {
            session { server, _ ->
                await(server.initialize(initialize(project)))
                server.initialized(InitializedParams())
                val opened = value(server.openProject(OpenProject(project.toUri())))
                val target = opened.targets.single { it.ref.target == "course" }.ref
                val selection = ActionContextSelection(ActionContextSubject(target = target), opened.workspace)
                val actions = value(server.actionContext(selection)).actions.associateBy { it.id }
                val packageChoice =
                    actions.getValue("game.package").candidates.single { it.buildAction?.id == "unreal-package-course" }
                val destination = actions.getValue("game.destination").candidates.single()
                assertEquals(target, packageChoice.target)
                assertEquals(target, destination.target)
                assertEquals(
                    value(server.destinationOptions(RunDestinationQuery(target, role = "editor"))),
                    listOfNotNull(destination.destination),
                )
                val legacy = value(server.destinationOptions(RunDestinationQuery(target, legacyOnly = true)))
                assertEquals(listOf("local"), legacy.map { it.id })
                check(destination)
            }
        }

        inspect { unavailable ->
            assertNull(unavailable.destination)
            assertEquals("actions.prerequisite", unavailable.diagnostic?.code)
        }
        val plans = project.resolve("build/plans")
        assertTrue(published.resolve("build/plans").toFile().copyRecursively(plans.toFile()))
        inspect { offered ->
            assertEquals("desktop-packaged", offered.destination?.id)
            assertEquals("editor", offered.role)
        }
        for (name in projectFiles) {
            assertEquals(Files.readString(published.resolve(name)), Files.readString(project.resolve(name)))
        }
    }

    private fun assertNativeEntry(
        choice: ContextualActionCandidate,
        target: TargetRef,
        build: BuildAction,
        source: ActionContextSource,
    ) {
        assertEquals(target, choice.target)
        assertEquals(":course-play", choice.entryId)
        assertEquals("editor", choice.role)
        assertEquals(build, choice.buildAction)
        val location = checkNotNull(choice.nativeEntryLocation)
        assertEquals(source.uri, location.uri)
        assertEquals(source.range, location.range)
        assertEquals(source.version?.toLong(), location.revision)
    }

    private fun assertOwningBuildOnly(
        context: ActionContextResult,
        description: String,
    ) {
        assertTrue(context.actions.any { it.id == "build.owning-target" }, description)
        assertTrue(context.actions.none { it.id == "game.run" || it.id == "game.debug" }, description)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(NATIVE_SOURCE_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}

private const val NATIVE_SOURCE_TEST_SECONDS = 120L
private const val NATIVE_SOURCE_RPC_SECONDS = 60L
