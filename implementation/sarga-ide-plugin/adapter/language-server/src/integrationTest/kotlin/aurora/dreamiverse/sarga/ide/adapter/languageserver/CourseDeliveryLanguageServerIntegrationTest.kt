package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryReceipt
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DeliveryRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonObject
import org.eclipse.lsp4j.CodeActionContext
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.CodeActionParams
import org.eclipse.lsp4j.CompletionParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange

class CourseDeliveryLanguageServerIntegrationTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun keepsQuickFixesOnTheSelectedUnrealDiagnostic() {
        withPublishedCourse { server, editor, course, _ ->
            val file = course.resolve("src/main/sarga/example/Course.sarga")
            val saved = Files.readString(file)
            val source =
                "package example\n\nfun makeTarget(): UnrealTargetSpec? = null\n" +
                    "fun makeProject(): UnrealProjectApi? = null\n"
            val document = TextDocumentIdentifier(file.toUri().toString())
            val version = 21
            server.textDocumentService.didOpen(
                DidOpenTextDocumentParams(TextDocumentItem(document.uri, "sarga-kotlin", version, source)),
            )
            assertEquals(version, editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS).version)

            for ((line, type) in listOf(2 to "UnrealTargetSpec", 3 to "UnrealProjectApi")) {
                val column = source.lineSequence().elementAt(line).indexOf(type)
                val selected = Range(Position(line, column), Position(line, column + type.length))
                val onlyFixes = CodeActionContext(emptyList(), listOf(CodeActionKind.QuickFix))
                val request = CodeActionParams(document, selected, onlyFixes)
                val fix =
                    server.textDocumentService
                        .codeAction(
                            request,
                        ).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .single()
                        .right
                assertEquals(CodeActionKind.QuickFix, fix.kind)
                assertEquals(selected, fix.diagnostics.single().range)
                val edit =
                    fix.edit.documentChanges
                        .single()
                        .left
                assertEquals(version, edit.textDocument.version)
                assertEquals(document.uri, edit.textDocument.uri)
                val imports = edit.edits.map { it.left.newText }.joinToString("\n")
                assertTrue("import aurora.dreamiverse.sarga.authoring.unreal.core.$type" in imports)
                val other = if (line == 2) "UnrealProjectApi" else "UnrealTargetSpec"
                assertTrue(other !in imports)
            }
            val clear = CodeActionContext(emptyList(), listOf(CodeActionKind.QuickFix))
            val outside = CodeActionParams(document, Range(Position(0, 0), Position(0, 4)), clear)
            assertTrue(
                server.textDocumentService
                    .codeAction(outside)
                    .get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .isEmpty(),
            )
            assertEquals(saved, Files.readString(file))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun keepsNativeUnrealCompletionOnItsExactReceiverAndEditorRange() {
        withPublishedCourse { server, editor, course, _ ->
            val file = course.resolve("src/main/sarga/example/Course.sarga")
            val saved = Files.readString(file)
            val name = "createMap"
            val line = "fun makeWorld(world: UnrealWorldApi) = world.$name"
            val worldImport = "import aurora.dreamiverse.sarga.authoring.unreal.core.UnrealWorldApi"
            val source = "package example\n\n$worldImport\n\n$line\n"
            val document = TextDocumentIdentifier(file.toUri().toString())
            val service = server.textDocumentService
            val open = TextDocumentItem(document.uri, "sarga-kotlin", 22, source)
            service.didOpen(DidOpenTextDocumentParams(open))
            assertEquals(open.version, editor.diagnostics.next(COLD_ANALYSIS_TIMEOUT_SECONDS).version)
            val start = line.indexOf(name)
            val location = Position(4, start + "crea".length)
            val reply =
                service
                    .completion(
                        CompletionParams(document, location),
                    ).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val item =
                reply.right.items.single {
                    it.label == name && it.insertTextFormat == InsertTextFormat.PlainText
                }
            val replacement = checkNotNull(item.textEdit?.left)
            assertEquals(Position(location.line, start), replacement.range.start)
            assertEquals(location.line, replacement.range.end.line)
            assertTrue(replacement.range.end.character in location.character..line.length)
            assertTrue(replacement.newText.startsWith(name))
            val resolved = service.resolveCompletionItem(item).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(replacement, resolved.textEdit?.left)
            assertEquals(saved, Files.readString(file))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun reviewsTheExactSavedPackageWithoutDispatchingDelivery() {
        withPublishedCourse { server, _, course, target ->
            val receiptId = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null)
            val packages = value(server.artefacts(query).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)).items
            val retained = packages.single { it.ref.receiptId == receiptId }.ref
            val packagePath = Path.of(retained.uri)
            val saved = Files.readString(packagePath)
            val channels = value(server.channels(target).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val provider = channels.single { it.id == "local" }
            assertEquals("DELIVERY_DESTINATION_REQUIRED", provider.prerequisites.single().code)
            val review = channels.single { it.id == "local-package-review" }
            val request = DeliveryRequest(target, review.id, listOf(retained))
            val result = server.prepareDelivery(request).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val plan = value(result)
            assertNull(result.operationId)
            assertEquals(request, plan.request)
            assertEquals(review, plan.channel)
            assertEquals("delivery.review-only", plan.diagnostics.single().code)
            assertEquals(plan, value(server.prepareDelivery(request).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)))

            val invalidSelections =
                listOf(
                    request.copy(outputs = listOf(retained, retained)) to "delivery.selection",
                    request.copy(outputs = listOf(retained.copy(identity = "0".repeat(64)))) to
                        "delivery.package-changed",
                    request.copy(target = target.copy(graphFingerprint = "earlier-course")) to "workspace.target",
                )
            for ((selection, code) in invalidSelections) {
                val denied = server.prepareDelivery(selection).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertNull(denied.value)
                assertEquals(code, denied.diagnostics.single().code)
            }
            assertReadOnlyDelivery(server, course, plan)
            assertEquals(saved, Files.readString(packagePath))
        }
    }

