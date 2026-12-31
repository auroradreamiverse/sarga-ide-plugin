package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineSourceRelation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourcePipelineUse
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonParser
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijCreativeSourceReviewTest : IntellijSdkPlatformTestCase() {
    private val creative get() = project.service<IntellijCreativeViews>()
    private val results get() = project.service<IntellijScopedResults>()

    fun testPipelineDefinitionListsTheExactSavedAuthoringFile() =
        withSourceCourse { course, window ->
            val file = course.root.resolve("course-artefacts.yaml")
            val choice = course.context(file, "pipeline.source-uses")
            val query = checkNotNull(choice.workflow?.sourcePipelines)
            assertEquals(file.toUri(), query.source.uri)
            assertEquals(runSourceDigest(Files.readString(file)), query.source.contentDigest)
            select("Pipelines for This Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it.startsWith(":course-artefacts · definition") }
            }
            interact { creative.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice) }
            val text = detail(window, "Sarga Source Pipeline Uses")
            assertTrue(text.contains(file.toUri().toASCIIString()))
            assertTrue(text.contains(":course-artefacts · definition"))
        }

    fun testDeclinedDefinitionDiscoveryKeepsTheSourceUseListAndReceipts() =
        withSourceCourse { course, window ->
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "pipeline.source-uses")
            select("Pipelines for This Source") { labels ->
                labels.single { it.startsWith(":course-artefacts · definition") }
            }
            val before = inventory(course.target)
            val prompts =
                approvals { interact { creative.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice) } }
            assertTrue(prompts.single().startsWith("Discover the SDK pipelines for"))
            assertTrue(detail(window, "Sarga Source Pipeline Uses").contains(":course-artefacts"))
            assertEquals(before, inventory(course.target))
        }

    fun testDefinitionOpensTheExplicitRegisteredPipelineWithoutAnotherPipelinePicker() =
        withSourceCourse { course, window ->
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "pipeline.source-uses")
            select("Pipelines for This Source") { labels ->
                labels.single { it.startsWith(":course-artefacts · definition") }
            }
            val approvals =
                approvals(Messages.YES) {
                    interact { creative.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice) }
                }
            assertEquals(2, approvals.size)
            assertTrue(approvals.first().startsWith("Discover the SDK pipelines"))
            assertTrue(approvals.last().startsWith("Open course-artefacts at "))
            val text = detail(window, "course-artefacts")
            assertTrue(text.contains("Stage dependencies"))
            assertTrue(text.contains("Typed handoffs"))
        }

    fun testSourceResultsUseTheSdkFilteredReceiptSet() =
        withSourceCourse { course, window ->
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "results.source")
            val query = checkNotNull(choice.workflow?.sourceReceipts)
            val expected = interact { readScopedArtefacts(requests, query) }.map { it.ref }.toSet()
            interact {
                results.contextual(
                    "results.source",
                    IntellijActionScope(course.target.workspace, null, null, null, course.target),
                    choice,
                )
            }
            assertEquals("Results from This Source", window.contentManager.selectedContent?.displayName)
            assertEquals(expected, visible(window))
            assertTrue(expected.all { it.target == course.target })
        }

    fun testSourceWithoutPublishedRelationshipsShowsAnExplicitEmptyView() =
        withSourceCourse { course, window ->
            val path = course.root.resolve("sarga.project.json")
            val textOnDisk = Files.readString(path)
            val source = SourceSpan(path.toUri(), null, Range(0, textOnDisk.length), runSourceDigest(textOnDisk))
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "pipeline.source-uses")
            val workflow =
                checkNotNull(
                    choice.workflow,
                ).copy(sourcePipelines = IntellijSourcePipelineQuery(course.target, source))
            interact {
                creative.contextual(
                    IntellijCreativeAction.PIPELINE_SOURCE_USES,
                    choice.copy(workflow = workflow),
                )
            }
            val text = detail(window, "Sarga Source Pipeline Uses")
            assertTrue(text.contains(path.toUri().toASCIIString()))
            assertTrue(text.contains("Sarga reported no related pipelines for this source."))
        }

    fun testSourceUseCannotBeOpenedWithAnUnrelatedSourceDigest() =
        withSourceCourse { course, window ->
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "pipeline.source-uses")
            val routed = checkNotNull(choice.workflow)
            val source = checkNotNull(routed.sourcePipelines)
            val invalid =
                source.copy(
                    source = source.source.copy(contentDigest = runSourceDigest("pipeline revision from another file")),
                )
            val before = window.contentManager.selectedContent
            val failure =
                interact {
                    runCatching {
                        creative.contextual(
                            IntellijCreativeAction.PIPELINE_SOURCE_USES,
                            choice.copy(workflow = routed.copy(sourcePipelines = invalid)),
                        )
                    }.exceptionOrNull()
                }
            assertNotNull(failure)
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testPipelineSourceActionRequiresTheChosenSourceBeforeReadingTheProvider() =
        withSourceCourse { course, window ->
            val choice = course.context(course.root.resolve("course-artefacts.yaml"), "pipeline.source-uses")
            val before = window.contentManager.selectedContent
            val failure =
                interact {
                    runCatching {
                        creative.contextual(
                            IntellijCreativeAction.PIPELINE_SOURCE_USES,
                            choice.copy(workflow = null),
                        )
                    }.exceptionOrNull()
                }
            assertEquals("Select the producing or consuming source.", failure?.message)
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testProducingPipelineOpensOnlyTheRecordedDescriptorReceipt() =
        withSourceCourse { course, window ->
            val source = course.root.resolve("src/main/sarga/example/Course.sarga")
            val choice = course.context(source, "pipeline.source-uses")
            val query = checkNotNull(choice.workflow?.sourcePipelines)
            val offered = interact { requests.query<SourceUsePage>(query, SargaWorkflowServer::sourcePipelines) }
            val produced =
                offered.items.first {
                    it.relation == PipelineSourceRelation.PRODUCER &&
                        it.stageId == "descriptor"
                }
            val expected = checkNotNull(produced.receipt)
            select("Pipelines for This Source") { labels ->
                labels.first {
                    it == "${produced.pipelineId} · producer · ${produced.stageId} · ${produced.graphRevision}"
                }
            }
            interact { creative.contextual(IntellijCreativeAction.PIPELINE_SOURCE_USES, choice) }
            assertEquals("Results for ${produced.pipelineId}", window.contentManager.selectedContent?.displayName)
            assertEquals(setOf(expected), visible(window))
        }

    fun testScopedResultInspectionReopensTheExactReceiptAndShowsRecordedInputDigests() =
        withCourse { course, window ->
            val asset = course.asset()
            select("Inspect Saved SDK Receipt", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                labels.single { it == "Native inventory" }
            }
            interact {
                val target = checkNotNull(asset.ref.target)
                val scope = IntellijActionScope(target.workspace, null, null, target.module, target)
                val choice =
                    IntellijActionCandidate(
                        "Inspect",
                        target,
                        null,
                        null,
                        null,
                        null,
                        null,
                        false,
                        null,
                        null,
                        IntellijEvidenceChoice(asset.ref, null, null, null, null, null, null, null, null, null),
                        null,
                        null,
                    )
                project.service<IntellijScopedResults>().contextual("results.inspect", scope, choice)
            }
            val selected = checkNotNull(window.contentManager.selectedContent)
            val text = detail(window, selected.displayName)
            assertTrue(text.contains(asset.ref.identity))
            for (id in asset.dependencyReceiptIds) assertTrue(text.contains(id))
        }

    fun testSavedPipelineResultOpensTheExplicitlySelectedProducingSource() =
        withSourceCourse { course, _ ->
            val editor = FileEditorManager.getInstance(project)
            val authored = course.root.resolve("src/main/sarga/example/Course.sarga")
            val definition = course.root.resolve("course-artefacts.yaml")
            val (choice, scope, view) = course.producingSources(authored)
            VfsRootAccess.allowRootAccess(testRootDisposable, course.root.toString())
            assertEquals(setOf(authored.toUri(), definition.toUri()), IntellijEvidenceViews.sources(view).toSet())
            for (requested in listOf(definition, authored)) {
                select("Producing Source") { labels -> labels.single { it == requested.toUri().toString() } }
                interact { results.contextual("results.source", scope, choice) }
                val open = checkNotNull(editor.selectedTextEditor)
                assertEquals(Files.readString(requested), open.document.text)
                assertTrue(editor.openFiles.any { it.toNioPath() == requested })
            }
        }

    fun testDeclinedProducingSourceDoesNotChooseTheFirstAuthoredFile() =
        withSourceCourse { course, window ->
            val authored = course.root.resolve("src/main/sarga/example/Course.sarga")
            val (choice, scope, view) = course.producingSources(authored)
            val editor = FileEditorManager.getInstance(project)
            val before = editor.openFiles.toList()
            val tab = window.contentManager.selectedContent
            select("Producing Source", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(IntellijEvidenceViews.sources(view).map { it.toString() }, labels)
                labels.last()
            }
            interact { results.contextual("results.source", scope, choice) }
            assertEquals(before, editor.openFiles.toList())
            assertSame(tab, window.contentManager.selectedContent)
        }

    fun testResultActionMenuRechecksTheSavedProducingSourceBeforeOpeningIt() =
        withSourceCourse { course, window ->
            val editor = FileEditorManager.getInstance(project)
            val authored = course.root.resolve("src/main/sarga/example/Course.sarga")
            val definition = course.root.resolve("course-artefacts.yaml")
            val (_, _, view) = course.producingSources(authored)
            VfsRootAccess.allowRootAccess(testRootDisposable, course.root.toString())
            editor.openFiles.filter { it.toNioPath() == definition }.forEach(editor::closeFile)
            interact { results.present("Course descriptor evidence", listOf(view)) }
            select("Sarga Result Actions") { labels -> labels.single { it == "Go to Producing Source" } }
            select("Producing Source") { labels -> labels.single { it == definition.toUri().toString() } }
            val panel = checkNotNull(window.contentManager.selectedContent).component
            val command =
                UIUtil
                    .findComponentsOfType(
                        panel,
                        JButton::class.java,
                    ).single { it.text == "Result Actions…" }
            command.doClick(0)
            interact {
                withTimeout(12_000) {
                    while (!withContext(Dispatchers.EDT) { editor.openFiles.any { it.toNioPath() == definition } }) {
                        delay(25)
                    }
                }
            }
            assertEquals(Files.readString(definition), checkNotNull(editor.selectedTextEditor).document.text)
        }

    fun testScopedResultsReadsTheSelectedWorkspace() =
        withCourse { course, window ->
            val owner = course.target.workspace
            val results = project.service<IntellijScopedResults>()
            val expected = interact { results.projectReceipts(owner) }.items.map { it.ref }.toSet()
            assertTrue(expected.isNotEmpty())
            interact { results.workspace(owner, null) }
            assertEquals("Sarga Project Results", window.contentManager.selectedContent?.displayName)
            assertEquals(expected, visible(window))
        }

    fun testContextualAssetInspectUsesTheSdkProvenanceForTheSelectedReceipt() =
        withCourse { course, window ->
            val saved = course.asset().ref
            val view = interact { requests.query<AssetView>(saved, SargaWorkflowServer::asset) }
            val creative = project.service<IntellijCreativeViews>()
            interact { creative.contextual(IntellijCreativeAction.ASSET_INSPECT, course.assetChoice(saved)) }
            val content = detail(window, "Sarga Asset")
            assertTrue(content.contains(saved.identity))
            assertTrue(content.contains(saved.uri.toString()))
            view.provenance
                ?.sources
                .orEmpty()
                .forEach { assertTrue(content.contains("Source · $it")) }
            view.provenance
                ?.dependencies
                .orEmpty()
                .forEach { assertTrue(content.contains("Input · ${it.receiptId}")) }
        }

    fun testContextualAssetWithoutAuthoredOriginsKeepsAllEditorsUnchanged() =
        withCourse { course, _ ->
            val saved = course.asset().ref
            val view = interact { requests.query<AssetView>(saved, SargaWorkflowServer::asset) }
            assertNull(saved.source)
            assertTrue(
                view.provenance
                    ?.sources
                    .orEmpty()
                    .isEmpty(),
            )
            val before = FileEditorManager.getInstance(project).openFiles.toSet()
            val notices = mutableListOf<String>()
            val prompt =
                TestDialogManager.setTestDialog { text ->
                    notices.add(text)
                    Messages.OK
                }
            try {
                interact {
                    project.service<IntellijCreativeViews>().contextual(
                        IntellijCreativeAction.ASSET_SOURCE,
                        course.assetChoice(saved),
                    )
                }
            } finally {
                TestDialogManager.setTestDialog(prompt)
            }
            assertEquals(listOf("Sarga returned no eligible selections."), notices)
            assertEquals(before, FileEditorManager.getInstance(project).openFiles.toSet())
        }

    fun testNativeAssetReviewCanBeDeclinedWithoutOpeningAnyExternalTool() =
        withCourse { course, window ->
            val saved = course.asset().ref
            val before = inventory(course.target)
            val previous = window.contentManager.selectedContent
            val received = mutableListOf<String>()
            val dialog =
                TestDialogManager.setTestDialog { message ->
                    received.add(message)
                    Messages.NO
                }
            try {
                interact {
                    project.service<IntellijCreativeViews>().contextual(
                        IntellijCreativeAction.ASSET_NATIVE,
                        course.assetChoice(saved),
                    )
                }
            } finally {
                TestDialogManager.setTestDialog(dialog)
            }
            val review = received.single()
            assertTrue(review.contains(saved.identity))
            assertTrue(review.contains(saved.uri.toString()))
            assertTrue(review.contains(checkNotNull(saved.receiptId)))
            assertSame(previous, window.contentManager.selectedContent)
            assertEquals(before, inventory(course.target))
        }

    fun testEntryWithoutAnOwningTargetCannotReviewANativeAssetHandoff() =
        withCourse { course, window ->
            val saved = course.asset().ref
            val choice = course.assetChoice(saved).copy(target = null)
            val prior = window.contentManager.selectedContent
            val error =
                interact {
                    runCatching {
                        project.service<IntellijCreativeViews>().contextual(IntellijCreativeAction.ASSET_NATIVE, choice)
                    }.exceptionOrNull()
                }
            assertEquals("Select the asset's Sarga target.", error?.message)
            assertSame(prior, window.contentManager.selectedContent)
        }

    private fun withCourse(exercise: (Course, ToolWindow) -> Unit) {
        val evidence = environmentPath("SARGA_INTELLIJ_CREATIVE_EVIDENCE")
        val archived =
            decode<ProjectSnapshot>(
                JsonParser
                    .parseString(
                        Files.readString(evidence.resolve("current/course-project.json")),
                    ).asJsonObject
                    .get("value"),
            )
        withCourse(Path.of(archived.workspace.root), exercise)
    }

    private fun withSourceCourse(exercise: (Course, ToolWindow) -> Unit) =
        withCourse(environmentPath("SARGA_INTELLIJ_COURSE_PROJECT"), exercise)

    private fun withCourse(
        root: Path,
        exercise: (Course, ToolWindow) -> Unit,
    ) {
        val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
        val target = snapshot.targets.single { it.ref.target == "course" }.ref
        val file = checkNotNull(VfsUtil.findFile(root, true))
        project.service<IntellijAdapter>().projectChanged(
            ProjectChange(snapshot.workspace.root, snapshot.copy(active = target), false),
        )
        UIUtil.dispatchAllInvocationEvents()
        val manager = ToolWindowManager.getInstance(project)
        val existing = manager.getToolWindow("Sarga")
        val window = existing ?: manager.registerToolWindow("Sarga") { canCloseContent = true }
        try {
            exercise(Course(root, file, target), window)
        } finally {
            if (existing == null) manager.unregisterToolWindow("Sarga")
        }
    }

    private inner class Course(
        val root: Path,
        val file: VirtualFile,
        val target: TargetRef,
    ) {
        fun context(
            path: Path,
            key: String,
        ): IntellijActionCandidate {
            val text = Files.readString(path)
            val source = SourceSpan(path.toUri(), null, Range(0, text.length), runSourceDigest(text))
            return IntellijActionCandidate(
                label = path.fileName.toString(),
                target = target,
                buildAction = null,
                destination = null,
                entryId = null,
                sourceEntry = null,
                role = null,
                requiresGradlePreparation = false,
                preparationFingerprint = null,
                diagnostic = null,
                evidence = null,
                workflow =
                    IntellijWorkflowChoice(
                        pipeline = null,
                        pipelineSource = null,
                        pipelineFormat = null,
                        pipelineWorkspace = null,
                        test = null,
                        testResult = null,
                        run = null,
                        runResults = null,
                        debugger = null,
                        active = null,
                        artefacts = emptyList(),
                        logUris = emptyList(),
                        runtime = null,
                        capture = null,
                        sourceReceipts =
                            if (key ==
                                "results.source"
                            ) {
                                ArtefactQuery(target, null, null, null, source = source)
                            } else {
                                null
                            },
                        sourcePipelines =
                            if (key ==
                                "pipeline.source-uses"
                            ) {
                                IntellijSourcePipelineQuery(target, source)
                            } else {
                                null
                            },
                    ),
                nativeEntryLocation = null,
            )
        }

        fun producingSources(authored: Path): Triple<IntellijActionCandidate, IntellijActionScope, ArtefactView> {
            val selection = context(authored, "pipeline.source-uses")
            val query = checkNotNull(selection.workflow?.sourcePipelines)
            val exact =
                interact { requests.query<SourceUsePage>(query, SargaWorkflowServer::sourcePipelines) }
                    .items
                    .first { it.relation == PipelineSourceRelation.PRODUCER && it.stageId == "descriptor" }
            val ref = checkNotNull(exact.receipt)
            val view = interact { requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact) }
            assertNull(view.ref.source)
            val subject = IntellijActionSubject(evidence = IntellijEvidenceSelection(result = view.ref))
            val context = interact { requests.actionContext(IntellijActionSelection(subject, target.workspace)) }
            val action = context.actions.single { it.id == "results.source" && it.diagnostic == null }
            return Triple(action.candidates.single { it.evidence?.ref == view.ref }, context.scope, view)
        }

        fun assetChoice(ref: ArtefactRef): IntellijActionCandidate =
            context(root.resolve("sarga.build.json"), "asset").copy(
                evidence = IntellijEvidenceChoice(ref, null, null, null, null, null, null, null, null, null),
                workflow = null,
            )

        fun asset(): ArtefactView =
            interact { readSavedArtefacts(requests, target) }.single { it.metadata["stageId"] == "blender-import" }
    }

    private fun inventory(target: TargetRef): Set<ArtefactRef> =
        interact { readSavedArtefacts(requests, target) }.map { it.ref }.toSet()

    private fun approvals(
        answer: Int = Messages.NO,
        action: () -> Unit,
    ): List<String> {
        val prompts = mutableListOf<String>()
        val original =
            TestDialogManager.setTestDialog {
                prompts += it
                answer
            }
        try {
            action()
        } finally {
            TestDialogManager.setTestDialog(original)
        }
        return prompts
    }

    private fun detail(
        window: ToolWindow,
        heading: String,
    ): String {
        val tab = checkNotNull(window.contentManager.selectedContent)
        assertEquals(heading, tab.displayName)
        return checkNotNull(UIUtil.findComponentOfType(tab.component, JBTextArea::class.java)).text
    }

    private fun visible(window: ToolWindow): Set<ArtefactRef> {
        val panel = checkNotNull(window.contentManager.selectedContent).component
        val tree = checkNotNull(UIUtil.findComponentOfType(panel, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull {
                ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref
            }.toSet()
    }

    private data class SourceUsePage(
        val items: List<SourcePipelineUse>,
        val next: String?,
        val diagnostics: List<Diagnostic>,
    )
}
