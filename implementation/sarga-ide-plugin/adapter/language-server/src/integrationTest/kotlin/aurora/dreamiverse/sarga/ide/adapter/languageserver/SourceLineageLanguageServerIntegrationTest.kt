package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonParser
import org.eclipse.lsp4j.DidChangeTextDocumentParams
import org.eclipse.lsp4j.DidCloseTextDocumentParams
import org.eclipse.lsp4j.DidOpenTextDocumentParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.eclipse.lsp4j.TextDocumentIdentifier
import org.eclipse.lsp4j.TextDocumentItem
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(SOURCE_LINEAGE_TEST_SECONDS)
@EnabledIfEnvironmentVariable(named = "SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT", matches = ".+")
class SourceLineageLanguageServerIntegrationTest {
    @TempDir
    lateinit var sandbox: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun preservesTheAvailableResultsPageWhenPublishedPipelineLinksCannotBeRead() {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val local = sandbox.toRealPath()
        for (name in listOf("sarga.build.json", "sarga.project.json", "course-package-preview.yaml")) {
            Files.copy(retained.resolve(name), local.resolve(name))
        }
        val source = savedSource(local.resolve("course-package-preview.yaml"))
        val declarations = local.resolve("sarga.run.json")
        val original = JsonParser.parseString(Files.readString(retained.resolve(declarations.fileName))).asJsonObject
        val invalid = original.deepCopy()
        invalid.getAsJsonArray("pipelines")[0].asJsonObject.addProperty("id", "")
        Files.writeString(declarations, invalid.toString())

        withCourseResults(local) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val receiptQuery = ArtefactQuery(target, null, null, null, source = source)
            assertTrue(value(server.artefacts(receiptQuery)).items.isEmpty())
            val lineage = value(server.sourcePipelines(SourcePipelineQuery(target, source)))
            assertTrue(lineage.items.isEmpty())
            assertEquals("sdk.source-pipelines", lineage.diagnostics.single().code)
            assertNull(lineage.next)
        }

        Files.writeString(declarations, original.toString())
        withCourseResults(local) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val recovered = value(server.sourcePipelines(SourcePipelineQuery(target, source)))
            assertTrue(recovered.diagnostics.isEmpty())
            val linked = recovered.items.single()
            assertEquals(":course-package-preview", linked.pipelineId)
            assertEquals(PipelineSourceRelation.DEFINITION, linked.relation)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun requiresAnExactSourceInAnEditorLineageRequest() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val saved = savedSource(project.resolve("course-package-preview.yaml"))
        withCourseResults(project) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val query = SourcePipelineQuery(target, saved)
            val gson = Gson()
            val wire = gson.toJsonTree(query).asJsonObject
            for (missing in listOf(
                wire.deepCopy().apply {
                    remove("source")
                },
                wire.deepCopy().apply { add("source", JsonNull.INSTANCE) },
            )) {
                val request = gson.fromJson(missing, SourcePipelineQuery::class.java)
                assertRefused("actions.source-stale", server.sourcePipelines(request))
            }
            val valid = value(server.sourcePipelines(query))
            assertTrue(
                valid.items.any {
                    it.pipelineId == ":course-package-preview" &&
                        it.relation == PipelineSourceRelation.DEFINITION
                },
            )