    private fun assertReadOnlyDelivery(
        server: TestServer,
        course: Path,
        plan: DeliveryPlan,
    ) {
        val target = plan.request.target
        val grant =
            ActionGrant(target.workspace, "delivery.submit", true, plan.approvalFingerprint, "Review saved package")
        for ((approval, code) in listOf(
            grant.copy(trusted = false) to "delivery.unapproved",
            grant to "delivery.read-only",
        )) {
            val denied =
                server
                    .submitDelivery(
                        WorkflowRequest(Confirmed(plan, approval)),
                    ).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNull(denied.value)
            assertEquals(OperationPhase.FAILED, denied.phase)
            assertEquals(code, denied.diagnostics.single().code)
        }
        val receipt = DeliveryReceipt(plan, "reviewed", null, emptyList(), plan.diagnostics)
        val foreign =
            target.copy(
                workspace = target.workspace.copy(root = course.resolveSibling("another-course").toUri()),
            )
        for ((selected, code) in listOf(target to "delivery.receipt", foreign to "delivery.target")) {
            val status =
                server
                    .deliveryStatus(
                        DeliveryStatusSelection(selected, receipt),
                    ).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNull(status.value)
            assertEquals(code, status.diagnostics.single().code)
        }
    }

    private fun withPublishedCourse(exercise: (TestServer, Editor, Path, TargetRef) -> Unit) {
        val course = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        session { server, editor ->
            val parameters =
                initialize(course).apply {
                    capabilities =
                        authoringCapabilities(supportsVersionedEdits = true)
                }
            server.initialize(parameters).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            server.initialized(InitializedParams())
            val opened =
                value(server.openProject(OpenProject(course.toUri())).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            val target = opened.targets.single { it.ref.target == "course" }.ref
            value(server.selectTarget(target).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            exercise(server, editor, course, target)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_COURSE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun reopensTheReviewedCourseDeliveryOnANewLanguageServerConnection() {
        val course = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_PROJECT"))).toRealPath()
        lateinit var retained: DeliveryReceipt
        session { server, editor ->
            val target = importCourse(server, editor, course)
            assertCourseQuickFix(server, editor, course, target)
            val output = buildCoursePlan(server, editor, target)
            assertCoursePlanProjection(server, output)
            retained = exportCoursePlan(server, target, output)
        }
        session { server, editor ->
            val target = importCourse(server, editor, course)
            assertNotEquals(retained.plan.request.target.workspace.id, target.workspace.id)
            val selection = DeliveryStatusSelection(target, retained)
            val restored = server.deliveryStatus(selection).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(retained, restored.value)
            assertNull(restored.operationId)
            val changed = selection.copy(target = target.copy(graphFingerprint = "previous-course"))
            val stale = server.deliveryStatus(changed).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertNull(stale.value)
            assertEquals("workspace.target", stale.diagnostics.single().code)
            val foreign = target.workspace.copy(root = course.resolveSibling("another-course").toUri())
            val wrongSelections = listOf(target.copy(workspace = foreign), target.copy(target = "editor-preview"))
            for (wrong in wrongSelections) {
                val unrelated =
                    server
                        .deliveryStatus(selection.copy(target = wrong))
                        .get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                assertNull(unrelated.value)
                assertEquals("delivery.target", unrelated.diagnostics.single().code)
            }
        }
    }

    private fun importCourse(
        server: TestServer,
        editor: Editor,
        course: Path,
    ): TargetRef {
        val params = initialize(course).apply { capabilities = authoringCapabilities(supportsVersionedEdits = true) }
        server.initialize(params).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        server.initialized(InitializedParams())
        val workspace = checkNotNull(editor.changes.next().project).workspace
        val grant = ActionGrant(workspace, "gradle.import", true, "", "Import Course")
        val graph = value(server.refresh(WorkflowRequest(grant)).get(COURSE_IMPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        return graph.targets.single { it.ref.target == "course" }.ref
    }

    private fun assertCourseQuickFix(
        server: TestServer,
        editor: Editor,
        course: Path,
        target: TargetRef,
    ) {
        value(server.selectTarget(target).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val file = course.resolve("src/main/sarga/example/Course.sarga")
        val saved = Files.readString(file)
        val missing = "UnrealTargetSpec"
        val use = "fun selectTarget(): $missing? = null"
        val source = "package example\n\n$use\nfun openProject(): UnrealProjectApi? = null\n"
        val uri = file.toUri().toString()
        val documents = server.textDocumentService
        val version = 31
        documents.didOpen(DidOpenTextDocumentParams(TextDocumentItem(uri, "sarga-kotlin", version, source)))
        try {
            assertEquals(version, editor.diagnostics.next().version)
            verifyUnrealImport(server, uri, version, source, use.indexOf(missing), missing)
            assertEquals(saved, Files.readString(file))
        } finally {
            documents.didClose(DidCloseTextDocumentParams(TextDocumentIdentifier(uri)))
        }
    }

    private fun verifyUnrealImport(
        server: TestServer,
        uri: String,
        version: Int,
        source: String,
        column: Int,
        name: String,
    ) {
        val offset = source.indexOf(name)
        val scope = AuthoringEditContextRequest(uri, version, SourceRange(offset, offset + name.length))
        val analysis = value(server.authoringEditContext(scope).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val diagnostic = analysis.diagnostics.single { it.code == "UNRESOLVED_REFERENCE" && it.fixIds.isNotEmpty() }
        val selection =
            EditorActionSelection(
                diagnosticId = checkNotNull(diagnostic.diagnosticId),
                fixId = diagnostic.fixIds.single(),
            )
        val range = checkNotNull(diagnostic.authored).range
        val request = AuthoringEditRequest(uri, version, "quickFix", range, selection)
        val reviewed = value(server.authoringEditPreview(request).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val edit =
            reviewed.edit.documentChanges
                .single()
                .left
        assertEquals(version, edit.textDocument.version)
        assertTrue(edit.edits.any { "import aurora.dreamiverse.sarga.authoring.unreal.core.$name" in it.left.newText })
        val location = Range(Position(2, column), Position(2, column + name.length))
        val params = CodeActionParams(TextDocumentIdentifier(uri), location, CodeActionContext(emptyList()))
        val service = server.textDocumentService
        val actions = service.codeAction(params).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val refactors = CodeActionContext(emptyList(), listOf(CodeActionKind.Refactor))
        val restricted = CodeActionParams(params.textDocument, location, refactors)
        assertTrue(service.codeAction(restricted).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS).isEmpty())
        assertEquals(
            reviewed.edit,
            actions.single { it.isRight && it.right.kind == CodeActionKind.QuickFix }.right.edit,
        )
    }

    private fun buildCoursePlan(
        server: TestServer,
        editor: Editor,
        target: TargetRef,
    ): ArtefactRef {
        val actions = value(server.buildActions(target).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val action = actions.single { it.id == "plan-archive" }
        val grant =
            ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "Build Course plan archive")
        val build =
            BuildRequest(
                target,
                action.variant,
                action.roles.single(),
                action.platform,
                action.architecture,
                action.profile,
                action.id,
                grant,
                action,
            )
        val changed = build.copy(target = target.copy(graphFingerprint = "previous-course"))
        val stale = server.build(WorkflowRequest(changed)).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertNull(stale.value)
        assertEquals("workspace.target", stale.diagnostics.single().code)
        val completed =
            server
                .build(
                    WorkflowRequest(build, "course-plan"),
                ).get(COURSE_BUILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertEquals(OperationPhase.COMPLETED, completed.phase)
        val event = editor.untilToken("course-plan").value.right as JsonObject
        assertEquals(completed.operationId, event.get("operationId").asString)
        val output = value(completed)
        return (listOfNotNull(output.primary) + output.produced).distinct().single { it.format == "sarga-plan-archive" }
    }

    private fun assertCoursePlanProjection(
        server: TestServer,
        receipt: ArtefactRef,
    ) {
        val query = ArtefactProjectionQuery(receipt, "planDeclarations", limit = 50)
        val current = value(server.projectArtefact(query).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        assertEquals(receipt, current.ref)
        val projection = checkNotNull(current.projection)
        assertEquals("planDeclarations", projection.kind)
        assertTrue(projection.items.any { it.kind == "plan" && it.id.startsWith(":course") })

        val stale = receipt.copy(target = checkNotNull(receipt.target).copy(graphFingerprint = "older-course-graph"))
        val refused = server.projectArtefact(query.copy(ref = stale)).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertNull(refused.value)
        assertEquals("workspace.target", refused.diagnostics.single().code)
    }

    private fun exportCoursePlan(
        server: TestServer,
        target: TargetRef,
        receipt: ArtefactRef,
    ): DeliveryReceipt {
        val channel =
            value(server.channels(target).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)).single {
                "submit" in
                    it.capabilities.available
            }
        val subject = ActionContextSubject(evidence = ActionEvidenceSelection(result = receipt))
        val response =
            server
                .actionContext(ActionContextSelection(subject, target.workspace))
                .get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertNull(response.operationId)
        val actions = value(response).actions
        val choice = actions.single { it.id == "results.delivery" }.candidates.single()
        assertNull(choice.diagnostic)
        assertEquals(channel, choice.evidence?.deliveryChannel)
        assertEquals(receipt, choice.evidence?.ref)
        val request = checkNotNull(choice.evidence?.delivery)
        assertEquals(DeliveryRequest(target, channel.id, listOf(receipt), "export"), request)
        assertTrue(actions.none { it.id in setOf("results.preview", "results.open-native", "results.render") })
        val plan = value(server.prepareDelivery(request).get(PROTOCOL_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        val authorization =
            ActionGrant(
                target.workspace,
                "delivery.submit",
                true,
                plan.approvalFingerprint,
                "Export Course plan archive",
            )
        val submitted = server.submitDelivery(WorkflowRequest(Confirmed(plan, authorization))).get(60, TimeUnit.SECONDS)
        return value(submitted).also { delivered ->
            assertEquals("published", delivered.status)
            assertEquals(
                receipt.receiptId,
                delivered.plan.request.outputs
                    .single()
                    .receiptId,
            )
        }
    }

    private fun <T> value(reply: WorkflowReply<T>): T =
        checkNotNull(reply.value) {
            reply.diagnostics.joinToString { it.message }
        }

    private companion object {
        const val PROTOCOL_TIMEOUT_SECONDS = 30L
        const val COURSE_IMPORT_TIMEOUT_SECONDS = 120L
        const val COURSE_BUILD_TIMEOUT_SECONDS = 120L
    }
}
