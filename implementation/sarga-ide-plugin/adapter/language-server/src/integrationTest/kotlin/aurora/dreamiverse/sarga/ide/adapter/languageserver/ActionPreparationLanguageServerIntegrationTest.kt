package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationEvent
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PreparedProjectTarget
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonObject
import org.eclipse.lsp4j.DidChangeWatchedFilesParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.FileChangeType
import org.eclipse.lsp4j.FileEvent
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.stream.Stream

@Timeout(PREPARATION_TIMEOUT_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
class ActionPreparationLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    fun preparesTheClickedTargetAndPublishesTheExactMissingTargetDiagnostic() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        publishTargets(root)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val main = opened.targets.single { it.ref.target == "main" }.ref
            val smoke = opened.targets.single { it.ref.target == "smoke" }.ref
            val unavailable = opened.targets.single { it.ref.target == "sdk-only" }.ref
            value(await(server.selectTarget(smoke)))
            assertEquals(
                smoke,
                editor.changes
                    .next()
                    .project
                    ?.active,
            )
            val preparation = selection(server, main, "project.resolve-dependencies")
            val missing = selection(server, unavailable, "project.resolve-dependencies")
            val grant = approve(preparation)

            assertEquals("project.unapproved", failure(server.prepareAction(work(missing, grant))))
            assertEquals(
                "project.unapproved",
                failure(server.prepareAction(work(preparation, grant.copy(trusted = false)))),
            )
            val altered = preparation.copy(actionId = "project.inspect")
            assertEquals("actions.preparation", failure(server.prepareAction(work(altered, grant))))
            val unscoped = preparation.copy(candidate = preparation.candidate.copy(target = null))
            assertEquals("actions.preparation", failure(server.prepareAction(work(unscoped, grant))))
            val source = root.resolve("src/main/sarga/example/Main.sarga").toUri()
            val injectedSource = preparation.copy(source = SourceSpan(source, 1, Range(0, 0)))
            assertEquals("actions.preparation", failure(server.prepareAction(work(injectedSource, grant))))
            val previous = opened.workspace.copy(revision = opened.workspace.revision - 1)
            val earlier = preparation.context.copy(workspace = previous)
            val stale = preparation.copy(context = earlier)
            assertEquals("actions.workspace-stale", failure(server.prepareAction(work(stale, grant))))
            assertFalse(Files.exists(root.resolve(".gradle")))

            val token = "prepare-missing-target"
            val reply = await(server.prepareAction(work(missing, approve(missing), token)))
            assertEquals(OperationPhase.COMPLETED, reply.phase)
            val prepared = value(reply)
            val progress = generateSequence { editor.progress.next() }.first { it.token.left == token }
            assertEquals(reply.operationId, (progress.value.right as JsonObject).get("operationId").asString)
            assertNull(prepared.target)
            assertNull(prepared.context)
            assertEquals("project.prepared-target", prepared.diagnostics.single().code)
            assertEquals("smoke", prepared.project.active?.target)
            assertEquals(opened.workspace.revision + 1, prepared.project.workspace.revision)
            assertEquals(prepared.project, editor.changes.next().project)
            assertEquals(prepared.project, value(await(server.currentProject(prepared.project.workspace))))
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun resolvesDeclaredDependenciesWithoutRequestingASecondReviewOrBuildingTheTarget() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        publishTargets(root)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "main" }.ref
            val selected = selection(server, target, "project.resolve-dependencies")
            val prepared = value(await(server.prepareAction(work(selected, approve(selected)))))
            val expected = checkNotNull(prepared.target).ref
            assertEquals(target.target, expected.target)
            assertEquals(target.workspace.revision + 1, expected.workspace.revision)
            assertEquals(expected, prepared.context?.scope?.preferredTarget)
            val refreshed = checkNotNull(prepared.context).actions.single()
            assertEquals(selected.actionId, refreshed.id)
            assertTrue(refreshed.candidates.isNotEmpty())
            assertTrue(refreshed.candidates.all { it.target == expected && !it.requiresGradlePreparation })
            assertTrue(prepared.diagnostics.isEmpty())
            assertFalse(prepared.reviewRequired)
            assertEquals(prepared.project, editor.changes.next().project)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun refusesToReopenTheEditorWorkspaceAfterAGradleResultWasAlreadyDelivered() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        publishTargets(root)
        val events = mutableListOf<ProjectChange>()
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project, events::add).use { workspaces ->
                val before = (workspaces.open(root.toUri()) as Result.Success).value
                val original = before.targets.single { it.ref.target == "main" }.ref
                WorkflowOperations(Runnable::run, { null }, { true }).use { operations ->
                    val actionSources = LspActionSources(LspDocuments(), workspaces)
                    val context =
                        WorkspaceActionContext(
                            workspaces,
                            actionSources,
                            WorkspaceActionCatalogue(ExecutionActionChoices(workspaces, clients)),
                            EvidenceActionChoices(clients),
                            WorkflowActionContext(workspaces, operations, clients),
                        )
                    val click = ActionContextSelection(ActionContextSubject(target = original), original.workspace)
                    val offered = (context.resolve(click) as Result.Success).value
                    val resolve = offered.actions.single { it.id == "project.resolve-dependencies" }
                    val selected = ActionPreparationSelection(click, resolve.id, resolve.candidates.single())
                    val provider = clients.project
                    val closesAfterDelivery =
                        object : ProjectClientApi by provider {
                            override fun prepare(
                                target: TargetRef,
                                grant: ActionGrant,
                            ): Operation<PreparedProjectTarget> {
                                val admitted = provider.prepare(target, grant)
                                return object : Operation<PreparedProjectTarget> by admitted {
                                    // The provider completes normally. The editor removes the root before the adapter consumes it.
                                    override fun events(): Stream<OperationEvent<PreparedProjectTarget>> =
                                        admitted.events().peek { event ->
                                            if (event.terminal is Result.Success) workspaces.remove(root.toUri())
                                        }
                                }
                            }
                        }
                    val preparation =
                        ActionPreparation(
                            closesAfterDelivery,
                            workspaces,
                            context,
                            SourceLineageReader(workspaces, actionSources, clients),
                        )
                    val admitted = preparation.start(selected, approve(selected)) as Result.Success
                    val terminal = admitted.value.events().use { it.toList().last() }
                    val outcome = (terminal.terminal as Result.Success).value
                    assertEquals(OperationPhase.COMPLETED, terminal.phase)
                    assertEquals(before.workspace.revision + 1, outcome.project.workspace.revision)
                    assertEquals("workspace.revision", outcome.diagnostics.single().code)
                    assertNull(outcome.context)
                    assertNull(outcome.target)
                    assertFalse(outcome.reviewRequired)
                    assertNull(events.last().project)
                    val reopened = (workspaces.open(root.toUri()) as Result.Success).value
                    assertNotEquals(before.workspace.id, reopened.workspace.id)
                    assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
                }
            }
        }
    }

    @Test
    fun cancelsTheExactGradlePreparationWithoutPublishingANewProjectRevision() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        publishTargets(root)
        val configuration = root.resolve("build.gradle.kts")
        val entered = root.resolve("cancel-preparation-entered")
        val resume = root.resolve("cancel-preparation-release")
        val gate =
            """
            file("cancel-preparation-entered").writeText("configuring")
            val stopAt = System.currentTimeMillis() + 60_000
            while (!file("cancel-preparation-release").isFile && System.currentTimeMillis() < stopAt) Thread.sleep(25)
            """.trimIndent()
        Files.writeString(configuration, "\n$gate\n", APPEND)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val before = checkNotNull(editor.changes.next().project)
            val target = before.targets.single { it.ref.target == "main" }.ref
            val selected = selection(server, target, "project.resolve-dependencies")
            val token = "cancel-preparing-studio"
            val pending = server.prepareAction(work(selected, approve(selected), token))
            val reply =
                try {
                    waitForGradlePreparation(entered, pending)
                    val progress = editor.untilToken(token).value.right as JsonObject
                    val operation = progress.get("operationId").asString
                    val cancel = await(server.cancel(CancelOperation(operation)))
                    assertTrue(cancel.diagnostics.isEmpty())
                    await(pending).also { assertEquals(operation, it.operationId) }
                } finally {
                    Files.writeString(resume, "continue after cancellation")
                }
            assertEquals(OperationPhase.CANCELLED, reply.phase)
            assertNull(reply.value)
            assertEquals("gradle.cancelled", reply.diagnostics.single().code)
            val after = value(await(server.currentProject(before.workspace)))
            assertEquals(before.workspace, after.workspace)
            assertEquals(before.targets, after.targets)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun keepsTheCurrentWorkspaceWhenGradlePreparationFailsBeforeBuildReview() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        publishTargets(root)
        val buildFile = root.resolve("build.gradle.kts")
        val failureMessage = "Studio credentials missing for the storyboard dependency"
        Files.writeString(buildFile, "\nerror(\"$failureMessage\")\n", APPEND)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "main" }.ref
            val preparation = selection(server, target, "project.resolve-dependencies")
            val reply = await(server.prepareAction(work(preparation, approve(preparation))))
            assertEquals(OperationPhase.FAILED, reply.phase)
            assertNull(reply.value)
            val diagnostic = reply.diagnostics.single()
            assertEquals("gradle.failed", diagnostic.code)
            assertTrue(failureMessage in diagnostic.message) { diagnostic.message }
            val current = value(await(server.currentProject(opened.workspace)))
            assertEquals(opened, current.copy(problems = emptyList()))
            val retainedProblem = current.problems.single()
            assertEquals("project.refresh-failed", retainedProblem.code)
            assertTrue(failureMessage in retainedProblem.message)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun keepsTheBuildDisabledUntilTheStaleTargetCanBePreparedAgain() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(root.resolve("sarga.project.json"))
        val inputs = listOf(root.resolve("settings.gradle.kts"), root.resolve("build.gradle.kts"))
        val scripts = inputs.associateWith(Files::readString)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val grant = ActionGrant(opened.workspace, "gradle.import", true, "", "Review the authored target")
            val prepared = value(await(server.refresh(WorkflowRequest(grant))))
            val target = prepared.targets.single { it.ref.target == "main" }.ref
            val click = ActionContextSelection(ActionContextSubject(target = target), target.workspace)
            val ready = value(await(server.actionContext(click))).actions.single { it.id == "build.target" }
            assertTrue(ready.candidates.any { it.diagnostic == null && !it.requiresGradlePreparation })

            val removed = inputs.map { FileEvent(it.toUri().toString(), FileChangeType.Deleted) }
            inputs.forEach(Files::delete)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(removed))
            val stale = generateSequence { editor.changes.next() }.first { it.root == root.toUri() && it.needsImport }
            assertEquals(target.workspace, stale.project?.workspace)
            val blocked = value(await(server.actionContext(click))).actions.single { it.id == "build.target" }
            val diagnostic = checkNotNull(blocked.diagnostic)
            assertEquals("workspace.graph-changed", diagnostic.code)
            val candidate = blocked.candidates.single()
            assertEquals(target, candidate.target)
            assertEquals(diagnostic, candidate.diagnostic)
            assertNull(candidate.buildAction)
            assertFalse(candidate.requiresGradlePreparation)

            for ((path, script) in scripts) Files.writeString(path, script)
            val restored = inputs.map { FileEvent(it.toUri().toString(), FileChangeType.Created) }
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(restored))
            val recovered = value(await(server.actionContext(click))).actions.single { it.id == "build.target" }
            assertNull(recovered.diagnostic)
            assertTrue(recovered.candidates.single().requiresGradlePreparation)
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun resolvesTheSameBuildOnThePreparedRevisionAndRequiresNewBuildReview() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(root.resolve("sarga.project.json"))
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(await(server.openProject(OpenProject(root.toUri()))))
            val import =
                ActionGrant(opened.workspace, ProjectClientApi.PREPARE_ACTION, true, "", "Inspect this fixture")
            val before = value(await(server.refresh(WorkflowRequest(import))))
            val target = before.targets.single { it.ref.target == "main" }.ref
            val buildFile = root.resolve("build.gradle.kts")
            Files.writeString(buildFile, "\n// Recheck the Gradle model before building.\n", APPEND)
            val change = FileEvent(buildFile.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(change)))
            val stale =
                generateSequence { editor.changes.next() }
                    .first { it.root == root.toUri() && it.needsImport }
            val model = checkNotNull(stale.project)
            val initiated = model.targets.single { it.ref.target == target.target }.ref
            val preparation = selection(server, initiated, "build.target")
            val grant = approve(preparation)
            val prepared = value(await(server.prepareAction(work(preparation, grant))))
            val returned = checkNotNull(prepared.target).ref
            assertEquals(initiated.module, returned.module)
            assertEquals(initiated.target, returned.target)
            assertEquals(initiated.workspace.revision + 1, returned.workspace.revision)
            assertNotEquals(ProjectClientApi.preparationFingerprint(returned), grant.selectionFingerprint)

            val action = checkNotNull(prepared.context).actions.single()
            assertEquals("build.target", action.id)
            assertTrue(action.candidates.all { it.target == returned && !it.requiresGradlePreparation })
            assertTrue(prepared.reviewRequired)
            assertTrue(prepared.diagnostics.isEmpty())
            assertEquals("workspace.revision", failure(server.prepareAction(work(preparation, grant))))
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @Test
    fun reoffersTheOwningBuildWithTheSameSourceAndTheRefreshedProjectRevision() {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(root.resolve("sarga.project.json"))
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        val original = Files.readString(source)
        val buildFile = root.resolve("build.gradle.kts")
        val relatedModel =
            """
            sarga.targets.register("lighting-preview") {
                kind.set(TargetKind.MODEL)
                providerClass.set("example.MainModel")
                sourceRoots.pair("reviewed-source", "src/main/sarga", "src/main/kotlin")
            }
            """.trimIndent()
        Files.writeString(buildFile, "\n$relatedModel\n", APPEND)
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(await(server.openProject(OpenProject(root.toUri()))))
            val import =
                ActionGrant(opened.workspace, ProjectClientApi.PREPARE_ACTION, true, "", "Review the scene model")
            val imported = value(await(server.refresh(WorkflowRequest(import))))
            Files.writeString(buildFile, "\n// Refresh the scene model prerequisites.\n", APPEND)
            val fileEvent = FileEvent(buildFile.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(fileEvent)))
            val change = generateSequence { editor.changes.next() }.first { it.root == root.toUri() && it.needsImport }
            val target = checkNotNull(change.project).targets.single { it.ref.target == "main" }.ref
            val subject = ActionContextSubject(resource = source.toUri())
            val selected = selection(server, target, "build.owning-target", subject)
            val reviewed = checkNotNull(selected.source)
            assertEquals(source.toUri(), reviewed.uri)
            val before =
                value(await(server.actionContext(selected.context))).actions.single {
                    it.id ==
                        selected.actionId
                }
            assertEquals(setOf("main", "lighting-preview"), before.candidates.map { it.target?.target }.toSet())
            val approval = approve(selected)
            val changedCandidate = selected.copy(candidate = selected.candidate.copy(label = "Changed selection"))
            assertEquals("actions.preparation", failure(server.prepareAction(work(changedCandidate, approval))))
            assertEquals(
                "actions.preparation",
                failure(server.prepareAction(work(selected.copy(source = null), approval))),
            )
            val removedAction = selected.copy(actionId = "build.choose-action")
            assertEquals("actions.preparation", failure(server.prepareAction(work(removedAction, approval))))
            val missingTarget = selected.copy(candidate = selected.candidate.copy(target = null))
            assertEquals("actions.preparation", failure(server.prepareAction(work(missingTarget, approval))))
            val staleWorkspace = selected.context.copy(workspace = imported.workspace.copy(revision = 0))
            assertEquals(
                "actions.workspace-stale",
                failure(server.prepareAction(work(selected.copy(context = staleWorkspace), approval))),
            )
            val prepared = value(await(server.prepareAction(work(selected, approval))))
            val current = checkNotNull(prepared.target).ref
            assertEquals(target.target, current.target)
            assertEquals(imported.workspace.revision + 1, current.workspace.revision)
            assertEquals(prepared.project.workspace, current.workspace)
            val context = checkNotNull(prepared.context)
            assertEquals(reviewed, context.scope.source)
            val build = context.actions.single()
            assertEquals(selected.actionId, build.id)
            assertTrue(build.candidates.isNotEmpty())
            assertTrue(build.candidates.all { it.target == current && !it.requiresGradlePreparation })
            val ready = build.candidates.first()
            val readyContext = selected.context.copy(workspace = current.workspace)
            val alreadyPrepared = ActionPreparationSelection(readyContext, selected.actionId, ready, reviewed)
            assertEquals("actions.preparation", failure(server.prepareAction(work(alreadyPrepared, approval))))
            assertTrue(prepared.reviewRequired)
            assertTrue(prepared.diagnostics.isEmpty())
            assertEquals(original, Files.readString(source))
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @ParameterizedTest(name = "close open overlay: {0}")
    @ValueSource(booleans = [false, true])
    fun keepsTheRefreshedProjectButRejectsAnActionWhoseSourceChangesDuringGradlePreparation(closeOverlay: Boolean) {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(root.resolve("sarga.project.json"))
        val source = root.resolve("src/main/sarga/example/Main.sarga")
        val entered = root.resolve("preparation-entered")
        val release = root.resolve("preparation-release")

        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(await(server.openProject(OpenProject(root.toUri()))))
            val import =
                ActionGrant(opened.workspace, ProjectClientApi.PREPARE_ACTION, true, "", "Inspect the authored model")
            val before = value(await(server.refresh(WorkflowRequest(import))))
            val buildFile = root.resolve("build.gradle.kts")
            val gate =
                """
                file("preparation-entered").writeText("configuring")
                val cutoff = System.currentTimeMillis() + 60_000
                while (!file("preparation-release").isFile && System.currentTimeMillis() < cutoff) Thread.sleep(25)
                check(file("preparation-release").isFile) { "The editor did not release Gradle preparation." }
                """.trimIndent()
            Files.writeString(buildFile, "\n$gate\n", APPEND)
            val change = FileEvent(buildFile.toUri().toString(), FileChangeType.Changed)
            server.workspaceService.didChangeWatchedFiles(DidChangeWatchedFilesParams(listOf(change)))
            val stale =
                generateSequence { editor.changes.next() }
                    .first { it.root == root.toUri() && it.needsImport }
            val model = checkNotNull(stale.project)
            val target = model.targets.single { it.ref.target == "main" }.ref
            val uri = source.toUri()
            val original = Files.readString(source)
            val subject =
                if (closeOverlay) {
                    val document = TextDocumentItem(uri.toString(), "sarga-kotlin", 1, original)
                    server.textDocumentService.didOpen(DidOpenTextDocumentParams(document))
                    generateSequence { editor.diagnostics.next() }.first { it.uri == document.uri && it.version == 1 }
                    ActionContextSubject(source = ActionContextSource(uri, 1, Range(0, 0)))
                } else {
                    ActionContextSubject(resource = uri)
                }
            val preparation = selection(server, target, "build.owning-target", subject)
            val pinned = checkNotNull(preparation.source)
            assertEquals(source.toUri(), pinned.uri)
            val edited = original + "\nfun storyboardReviewExposure() = 32\n"
            val token = "prepare-review-source"
            val pending = server.prepareAction(work(preparation, approve(preparation), token))
            val operation =
                try {
                    waitForGradlePreparation(entered, pending)
                    val progress = editor.untilToken(token).value.right as JsonObject
                    val operationId = progress.get("operationId").asString
                    verifyActivePreparation(server, target, operationId)
                    if (closeOverlay) {
                        val document = TextDocumentIdentifier(uri.toString())
                        server.textDocumentService.didClose(DidCloseTextDocumentParams(document))
                        generateSequence { editor.diagnostics.next() }.first {
                            it.uri == document.uri &&
                                it.version == 1 && it.diagnostics.isEmpty()
                        }
                    } else {
                        Files.writeString(source, edited)
                    }
                    operationId
                } finally {
                    Files.writeString(release, "continue")
                }

            val reply = await(pending)
            assertEquals(operation, reply.operationId)
            val prepared = value(reply)
            assertEquals(before.workspace.revision + 1, prepared.project.workspace.revision)
            assertEquals("main", prepared.target?.ref?.target)
            assertEquals("actions.source-stale", prepared.diagnostics.single().code)
            assertNull(prepared.context)
            assertFalse(prepared.reviewRequired)
            assertEquals(prepared.project, value(await(server.currentProject(prepared.project.workspace))))
            assertEquals(if (closeOverlay) original else edited, Files.readString(source))
            assertFalse(Files.exists(root.resolve("build/sarga/targets/main/compiled/code.jar")))
        }
    }

    @ParameterizedTest(name = "another target still owns the file: {0}")
    @ValueSource(booleans = [false, true])
    fun refusesToSubstituteAnotherActionAfterTheReviewedTargetLosesTheSource(anotherOwner: Boolean) {
        val root = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.deleteIfExists(root.resolve("sarga.project.json"))
        val source = root.resolve("shots/sarga/example/Lighting.sarga")
        Files.createDirectories(source.parent)
        Files.createDirectories(root.resolve("shots/kotlin"))
        Files.createDirectories(root.resolve("review/sarga"))
        Files.createDirectories(root.resolve("review/kotlin"))
        val original = "package example\nfun lightingExposure() = 32\n"
        Files.writeString(source, original)
        val buildFile = root.resolve("build.gradle.kts")
        val authoredStage =
            """
            sarga.targets.register("lighting-preview") {
                kind.set(TargetKind.MODEL)
                providerClass.set("example.MainModel")
                sourceRoots.pair("lighting-source", "shots/sarga", "shots/kotlin")
            }
            """.trimIndent()
        Files.writeString(buildFile, "\n$authoredStage\n", APPEND)
        if (anotherOwner) {
            val fallback = authoredStage.replace("lighting-preview", "lighting-review")
            Files.writeString(buildFile, "\n$fallback\n", APPEND)
        }
        session { server, editor ->
            await(server.initialize(initialize(root)))
            server.initialized(InitializedParams())
            val opened = value(await(server.openProject(OpenProject(root.toUri()))))
            val grant = ActionGrant(opened.workspace, ProjectClientApi.PREPARE_ACTION, true, "", "Review lighting")
            val initial = value(await(server.refresh(WorkflowRequest(grant))))
            val script = Files.readString(buildFile)
            val moved = authoredStage.replace("shots/sarga", "review/sarga").replace("shots/kotlin", "review/kotlin")
            Files.writeString(buildFile, script.replace(authoredStage, moved))
            server.workspaceService.didChangeWatchedFiles(
                DidChangeWatchedFilesParams(listOf(FileEvent(buildFile.toUri().toString(), FileChangeType.Changed))),
            )
            val change = generateSequence { editor.changes.next() }.first { it.root == root.toUri() && it.needsImport }
            val reviewed = checkNotNull(change.project).targets.single { it.ref.target == "lighting-preview" }.ref
            val uri = source.toUri()
            val document = TextDocumentItem(uri.toString(), "sarga-kotlin", 1, original)
            server.textDocumentService.didOpen(DidOpenTextDocumentParams(document))
            generateSequence { editor.diagnostics.next() }.first { it.uri == document.uri && it.version == 1 }
            val subject = ActionContextSubject(source = ActionContextSource(uri, 1, Range(0, 0)))
            val chosen = selection(server, reviewed, "build.owning-target", subject)
            val prepared = value(await(server.prepareAction(work(chosen, approve(chosen)))))
            assertEquals(initial.workspace.revision + 1, prepared.project.workspace.revision)
            assertEquals(reviewed.target, prepared.target?.ref?.target)
            assertEquals("actions.preparation", prepared.diagnostics.single().code)
            assertNull(prepared.context)
            assertFalse(prepared.reviewRequired)

            val menu = value(await(server.actionContext(chosen.context.copy(workspace = prepared.project.workspace))))
            val owners =
                menu.actions
                    .singleOrNull { it.id == chosen.actionId }
                    ?.candidates
                    .orEmpty()
            assertEquals(if (anotherOwner) listOf("lighting-review") else emptyList(), owners.map { it.target?.target })
            assertEquals(original, Files.readString(source))
        }
    }

    private fun verifyActivePreparation(
        server: TestServer,
        target: TargetRef,
        operation: String,
    ) {
        val selected = operationSelection(operation, target)
        val menu = value(await(server.actionContext(selected)))
        assertEquals(target.workspace, menu.scope.workspace)
        assertEquals(
            setOf("operation.progress", "operation.logs", "operation.cancel"),
            menu.actions.map { it.id }.toSet(),
        )
        val allowed =
            menu.actions
                .single { it.id == "operation.progress" }
                .candidates
                .single()
        val review = checkNotNull(allowed.workflow?.active)
        assertEquals(operation, review.id)
        assertEquals(target.workspace, review.workspace)
        assertNotNull(review.progress)

        val inferred = value(await(server.actionContext(selected.copy(workspace = null))))
        assertEquals(menu.scope, inferred.scope)
        assertEquals(menu.actions.map { it.id }, inferred.actions.map { it.id })
        val otherRevision = target.workspace.copy(revision = target.workspace.revision + 1)
        val wrongEditor = await(server.actionContext(selected.copy(workspace = otherRevision)))
        assertNull(wrongEditor.value)
        assertEquals("operation.unavailable", wrongEditor.diagnostics.single().code)
    }

    private fun operationSelection(
        operation: String,
        target: TargetRef,
    ): ActionContextSelection {
        val subject = ActionContextSubject(workflow = ActionWorkflowSelection(operationId = operation))
        return ActionContextSelection(subject, target.workspace)
    }

    private fun waitForGradlePreparation(
        marker: Path,
        pending: CompletableFuture<WorkflowReply<PreparedActionContext>>,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PREPARATION_RPC_SECONDS / 2)
        while (!Files.isRegularFile(marker) && !pending.isDone && System.nanoTime() < deadline) Thread.sleep(25)
        assertTrue(Files.isRegularFile(marker)) {
            if (pending.isDone) {
                val diagnostics = await(pending).diagnostics
                "Gradle preparation ended before the editor changed the source: $diagnostics"
            } else {
                "Gradle preparation did not reach the change boundary."
            }
        }
    }

    private fun selection(
        server: TestServer,
        target: TargetRef,
        action: String,
        subject: ActionContextSubject = ActionContextSubject(target = target),
    ): ActionPreparationSelection {
        val context = ActionContextSelection(subject, target.workspace)
        val current = value(await(server.actionContext(context)))
        val candidate =
            current.actions
                .single { it.id == action }
                .candidates
                .single { it.target == target }
        assertTrue(candidate.requiresGradlePreparation)
        return ActionPreparationSelection(context, action, candidate, current.scope.source)
    }

    private fun publishTargets(root: Path) {
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [
                {"id":":main","kind":"MODEL","providerClass":"example.MainModel"},
                {"id":":smoke","kind":"TEST","testMainClass":"example.SmokeKt"},
                {"id":":sdk-only","kind":"MODEL","providerClass":"example.MainModel"}
              ]
            }
            """.trimIndent(),
        )
    }

    private fun approve(selection: ActionPreparationSelection): ActionGrant {
        val target = checkNotNull(selection.candidate.target)
        assertEquals(ProjectClientApi.preparationFingerprint(target), selection.candidate.preparationFingerprint)
        return ActionGrant(
            target.workspace,
            ProjectClientApi.PREPARE_ACTION,
            true,
            checkNotNull(selection.candidate.preparationFingerprint),
            "Prepare this target for the selected action",
        )
    }

    private fun work(
        selection: ActionPreparationSelection,
        grant: ActionGrant,
        token: String? = null,
    ) = WorkflowRequest(Confirmed(selection, grant), token)

    private fun failure(response: CompletableFuture<WorkflowReply<PreparedActionContext>>): String {
        val reply = await(response)
        assertNull(reply.value)
        return reply.diagnostics.single().code
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(PREPARATION_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) { reply.diagnostics.joinToString { "${it.code}: ${it.message}" } }
}

private const val PREPARATION_TIMEOUT_SECONDS = 240L
private const val PREPARATION_RPC_SECONDS = 120L