            val results = ProjectViewQuery(graph.workspace, target, source = saved)
            val owned = value(server.projectResults(results))
            val direct = value(server.artefacts(ArtefactQuery(target, null, null, null, source = saved)))
            assertEquals(direct.items, owned.items)
            assertTrue(owned.targetDiagnostics.isEmpty())
            val staleSource = saved.copy(contentDigest = "0".repeat(64))
            assertRefused("actions.source-stale", server.projectResults(results.copy(source = staleSource)))
            assertRefused("project.view-cursor", server.projectResults(results.copy(cursor = "foreign-view")))
            val previousTarget = target.copy(graphFingerprint = "earlier-course-graph")
            assertRefused("workspace.target", server.projectResults(results.copy(target = previousTarget)))
            assertRefused("project.view-filter", server.projectStoryboards(results))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun refusesToPublishSourceReceiptsAfterTheWorkspaceClosesDuringTheRead() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val path = project.resolve("src/main/sarga/example/Course.sarga")
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        SargaClientComposition().use { clients ->
            val provider = clients.project
            var checksUntilClose: Int? = null
            val lifecycle =
                object : ProjectClientApi by provider {
                    override fun current(workspace: WorkspaceRef): Result<ProjectSnapshot> {
                        checksUntilClose = checksUntilClose?.minus(1)
                        if (checksUntilClose == 0) provider.close(workspace)
                        return provider.current(workspace)
                    }
                }
            SargaWorkspaceService(lifecycle) {}.use { workspaces ->
                val graph = (workspaces.open(project.toUri()) as Result.Success).value
                val target = graph.targets.single { it.ref.target == "course" }.ref
                val reader = SourceLineageReader(workspaces, LspActionSources(LspDocuments(), workspaces), clients)
                val request = ArtefactQuery(target, null, null, null, source = savedSource(path), limit = 100)
                val current = (reader.receipts(request) as Result.Success).value
                assertTrue(current.items.any { it.ref.receiptId == receipt })

                // The first check admits the read. The second runs after the real SDK receipt lookup.
                checksUntilClose = 2
                val stale = reader.receipts(request) as Result.Failure
                assertEquals(0, checksUntilClose)
                assertEquals("actions.source-stale", stale.diagnostics.single().code)
                assertTrue(provider.current(target.workspace) is Result.Failure)
            }
        }
    }

    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    @ParameterizedTest(name = "rejects a lineage reply when its editor buffer is {0}")
    @ValueSource(strings = ["replaced", "closed"])
    fun rechecksTheOpenSourceAfterReadingItsRealReceiptsAndDeclarations(change: String) {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val path = project.resolve("src/main/sarga/example/Course.sarga")
        val saved = Files.readString(path)
        val uri = path.toUri()
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        val documents = LspDocuments()
        documents.open(uri, 7, saved)
        SargaClientComposition().use { clients ->
            val provider = clients.project
            var afterReceiptLookup: (() -> Unit)? = null
            val duringProviderRead =
                object : ProjectClientApi by provider {
                    override fun forSource(
                        workspace: WorkspaceRef,
                        uri: URI,
                    ) = provider.forSource(workspace, uri).also { afterReceiptLookup?.invoke() }
                }
            SargaWorkspaceService(duringProviderRead) {}.use { workspaces ->
                val graph = (workspaces.open(project.toUri()) as Result.Success).value
                val target = graph.targets.single { it.ref.target == "course" }.ref
                val reader = SourceLineageReader(workspaces, LspActionSources(documents, workspaces), clients)
                val request = SourcePipelineQuery(target, SourceSpan(uri, 7, Range(0, 0)))
                val current = (reader.pipelines(request) as Result.Success).value
                assertTrue(current.items.any { it.receipt?.receiptId == receipt })

                afterReceiptLookup = {
                    if (change == "replaced") {
                        documents.open(uri, 8, "$saved\n// Changed while browsing receipts\n")
                    } else {
                        documents.close(uri)
                    }
                }
                val refused = reader.pipelines(request) as Result.Failure
                assertEquals("actions.source-stale", refused.diagnostics.single().code)
                assertEquals(saved, Files.readString(path))
            }
        }
    }

    @Test
    fun opensTheCourseSourceReceiptsAndReportsTheirExactProducingGraph() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val file = project.resolve("src/main/sarga/example/Course.sarga")
        session { server, editor ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = checkNotNull(editor.changes.next().project)
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val selected = ActionContextSelection(ActionContextSubject(resource = file.toUri()), opened.workspace)
            val menu = value(server.actionContext(selected))
            val results =
                menu.actions
                    .single { it.id == "results.source" }
                    .candidates
                    .single { it.target == target }
            val related =
                menu.actions.single { it.id == "pipeline.source-uses" }.candidates.single {
                    it.target ==
                        target
                }
            val query = checkNotNull(results.workflow?.sourceReceipts)
            val pinned = checkNotNull(query.source)
            assertEquals(file.toUri(), pinned.uri)
            assertTrue(pinned.contentDigest?.isNotEmpty() == true)

            val views = value(server.artefacts(query.copy(limit = 100))).items
            assertCourseReceipts(views, pinned)
            val pipelineQuery = checkNotNull(related.workflow?.sourcePipelines)
            val uses = value(server.sourcePipelines(pipelineQuery))
            val produced = uses.items.filter { it.relation == PipelineSourceRelation.PRODUCER }
            assertTrue(produced.isNotEmpty())
            assertEquals(views.map { it.ref.receiptId }.toSet(), produced.map { it.receipt?.receiptId }.toSet())
            assertTrue(produced.all { it.pipelineId == ":course-artefacts" && it.graphRevision?.isNotBlank() == true })
            assertTrue(produced.all { it.stageId == "descriptor" && it.target == target })

            val first = value(server.artefacts(query.copy(limit = 1)))
            val next = checkNotNull(first.next)
            val unrelated = savedSource(project.resolve("sarga.project.json"))
            val rejected = await(server.artefacts(query.copy(source = unrelated, cursor = next, limit = 1)))
            assertEquals("artefact.source-cursor", rejected.diagnostics.single().code)
            assertNull(rejected.value)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun combinesTheCoursePipelineDefinitionWithItsVerifiedProducingReceipts() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val expected = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        val pipeline = savedSource(project.resolve("course-package-preview.yaml"))
        val authored = savedSource(project.resolve("src/main/sarga/example/Course.sarga"))
        withCourseResults(project) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val receipts = ArtefactQuery(target, null, null, null, source = pipeline, limit = 100)
            val inventory = value(server.artefacts(receipts)).items
            val packaged = inventory.single { it.ref.receiptId == expected }
            val first = value(server.sourcePipelines(SourcePipelineQuery(target, pipeline)))
            val definition = first.items.single { it.relation == PipelineSourceRelation.DEFINITION }
            assertEquals(":course-package-preview", definition.pipelineId)
            assertEquals(target, definition.target)
            assertNull(definition.receipt)

            val producers = first.items.filter { it.relation == PipelineSourceRelation.PRODUCER }.toMutableList()
            val continuations = mutableSetOf<String>()
            var next = first.next
            while (next != null) {
                assertTrue(continuations.add(next), "The SDK repeated a lineage continuation.")
                val page = value(server.sourcePipelines(SourcePipelineQuery(target, pipeline, next)))
                assertTrue(page.items.all { it.relation == PipelineSourceRelation.PRODUCER })
                producers.addAll(page.items)
                next = page.next
            }
            val producer = producers.single { it.receipt?.receiptId == expected }
            assertEquals(packaged.ref, producer.receipt)
            assertEquals(packaged.metadata.getValue("workflowGraphRevision"), producer.graphRevision)
            assertEquals(packaged.metadata.getValue("stageId"), producer.stageId)
            assertEquals(":course-package-preview", producer.pipelineId)
            assertEquals(producers.size, producers.map { it.receipt?.receiptId }.toSet().size)

            val firstReceipt = value(server.artefacts(receipts.copy(limit = 1)))
            val cursor = checkNotNull(firstReceipt.next)
            assertRefused(
                "artefact.source-cursor",
                server.sourcePipelines(SourcePipelineQuery(target, authored, cursor)),
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun refusesToAttachAnotherProjectsSourceLineageToTheCourseTarget() {
        val course = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val other = scaffoldAuthoringProject(sandbox).toRealPath()
        Files.writeString(
            other.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{"id":":main","kind":"MODEL","providerClass":"example.MainModel"}]
            }
            """.trimIndent(),
        )
        val courseSource = savedSource(course.resolve("src/main/sarga/example/Course.sarga"))
        val otherSource = savedSource(other.resolve("src/main/sarga/example/Main.sarga"))
        session { server, _ ->
            await(server.initialize(initialize(course, other)))
            server.initialized(InitializedParams())
            val courseProject = value(server.openProject(OpenProject(course.toUri())))
            val otherProject = value(server.openProject(OpenProject(other.toUri())))
            val target = checkNotNull(courseProject.targets.find { it.ref.target == "course" }).ref
            val foreign = checkNotNull(otherProject.targets.find { it.ref.target == "main" }).ref
            val sourceQuery = SourcePipelineQuery(target, courseSource)
            val ownLineage = value(server.sourcePipelines(sourceQuery))
            assertTrue(ownLineage.items.all { it.target == target })
            assertRefused("actions.source-stale", server.sourcePipelines(sourceQuery.copy(source = otherSource)))
            assertRefused("actions.source-stale", server.sourcePipelines(sourceQuery.copy(target = foreign)))
            val crossProject = ArtefactQuery(target, null, null, null, source = otherSource)
            assertRefused("actions.source-stale", server.artefacts(crossProject))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun refusesToPublishCourseResultsWhenTheSourceChangesWhileTheProviderReads() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        val file = project.resolve("src/main/sarga/example/Course.sarga")
        val uri = file.toUri()
        val saved = Files.readString(file)
        val version = 14
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val current = checkNotNull(workspaces.open(project.toUri()).value())
                val target = current.targets.single { it.ref.target == "course" }.ref
                val documents = LspDocuments()
                val scope = SourceSpan(uri, version.toLong(), Range(0, 0))
                val view =
                    ProjectViewPages(
                        workspaces,
                        SourceLineageReader(workspaces, LspActionSources(documents, workspaces), clients),
                    )
                val results = ProjectViewQuery(current.workspace, target, source = scope)

                fun read(
                    selected: TargetRef,
                    cursor: String?,
                ): Result<Page<ArtefactView>> =
                    clients.useClients(
                        selected,
                    ) { it.creative.artefacts(ArtefactQuery(selected, null, null, cursor, limit = 100)) }

                for ((code, change) in listOf(
                    "project.view-cursor" to { documents.open(uri, version, "$saved\n// Review a different shot\n") },
                    "actions.source-stale" to { documents.close(uri) },
                )) {
                    documents.open(uri, version, saved)
                    val response =
                        view.read(results, ProjectViewKind.RESULTS, {}) { selected, cursor ->
                            assertEquals(target, selected)
                            val read = read(selected, cursor)
                            val page = checkNotNull(read.value())
                            assertTrue(page.items.any { it.ref.receiptId == receipt })
                            change()
                            read
                        }
                    val refused = assertInstanceOf(Result.Failure::class.java, response)
                    assertEquals(code, refused.diagnostics.single().code)
                }
                documents.open(uri, version, saved)
                val recovered = view.read(results, ProjectViewKind.RESULTS, {}, ::read)
                assertTrue(checkNotNull(recovered.value()).items.any { it.ref.receiptId == receipt })
                assertEquals(saved, Files.readString(file))
            }
        }
    }

    @Test
    fun browsesProjectResultsByRecordedSourceAndReopensTheSameReceiptInANewSession() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val authored = savedSource(project.resolve("src/main/sarga/example/Course.sarga"))
        lateinit var retained: ArtefactRef
        withCourseResults(project) { server, graph ->
            val query = ProjectViewQuery(graph.workspace, source = authored)
            val scoped = value(server.projectResults(query))
            assertCourseReceipts(scoped.items, authored)
            assertNull(scoped.next)

            val all = value(server.projectResults(query.copy(source = null))).items
            assertEquals(all.filter { authored.uri in it.sources }, scoped.items)
            assertTrue(all.size > scoped.items.size)
            val selected = scoped.items.first { it.metadata["availability"] == "current" }
            retained = selected.ref
            assertEquals(graph.targets.single().ref, retained.target)
            val opened = value(server.openArtefact(retained))
            assertEquals(retained, opened.ref)

            val unrelated = savedSource(project.resolve("sarga.project.json"))
            assertTrue(value(server.projectResults(query.copy(source = unrelated))).items.isEmpty())
            val earlier = authored.copy(contentDigest = unrelated.contentDigest)
            val stale = await(server.projectResults(query.copy(source = earlier)))
            assertEquals("actions.source-stale", stale.diagnostics.single().code)
            assertNull(stale.value)
        }
        withCourseResults(project) { server, graph ->
            val page = value(server.projectResults(ProjectViewQuery(graph.workspace, source = authored)))
            val same = page.items.single { it.ref.receiptId == retained.receiptId }.ref
            assertEquals(retained.identity, same.identity)
            assertEquals(retained.uri, same.uri)
            assertEquals(same, value(server.openArtefact(same)).ref)
        }
    }

    @Test
    fun rejectsStaleLineageSelectionsAndInvalidContinuations() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val authored = savedSource(project.resolve("src/main/sarga/example/Course.sarga"))
        val unrelated = savedSource(project.resolve("sarga.project.json"))
        withCourseResults(project) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val query = SourcePipelineQuery(target, authored)
            val receipts = ArtefactQuery(target, null, null, null, source = authored)
            val stale = authored.copy(contentDigest = unrelated.contentDigest)
            assertRefused("actions.source-stale", server.sourcePipelines(query.copy(source = stale)))
            assertRefused("actions.source-stale", server.artefacts(receipts.copy(source = stale)))

            val oldTarget = query.target.copy(graphFingerprint = "earlier-course-graph")
            assertRefused("workspace.target", server.sourcePipelines(query.copy(target = oldTarget)))
            assertRefused("workspace.target", server.artefacts(receipts.copy(target = oldTarget)))

            val malformed = "invalid-continuation"
            assertRefused("artefact.source-cursor", server.sourcePipelines(query.copy(cursor = malformed)))
            assertRefused("artefact.source-cursor", server.artefacts(receipts.copy(cursor = malformed)))
            assertTrue(value(server.sourcePipelines(query.copy(source = unrelated))).items.isEmpty())
        }
    }

    @Test
    fun bindsSourceLineageToTheCurrentOpenCourseBufferAndClearsItOnClose() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_LSP_COURSE_SOURCE_LINEAGE_PROJECT"))).toRealPath()
        val path = project.resolve("src/main/sarga/example/Course.sarga")
        val saved = Files.readString(path)
        val document = TextDocumentIdentifier(path.toUri().toString())
        session { server, editor ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            val opened = value(server.openProject(OpenProject(project.toUri())))
            val target = opened.targets.single { it.ref.target == "course" }.ref
            val service = server.textDocumentService
            val current = SourceSpan(path.toUri(), 4, Range(0, 0))
            val lineage = SourcePipelineQuery(target, current)
            val receipts = ArtefactQuery(target, null, null, null, source = current)
            assertRefused("actions.source-stale", server.sourcePipelines(lineage))

            val item = TextDocumentItem(document.uri, "sarga-kotlin", 4, saved)
            service.didOpen(DidOpenTextDocumentParams(item))
            assertEquals(4, editor.diagnostics.next().version)
            val outOfBounds = current.copy(range = Range(saved.length, saved.length + 1))
            assertRefused("actions.source-stale", server.sourcePipelines(lineage.copy(source = outOfBounds)))
            assertRefused("actions.source-stale", server.artefacts(receipts.copy(source = outOfBounds)))
            val openedPage = value(server.sourcePipelines(lineage))
            val savedPage = value(server.sourcePipelines(lineage.copy(source = savedSource(path))))
            assertEquals(savedPage.items.filter { it.receipt != null }, openedPage.items.filter { it.receipt != null })
            val openedReceipts = value(server.artefacts(receipts))
            val fromDisk = value(server.artefacts(receipts.copy(source = savedSource(path))))
            assertEquals(fromDisk.items.map { it.ref.receiptId }, openedReceipts.items.map { it.ref.receiptId })

            val updated = VersionedTextDocumentIdentifier(document.uri, 5)
            val changes = listOf(TextDocumentContentChangeEvent(saved + "\n// Review a Course shot\n"))
            service.didChange(DidChangeTextDocumentParams(updated, changes))
            assertEquals(5, editor.diagnostics.next().version)
            assertRefused("actions.source-stale", server.artefacts(receipts))
            assertRefused("actions.source-stale", server.sourcePipelines(lineage))

            val latest = lineage.copy(source = current.copy(revision = 5))
            value(server.sourcePipelines(latest))
            service.didClose(DidCloseTextDocumentParams(document))
            assertEquals(5, editor.diagnostics.next().version)
            assertRefused("actions.source-stale", server.sourcePipelines(latest))
            assertEquals(saved, Files.readString(path))
        }
    }

    @ParameterizedTest(name = "legacy receipt without pipeline metadata: {0}")
    @ValueSource(booleans = [false, true])
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun showsRetainedSourceReceiptsWithoutInventingAProducingPipeline(legacyReceipt: Boolean) {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val id = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        val local = sandbox.toRealPath()
        for (name in listOf(
            "sarga.build.json",
            "sarga.project.json",
            "sarga.run.json",
            "course-package-preview.yaml",
        )) {
            Files.copy(retained.resolve(name), local.resolve(name))
        }
        val origin = retained.resolve("src/main/sarga/example/Course.sarga")
        val authored = local.resolve(retained.relativize(origin))
        Files.createDirectories(authored.parent)
        Files.copy(origin, authored)
        val source = savedSource(authored)
        val history = Path.of(".sarga/receipts")
        val name = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.encodeToByteArray()))
        val saved = history.resolve("$name.json")
        val record = JsonParser.parseString(Files.readString(retained.resolve(saved))).asJsonObject
        val receipt = record.getAsJsonObject("receipt")
        val artifact = Path.of(URI(receipt.get("uri").asString))
        val copiedOutput = local.resolve(retained.relativize(artifact))
        Files.createDirectories(copiedOutput.parent)
        Files.copy(artifact, copiedOutput)
        receipt.addProperty("uri", copiedOutput.toUri().toString())
        receipt.add("sourceRefs", Gson().toJsonTree(listOf(authored.toUri().toString())))
        val workflow = receipt.getAsJsonObject("workflow")
        if (legacyReceipt) receipt.remove("workflow")
        Files.createDirectories(local.resolve(history))
        Files.writeString(local.resolve(saved), record.toString())

        withCourseResults(local) { server, graph ->
            val target = graph.targets.single { it.ref.target == "course" }.ref
            val query = ArtefactQuery(target, null, null, null, source = source)
            val view = value(server.artefacts(query)).items.single()
            assertEquals(id, view.ref.receiptId)
            assertEquals(copiedOutput.toUri(), view.ref.uri)
            assertEquals(listOf(authored.toUri()), view.sources)
            assertEquals("current", view.metadata["availability"])
            val producers =
                value(server.sourcePipelines(SourcePipelineQuery(target, source))).items.filter {
                    it.relation == PipelineSourceRelation.PRODUCER
                }
            if (legacyReceipt) {
                assertTrue(producers.isEmpty())
            } else {
                val producer = producers.single()
                assertEquals(workflow.get("pipelineRef").asString, producer.pipelineId)
                assertEquals(workflow.get("graphRevision").asString, producer.graphRevision)
                assertEquals(view.ref, producer.receipt)
            }
        }
    }

    @ParameterizedTest(name = "close before reading the native page: {0}")
    @ValueSource(booleans = [false, true])
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    fun doesNotPublishAResultsPageAfterTheProjectCloses(closeBeforeRead: Boolean) {
        val retained = Path.of(checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_PROJECT"))).toRealPath()
        val authored = savedSource(retained.resolve("src/main/sarga/example/Course.sarga"))
        SargaClientComposition().use { clients ->
            SargaWorkspaceService(clients.project) {}.use { workspaces ->
                val opened = workspaces.open(retained.toUri())
                check(opened is Result.Success)
                val project = opened.value
                val sources = LspActionSources(LspDocuments(), workspaces)
                val reader = SourceLineageReader(workspaces, sources, clients)
                val pages = ProjectViewPages(workspaces, reader)
                val closingCheckpoint = if (closeBeforeRead) 1 else 2
                var checkpoint = 0
                var providerReads = 0
                val result =
                    pages.read(
                        ProjectViewQuery(project.workspace, source = authored),
                        ProjectViewKind.RESULTS,
                        {
                            checkpoint++
                            if (checkpoint == closingCheckpoint) workspaces.remove(retained.toUri())
                        },
                    ) { target, cursor ->
                        providerReads++
                        val page = reader.receipts(ArtefactQuery(target, null, null, cursor, source = authored))
                        check(page is Result.Success)
                        assertTrue(page.value.items.isNotEmpty())
                        page
                    }
                val rejected = assertInstanceOf(Result.Failure::class.java, result)
                assertEquals("workspace.revision", rejected.diagnostics.single().code)
                assertEquals(if (closeBeforeRead) 0 else 1, providerReads)
            }
        }
    }

    private fun assertRefused(
        diagnostic: String,
        request: CompletableFuture<out WorkflowReply<*>>,
    ) {
        val reply = await(request)
        assertNull(reply.value)
        assertEquals(diagnostic, reply.diagnostics.single().code)
    }

    private fun withCourseResults(
        project: Path,
        exercise: (TestServer, ProjectSnapshot) -> Unit,
    ) {
        session { server, _ ->
            await(server.initialize(initialize(project)))
            server.initialized(InitializedParams())
            exercise(server, value(server.openProject(OpenProject(project.toUri()))))
        }
    }

    private fun assertCourseReceipts(
        views: List<ArtefactView>,
        source: SourceSpan,
    ) {
        assertTrue(views.isNotEmpty())
        assertTrue(views.all { source.uri in it.sources })
        assertTrue(views.all { it.metadata["pipelineRef"] == ":course-artefacts" })
        views.forEach { assertNotNull(it.ref.receiptId) }
    }

    private fun savedSource(path: Path): SourceSpan {
        val bytes = Files.readAllBytes(path)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        return SourceSpan(path.toUri(), null, Range(0, bytes.decodeToString().length), digest)
    }

    private fun <T> await(reply: CompletableFuture<T>): T = reply.get(SOURCE_LINEAGE_RPC_SECONDS, TimeUnit.SECONDS)

    private fun <T> value(reply: CompletableFuture<WorkflowReply<T>>): T =
        await(reply).let { checkNotNull(it.value) { it.diagnostics.joinToString { diagnostic -> diagnostic.message } } }
}

private const val SOURCE_LINEAGE_TEST_SECONDS = 120L
private const val SOURCE_LINEAGE_RPC_SECONDS = 60L
