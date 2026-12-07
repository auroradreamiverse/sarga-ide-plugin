package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildReceiptEvidence
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JButton
import javax.swing.tree.DefaultMutableTreeNode

internal class IntellijScopedResultReplyTest : IntellijNativeReplyTestCase() {
    private val results get() = project.service<IntellijScopedResults>()
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val receipt = row("retained-package")
    private val scope = IntellijActionScope(workspace, null, null, target.module, target)
    private val revise = Diagnostic("STALE_RESULT", "error", "Review the new saved receipt.", null, null, null)

    fun testProjectInventoryPaginatesInOrderAndDeduplicatesMessagesWithinEachOwner() {
        val rendering = target.copy(module = ":movie", target = "render")
        val import = row("imported-course")
        val cook = row("cooked-course")
        val firstIssue = IntellijProjectTargetDiagnostic(target, listOf(revise, revise))
        val cooling = revise.copy(code = "PACKAGE_IN_PROGRESS", message = "Cook is in progress.")
        val another = IntellijProjectTargetDiagnostic(rendering, listOf(revise))
        page(null, listOf(import), "cook", issues = listOf(firstIssue))
        page("cook", listOf(cook), "package", issues = listOf(firstIssue, another))
        page(
            "package",
            listOf(receipt),
            null,
            issues = listOf(IntellijProjectTargetDiagnostic(target, listOf(cooling))),
        )
        val inventory = interact { results.projectReceipts(workspace) }
        assertEquals(listOf(import, cook, receipt), inventory.items)
        assertEquals(
            listOf(
                "${target.module} · ${target.target} · ${revise.description()}",
                "${rendering.module} · ${rendering.target} · ${revise.description()}",
                "${target.module} · ${target.target} · ${cooling.description()}",
            ),
            inventory.diagnostics,
        )
    }

    fun testRepeatedProjectCursorsAndChangedRevisionsDoNotReturnPartialResults() {
        page(null, listOf(receipt), "page-2")
        page("page-2", emptyList(), "page-2")
        assertEquals(
            "The SDK returned the same Results page twice.",
            fails { results.projectReceipts(workspace) },
        )
        page(null, listOf(receipt), "page-2")
        page("page-2", emptyList(), "page-3", revision = "results-r10")
        assertEquals(
            "The Sarga receipt inventory changed. Open Results again.",
            fails { results.projectReceipts(workspace) },
        )
        page(null, listOf(receipt), "page-2")
        page("page-2", listOf(row("package-b")), "page-3")
        page("page-3", emptyList(), "page-2")
        assertEquals(
            "The SDK returned the same Results page twice.",
            fails { results.projectReceipts(workspace) },
        )
    }

    fun testEmptyProjectResultsKeepAllOwnerDiagnosticsAndDisableReceiptCommands() {
        page(null, emptyList(), null, issues = listOf(IntellijProjectTargetDiagnostic(target, listOf(revise))))
        withEvidenceWindow { window ->
            interact { results.contextual("game.results", scope, null) }
            val text = evidenceText(window, "Sarga Project Results")
            assertTrue(text.contains(revise.description()))
            assertTrue(text.contains("Sarga returned no results for this selection."))
            for (command in IntellijResultCommand.entries) {
                assertFalse(button(window, command).isEnabled)
            }
        }
    }

    fun testTargetResultsUseSdkReceiptScopeWithoutFallingBackToTheProjectInventory() {
        val tablet = target.copy(target = "tablet")
        val row = row("tablet-build", tablet)
        val query = ArtefactQuery(tablet, null, null, null)
        scoped(query, listOf(row))
        withEvidenceWindow { window ->
            interact { results.contextual("results.project", scope, candidate(row.ref).copy(target = tablet)) }
            assertEquals("Results for :course · tablet", window.contentManager.selectedContent?.displayName)
            assertEquals(listOf(row.ref), displayed(window))
        }
    }

    fun testInspectReconstructedDetachedAndNamedResultsRespectTheSdkTitleAndReceipt() =
        withEvidenceWindow { window ->
            val detached = receipt.ref.copy(receiptId = null, target = null)
            val cases =
                listOf(
                    "Saved Artefact" to receipt.copy(ref = detached),
                    "Reconstructed Artefact" to receipt.copy(ref = detached, reconstructed = true),
                    "Unreal Imported Asset" to
                        receipt.copy(ref = detached, metadata = mapOf("nativeKind" to "Unreal Imported Asset")),
                )
            for ((title, view) in cases) {
                reopen(view)
                interact { results.contextual("results.inspect", scope, candidate(view.ref)) }
                assertTrue(evidenceText(window, title).contains(view.ref.identity))
            }
        }

    fun testOpenFallsBackToTheReceiptWhenTheSdkPreviewIsUnavailableOrAmbiguous() =
        withEvidenceWindow { window ->
            val detached = receipt.copy(ref = receipt.ref.copy(receiptId = null, target = null))
            val valid = candidate(detached.ref)
            val preview = IntellijContextualAction("results.preview", "Preview", listOf(valid), null)
            val responses =
                listOf(
                    emptyList(),
                    listOf(preview.copy(diagnostic = revise)),
                    listOf(preview.copy(candidates = emptyList())),
                    listOf(preview.copy(candidates = listOf(valid.copy(diagnostic = revise)))),
                    listOf(preview.copy(candidates = listOf(valid, valid.copy(label = "Alternate frame")))),
                    listOf(preview.copy(candidates = listOf(valid.copy(evidence = null)))),
                    listOf(preview),
                )
            for (actions in responses) {
                reopen(detached)
                context(detached.ref, actions)
                interact { results.contextual("results.open", scope, valid) }
                assertTrue(evidenceText(window, "Saved Artefact").contains(detached.ref.identity))
            }
        }

    fun testProducingStageFallsBackToBuildEvidenceAndKeepsOnlyMatchingGraphReceipts() =
        withEvidenceWindow { window ->
            val pipeline = ":course-pipeline"
            val graph = "graph-r9"
            val metadata =
                mapOf(
                    "pipelineRef" to pipeline,
                    "workflowGraphRevision" to graph,
                    "producerId" to "course-build",
                )
            val evidence = BuildReceiptEvidence("package", "unreal", 1, emptyList(), emptyList(), true)
            val opened = receipt.copy(ref = receipt.ref.copy(buildEvidence = evidence), metadata = metadata)
            val match = row("matching").copy(metadata = metadata)
            val otherPipeline = row("other-pipeline").copy(metadata = metadata + ("pipelineRef" to ":other"))
            val otherRevision =
                row(
                    "other-revision",
                ).copy(metadata = metadata + ("workflowGraphRevision" to "graph-r8"))
            val incomplete = row("incomplete")
            reopen(opened)
            context(opened.ref)
            scoped(
                ArtefactQuery(target, null, null, null, producerId = "course-build", stageId = "package"),
                listOf(match, otherPipeline, otherRevision, incomplete),
            )
            select("Sarga Result Actions") { it.single().also { label -> assertEquals("View Producing Stage", label) } }
            present(window, opened)
            click(window, IntellijResultCommand.ACTIONS)
            await("Results for package") { window.title() == "Results for package" }
            assertEquals(listOf(match.ref), displayed(window))
            assertTrue(evidenceText(window, "Results for package").contains(graph))
        }

    fun testRelatedInputInventoryShowsMissingReceiptIdsAlongsideTheRecoveredExactInput() =
        withEvidenceWindow { window ->
            val parent = receipt.copy(dependencyReceiptIds = listOf("earlier-import", "old-cook", "old-cook"))
            val dependency = row("earlier-import")
            reopen(parent)
            context(parent.ref)
            page(null, listOf(dependency, row("unrelated-build")), null)
            select("Sarga Result Actions") { it.single().also { label -> assertEquals("Open Related Input", label) } }
            present(window, parent)
            click(window, IntellijResultCommand.ACTIONS)
            val title = "Inputs for ${parent.ref.receiptId}"
            await(title) { window.title() == title }
            assertEquals(listOf(dependency.ref), displayed(window))
            assertEquals(
                1,
                Regex("Related receipt unavailable · old-cook").findAll(evidenceText(window, title)).count(),
            )
        }

    fun testResultActionsKeepMultipleCandidateLabelsAndReopenOnlyTheSelectedCurrentOne() =
        withEvidenceWindow { window ->
            val prior = receipt.copy(ref = receipt.ref.copy(receiptId = null))
            val selected = prior.copy(ref = row("selected-import").ref.copy(receiptId = null))
            val first = candidate(prior.ref).copy(label = "Review package")
            val second = candidate(selected.ref).copy(label = "Review import")
            val available = IntellijContextualAction("results.inspect", "Inspect", listOf(first, second), null)
            reopen(prior)
            context(prior.ref, listOf(available))
            context(prior.ref, listOf(available.copy(candidates = listOf(second, first))))
            reopen(selected)
            select("Sarga Result Actions") { labels ->
                assertEquals(listOf("Inspect · Review package", "Inspect · Review import"), labels)
                labels.last()
            }
            present(window, prior)
            click(window, IntellijResultCommand.ACTIONS)
            await("saved evidence to open") { window.title() == "Saved Artefact" }
            assertTrue(evidenceText(window, "Saved Artefact").contains(selected.ref.identity))
        }

    fun testAfterThePickerStaleDuplicateAndBlockedActionsCannotOpenAnotherResult() =
        withEvidenceWindow { window ->
            val chosen = candidate(receipt.ref)
            val action = IntellijContextualAction("results.inspect", "Inspect", listOf(chosen), null)
            val changed =
                listOf(
                    emptyList(),
                    listOf(action, action),
                    listOf(action.copy(diagnostic = revise)),
                    listOf(action.copy(candidates = emptyList())),
                    listOf(action.copy(candidates = listOf(chosen, chosen))),
                    listOf(action.copy(candidates = listOf(chosen.copy(diagnostic = revise)))),
                    listOf(
                        action.copy(
                            candidates = listOf(chosen.copy(evidence = candidate(row("replacement").ref).evidence)),
                        ),
                    ),
                )
            for (actions in changed) {
                reopen(receipt)
                context(receipt.ref, listOf(action))
                context(receipt.ref, actions)
                select("Sarga Result Actions") { it.single() }
                present(window, receipt)
                assertEquals(
                    actions.toString(),
                    "The saved result action changed. Open Results again.",
                    clickMessage(window, IntellijResultCommand.ACTIONS),
                )
                assertEquals("Retained Package", window.title())
                assertEquals(listOf(receipt.ref), displayed(window))
            }
        }

    fun testUnavailableActionsShowTheExactProviderReasonBeforeRecheckingTheSelection() =
        withEvidenceWindow { window ->
            val chosen = candidate(receipt.ref)
            val action = IntellijContextualAction("results.inspect", "Inspect", listOf(chosen), null)
            val cases =
                listOf(
                    action.copy(candidates = emptyList(), diagnostic = revise) to revise,
                    action.copy(candidates = listOf(chosen.copy(diagnostic = revise))) to revise,
                    action.copy(
                        diagnostic = revise,
                        candidates = listOf(chosen.copy(diagnostic = revise.copy(code = "IGNORED"))),
                    ) to
                        revise,
                )
            for ((blocked, issue) in cases) {
                reopen(receipt)
                context(receipt.ref, listOf(blocked))
                select("Sarga Result Actions") {
                    it.single().also { label ->
                        assertTrue(label.contains(issue.description()))
                    }
                }
                present(window, receipt)
                assertEquals(issue.description(), clickMessage(window, IntellijResultCommand.ACTIONS))
            }
        }

    fun testMissingOrReplacedReceiptDoesNotReachAnActionPicker() =
        withEvidenceWindow { window ->
            val replacement = receipt.copy(ref = receipt.ref.copy(identity = "replacement"))
            reopen(replacement, expected = receipt.ref)
            present(window, receipt)
            assertEquals(
                "Sarga returned a different receipt. Open Results again.",
                clickMessage(window, IntellijResultCommand.ACTIONS),
            )
        }

    fun testRecordedLogFiltersMalformedRemoteAndDuplicateLocationsBeforeOpeningOnlyTheRetainedFile() =
        withFiles("cook-log", "remote-placeholder") { files ->
            withEvidenceWindow { window ->
                val selected = files.first()
                val reported =
                    revise.copy(
                        log = receipt.ref.copy(uri = selected.toUri()),
                        logReferences =
                            listOf(
                                selected.toString(),
                                selected.toUri().toString(),
                                "https://course.invalid/cook.log",
                                "file://sdk-host/share/cook.log",
                                "invalid URI %",
                                "relative/cook.log",
                            ),
                    )
                val opened = receipt.copy(diagnostics = listOf(reported, reported))
                reopen(opened)
                context(opened.ref)
                select("Sarga Result Actions") {
                    it.single().also { label ->
                        assertEquals("Open Recorded Log", label)
                    }
                }
                present(window, opened)
                click(window, IntellijResultCommand.ACTIONS)
                awaitFile(selected)
                assertFalse(isOpen(files.last()))
                assertEquals("Verified cook-log", Files.readString(selected))
            }
        }

    fun testMultipleRecordedLogsUseTheExactChosenLocalUri() =
        withFiles("cook-log", "package-log") { files ->
            withEvidenceWindow { window ->
                val chosen = files.last()
                val opened = receipt.copy(diagnostics = listOf(revise.copy(logReferences = files.map(Path::toString))))
                reopen(opened)
                context(opened.ref)
                select("Sarga Result Actions") { it.single() }
                select("Recorded Log") { options ->
                    assertEquals(files.map { it.toUri().toString() }, options)
                    options.last()
                }
                present(window, opened)
                click(window, IntellijResultCommand.ACTIONS)
                awaitFile(chosen)
                assertFalse(isOpen(files.first()))
                assertEquals("Verified package-log", Files.readString(chosen))
            }
        }

    fun testSavedReceiptSourceSpanTakesPrecedenceOverOtherAttestedFiles() =
        withFiles("course-source", "other-source") { files ->
            val source = files.first()
            val span = SourceSpan(source.toUri(), 1, Range(9, 9), runSourceDigest(Files.readString(source)))
            val view = receipt.copy(ref = receipt.ref.copy(source = span), sources = listOf(files.last().toUri()))
            reopen(view)
            interact { results.contextual("results.source", scope, candidate(view.ref)) }
            awaitFile(source)
            val active = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
            assertEquals(9, active.caretModel.offset)
            assertFalse(isOpen(files.last()))
        }

    fun testAttestedSourcesRequireTheExactSelectedFileWhenNoSpanWasReported() =
        withFiles("course-source", "generated-source") { files ->
            val view = receipt.copy(sources = files.map(Path::toUri))
            reopen(view)
            select("Producing Source") { options ->
                assertEquals(files.map { it.toUri().toString() }, options)
                options.last()
            }
            interact { results.contextual("results.source", scope, candidate(view.ref)) }
            awaitFile(files.last())
            assertFalse(isOpen(files.first()))
        }

    fun testUnknownSourceAndUnsafeRevealNeverOpenAnExternalLocation() {
        val locations = listOf(URI("https://course.invalid/Native"), URI("file://remote/course/Native"))
        for (uri in locations) {
            val view = receipt.copy(ref = receipt.ref.copy(uri = uri), sources = listOf(uri))
            reopen(view)
            assertEquals(
                "The Sarga SDK did not return a local source.",
                fails {
                    results.contextual("results.source", scope, candidate(view.ref))
                },
            )
            reopen(view)
            assertEquals(
                "The Sarga SDK did not return a local file.",
                fails {
                    results.contextual("results.reveal", scope, candidate(view.ref))
                },
            )
        }
        reopen(receipt)
        assertEquals(
            "The selected Sarga output is no longer available.",
            fails { results.contextual("results.reveal", scope, candidate(receipt.ref)) },
        )
    }

    fun testResultMenuUsesAuthoredSourceInventoryWithoutOpeningAnUnrelatedReceipt() =
        withEvidenceWindow { window ->
            val source = SourceSpan(workspace.root.resolve("Course.sarga"), 9, Range(0, 7), "source-r9")
            val query = ArtefactQuery(target, null, null, null, source = source)
            val workflow =
                decode<IntellijWorkflowChoice>(
                    wireJson.toJsonTree(
                        mapOf(
                            "sourceReceipts" to query,
                            "artefacts" to emptyList<ArtefactRef>(),
                            "logUris" to emptyList<URI>(),
                        ),
                    ),
                )
            val pinned = candidate(receipt.ref).copy(workflow = workflow)
            scoped(query, listOf(receipt))
            interact { results.contextual("results.source", scope, pinned) }
            assertEquals("Results from This Source", window.title())
            assertEquals(listOf(receipt.ref), displayed(window))
        }

    fun testMissingOrDisabledResultContextCannotReuseSelectionFromPreviouslyOpenedReceipt() =
        withEvidenceWindow { window ->
            present(window, receipt)
            val previous = window.contentManager.selectedContent
            val base = candidate(receipt.ref)
            for ((action, choice, expected) in listOf(
                Triple("results.open", null, "Select the exact Sarga result."),
                Triple("results.source", base.copy(evidence = null), "Select the exact saved result."),
                Triple("results.open", base.copy(diagnostic = revise), revise.description()),
                Triple("results.delivery", base.copy(diagnostic = revise), revise.description()),
                Triple("results.open-native", base, "Select the verified native media receipt."),
            )) {
                assertEquals(expected, fails { results.contextual(action, scope, choice) })
                assertSame(previous, window.contentManager.selectedContent)
            }
        }

    fun testProjectAndGameResultsCannotInferAnOwnerFromTheCurrentIDEFile() {
        val missing = IntellijActionScope(null, null, null, null, null)
        for (command in listOf("results.project", "game.results")) {
            for (choice in listOf(null, candidate(receipt.ref).copy(target = null))) {
                assertEquals(
                    "Select the current Sarga project.",
                    fails { results.contextual(command, missing, choice) },
                )
            }
        }
    }

    fun testGameResultsUsesThePreparedTargetEvenWhenTheMenuWasOpenedFromAnotherWorkspace() =
        withEvidenceWindow { window ->
            val foreign = WorkspaceRef("foreign", URI("file:///foreign/"), 9)
            val selected = candidate(receipt.ref)
            scoped(ArtefactQuery(target, null, null, null), listOf(receipt))
            interact { results.contextual("game.results", scope.copy(workspace = foreign), selected) }
            assertEquals(listOf(receipt.ref), displayed(window))
            assertEquals("Results for ${target.module} · ${target.target}", window.title())
        }

    fun testOpenResultsUsesTheExactEligiblePreviewAndDisplaysItsLocalImage() =
        withFiles("course-render") { files ->
            withEvidenceWindow { window ->
                val file = files.single()
                assertTrue(ImageIO.write(BufferedImage(13, 9, BufferedImage.TYPE_INT_RGB), "png", file.toFile()))
                val visible = receipt.copy(ref = receipt.ref.copy(uri = file.toUri(), format = "png"))
                val view =
                    MediaView(
                        visible.ref,
                        file.toUri(),
                        "image/png",
                        CapabilitySet(emptySet(), emptyMap(), "registered"),
                        null,
                        null,
                        emptyList(),
                        emptyList(),
                        metadata = mapOf("camera" to "Arrival"),
                    )
                val selection = MediaRequest(target, visible.ref, null, null, null, null, null)
                val offered =
                    candidate(
                        visible.ref,
                    ).let { it.copy(evidence = checkNotNull(it.evidence).copy(media = selection)) }
                val rejected = offered.copy(label = "Unavailable view", diagnostic = revise)
                reopen(visible)
                context(
                    visible.ref,
                    listOf(IntellijContextualAction("results.preview", "Preview", listOf(rejected, offered), null)),
                )
                nativeReply("preview", view) { assertEquals(selection, decode<MediaRequest>(it)) }
                present(window, visible)
                click(window, IntellijResultCommand.OPEN)
                await("Sarga Media") { window.title() == "Sarga Media" }
                assertTrue(evidenceText(window, "Sarga Media").contains("Arrival"))
                val image =
                    UIUtil
                        .findComponentsOfType(
                            checkNotNull(window.contentManager.selectedContent).component,
                            JBLabel::class.java,
                        ).single { it.accessibleContext.accessibleName == "Sarga Media" }
                assertEquals(13, image.icon.iconWidth)
                assertEquals(9, image.icon.iconHeight)
            }
        }

    fun testResultsRenderStartsWithTheExactPinnedSourceAndStopsOnTheProviderDiagnostic() {
        val selection = MediaRequest(target, receipt.ref, null, null, null, null, null)
        val offered =
            candidate(
                receipt.ref,
            ).let { it.copy(evidence = checkNotNull(it.evidence).copy(media = selection)) }
        nativeReject("renderOptions", revise) { assertEquals(selection, decode<MediaRequest>(it)) }
        assertEquals(revise.description(), fails { results.contextual("results.render", scope, offered) })
    }

    fun testNativeResultsCannotOpenWithoutAStoredMediaSelectionAndOwner() {
        val entry = candidate(receipt.ref)
        assertEquals(
            "Select the verified native media receipt.",
            fails { results.contextual("results.open-native", scope, entry) },
        )
        val withOwnerMissing =
            entry.copy(
                evidence =
                    checkNotNull(entry.evidence).copy(
                        nativeMedia =
                            aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaHandoffSelection(
                                receipt.ref.copy(target = null),
                                null,
                            ),
                    ),
            )
        assertNotNull(fails { results.contextual("results.open-native", scope, withOwnerMissing) })
    }

    fun testSavedStageWithoutARecordedPipelineOrGraphDisplaysAllReportedStageReceipts() =
        withEvidenceWindow { window ->
            val stage = "descriptor"
            val opened = receipt.copy(metadata = receipt.metadata + ("stageId" to stage))
            val current =
                row("descriptor-a").copy(
                    metadata =
                        mapOf(
                            "stageId" to stage,
                            "workflowGraphRevision" to "graph-r9",
                        ),
                )
            val prior =
                row("descriptor-b").copy(
                    metadata =
                        mapOf(
                            "stageId" to stage,
                            "workflowGraphRevision" to "graph-r8",
                        ),
                )
            reopen(opened)
            context(opened.ref)
            scoped(ArtefactQuery(target, null, null, null, stageId = stage), listOf(current, prior))
            select("Sarga Result Actions") { it.single() }
            present(window, opened)
            click(window, IntellijResultCommand.ACTIONS)
            await("Results for $stage") { window.title() == "Results for $stage" }
            assertEquals(setOf(current.ref, prior.ref), displayed(window).toSet())
        }

    fun testCancellingRecordedLogSelectionLeavesExistingResultsAndOpensNoFile() =
        withFiles("cook-log", "package-log") { files ->
            withEvidenceWindow { window ->
                val opened = receipt.copy(diagnostics = listOf(revise.copy(logReferences = files.map(Path::toString))))
                reopen(opened)
                context(opened.ref)
                select("Sarga Result Actions") { it.single() }
                val dismissed = CompletableDeferred<Unit>()
                select("Recorded Log", DialogWrapper.CANCEL_EXIT_CODE) { options ->
                    assertEquals(files.map { it.toUri().toString() }, options)
                    dismissed.complete(Unit)
                    options.last()
                }
                present(window, opened)
                click(window, IntellijResultCommand.ACTIONS)
                interact { dismissed.await() }
                assertTrue(files.none(::isOpen))
                assertEquals("Retained Package", window.title())
                assertEquals(listOf(opened.ref), displayed(window))
            }
        }

    fun testRelatedReceiptsAlreadyVisibleInResultsDoNotRequeryTheProjectInventory() =
        withEvidenceWindow { window ->
            val baked = row("retained-mesh")
            val shader = row("retained-material")
            val parent = receipt.copy(dependencyReceiptIds = listOf("retained-mesh", "retained-material"))
            reopen(parent)
            context(parent.ref)
            select("Sarga Result Actions") { labels ->
                assertEquals(listOf("Open Related Input"), labels)
                labels.single()
            }
            interact {
                results.present(
                    "Retained Package Dependencies",
                    listOf(parent, baked, shader, row("unrelated")),
                )
            }
            val tree =
                checkNotNull(
                    UIUtil.findComponentOfType(
                        checkNotNull(window.contentManager.selectedContent).component,
                        Tree::class.java,
                    ),
                )
            val nodes = (tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList()
            val selection =
                nodes.filterIsInstance<DefaultMutableTreeNode>().single {
                    (it.userObject as? IntellijResultRow)?.artefact?.ref ==
                        parent.ref
                }
            tree.selectionPath = javax.swing.tree.TreePath(selection.path)
            click(window, IntellijResultCommand.ACTIONS)
            val title = "Inputs for ${parent.ref.receiptId}"
            await(title) { window.title() == title }
            assertEquals(setOf(baked.ref, shader.ref), displayed(window).toSet())
            assertFalse(evidenceText(window, title).contains("Related receipt unavailable"))
        }

    fun testResultWithoutAnOwningTargetCannotSearchAnotherProjectsStageOrInputReceipts() =
        withEvidenceWindow { window ->
            val unattested =
                receipt.copy(
                    ref = receipt.ref.copy(target = null),
                    dependencyReceiptIds = listOf("mesh"),
                    metadata = mapOf("stageId" to "package", "availability" to "current"),
                )
            for ((action, expected) in listOf(
                "View Producing Stage" to "Select a receipt with its original target.",
                "Open Related Input" to "Required value was null.",
            )) {
                reopen(unattested)
                context(unattested.ref)
                select("Sarga Result Actions") { labels ->
                    assertEquals(listOf("View Producing Stage", "Open Related Input"), labels)
                    labels.single { it == action }
                }
                present(window, unattested)
                assertEquals(expected, clickMessage(window, IntellijResultCommand.ACTIONS))
                assertEquals("Retained Package", window.title())
                assertEquals(listOf(unattested.ref), displayed(window))
            }
        }

    fun testResultInspectionOpensTheExactRetainedMatrixThroughItsOwnTestView() =
        withEvidenceWindow { window ->
            val matrix = receipt.copy(ref = receipt.ref.copy(format = "sarga-test-matrix"))
            reopen(matrix)
            nativeReply(
                "retainedTests",
                emptyList<aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult>(),
            ) {
                assertEquals(matrix.ref, decode<ArtefactRef>(it))
            }
            interact { results.contextual("results.inspect", scope, candidate(matrix.ref)) }
            val summary = evidenceText(window, "Sarga Test Matrix")
            assertTrue(summary.contains(checkNotNull(matrix.ref.receiptId)))
            assertTrue(summary.contains(matrix.ref.identity))
            assertTrue(summary.contains(matrix.ref.uri.toString()))
        }

    fun testCancellingTheProducingSourcePickerNeverOpensTheOtherAttestedFile() =
        withFiles("course-source", "generated-source") { files ->
            val view = receipt.copy(sources = files.map(Path::toUri))
            reopen(view)
            select("Producing Source", DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(files.map { it.toUri().toString() }, labels)
                labels.last()
            }
            interact { results.contextual("results.source", scope, candidate(view.ref)) }
            assertTrue(files.none(::isOpen))
        }

    fun testDismissingResultActionsNeverReopensASecondCandidateOrShowsAnUnsupportedCommand() =
        withEvidenceWindow { window ->
            val action = IntellijContextualAction("results.inspect", "Inspect", listOf(candidate(receipt.ref)), null)
            val unsupported = action.copy(id = "results.unregistered", label = "Unregistered result action")
            val default = action.copy(id = "results.open", label = "Open")
            reopen(receipt)
            context(receipt.ref, listOf(default, unsupported, action))
            val dismissed = CompletableDeferred<Unit>()
            select("Sarga Result Actions", exit = DialogWrapper.CANCEL_EXIT_CODE) { labels ->
                assertEquals(listOf("Inspect"), labels)
                dismissed.complete(Unit)
                labels.single()
            }
            present(window, receipt)
            val before = window.contentManager.selectedContent
            click(window, IntellijResultCommand.ACTIONS)
            interact { dismissed.await() }
            assertSame(before, window.contentManager.selectedContent)
        }

    fun testLegacyMatrixWithoutAReceiptKeepsItsEvidenceWithoutEnteringTestHistory() =
        withEvidenceWindow { window ->
            val ref = receipt.ref.copy(receiptId = null, format = "sarga-test-matrix", identity = "recorded-matrix")
            val legacy = receipt.copy(ref = ref)
            reopen(legacy)
            nativeReply("artefacts", Page(listOf(legacy), null, "saved-r9")) {
                assertEquals(ArtefactQuery(target, null, null, null), decode<ArtefactQuery>(it))
            }
            interact { results.contextual("results.inspect", scope, candidate(ref)) }
            assertTrue(evidenceText(window, "Saved Artefact").contains("recorded-matrix"))
        }

    fun testLegacyResultCanListItsPinnedInputWithoutSubstitutingANewReceiptForTheParent() =
        withEvidenceWindow { window ->
            val dependency = row("retained-mesh")
            val parent =
                receipt.copy(
                    ref = receipt.ref.copy(receiptId = null, identity = "legacy-package"),
                    dependencyReceiptIds = listOf(checkNotNull(dependency.ref.receiptId)),
                )
            reopen(parent)
            context(parent.ref)
            select("Sarga Result Actions") { labels ->
                assertEquals(listOf("Open Related Input"), labels)
                labels.single()
            }
            page(null, listOf(dependency), null)
            present(window, parent)
            click(window, IntellijResultCommand.ACTIONS)
            await("legacy package inputs") { window.title() == "Inputs for legacy-package" }
            assertEquals(listOf(dependency.ref), displayed(window))
        }

    fun testResultActionWithoutAnExactCandidateNeverUsesANewCandidateThatAppearsAfterSelection() =
        withEvidenceWindow { window ->
            val action = IntellijContextualAction("results.inspect", "Inspect", emptyList(), null)
            reopen(receipt)
            context(receipt.ref, listOf(action))
            context(receipt.ref, listOf(action.copy(candidates = listOf(candidate(receipt.ref)))))
            select("Sarga Result Actions") { labels ->
                assertEquals(listOf("Inspect"), labels)
                labels.single()
            }
            present(window, receipt)
            assertEquals(
                "The saved result action changed. Open Results again.",
                clickMessage(window, IntellijResultCommand.ACTIONS),
            )
            assertEquals("Retained Package", window.title())
        }

    private fun row(
        id: String,
        owner: TargetRef = target,
    ): ArtefactView =
        ArtefactView(
            ArtefactRef(
                workspace.root.resolve("products/$id"),
                "unreal.game.archive",
                "sha256-$id",
                owner,
                null,
                null,
                id,
            ),
            mapOf("availability" to "current"),
            emptyList(),
            emptyList(),
            null,
            false,
            emptyList(),
        )

    private fun page(
        cursor: String?,
        rows: List<ArtefactView>,
        next: String?,
        revision: String = "results-r9",
        issues: List<IntellijProjectTargetDiagnostic> = emptyList(),
    ) {
        nativeReply("projectResults", IntellijProjectViewPage(rows, next, revision, issues)) {
            assertEquals(IntellijProjectViewQuery(workspace, cursor = cursor), decode<IntellijProjectViewQuery>(it))
        }
    }

    private fun reopen(
        view: ArtefactView,
        expected: ArtefactRef = view.ref,
    ) {
        nativeReply("artefact", view) { assertEquals(expected, decode<ArtefactRef>(it)) }
    }

    private fun context(
        ref: ArtefactRef,
        actions: List<IntellijContextualAction> = emptyList(),
    ) {
        nativeReply("actionContext", IntellijActionContext(scope.copy(workspace = ref.target?.workspace), actions)) {
            val expected =
                IntellijActionSelection(
                    IntellijActionSubject(evidence = IntellijEvidenceSelection(result = ref)),
                    ref.target?.workspace,
                )
            assertEquals(expected, decode<IntellijActionSelection>(it))
        }
    }

    private fun scoped(
        query: ArtefactQuery,
        rows: List<ArtefactView>,
    ) {
        nativeReply("artefacts", Page(rows, null, "results-r9")) { assertEquals(query, decode<ArtefactQuery>(it)) }
    }

    private fun candidate(ref: ArtefactRef) =
        IntellijActionCandidate(
            "Retained result",
            ref.target,
            null,
            null,
            null,
            null,
            null,
            false,
            null,
            null,
            IntellijEvidenceChoice(ref, null, null, null, null, null, null, null, null, null),
            null,
            null,
        )

    private fun fails(action: suspend () -> Unit): String? =
        interact { runCatching { action() }.exceptionOrNull()?.message }

    private fun ToolWindow.title(): String? = contentManager.selectedContent?.displayName

    private fun present(
        window: ToolWindow,
        view: ArtefactView,
    ) {
        interact { results.present("Retained Package", listOf(view)) }
        assertEquals(listOf(view.ref), displayed(window))
    }

    private fun displayed(window: ToolWindow): List<ArtefactRef> {
        val content = checkNotNull(window.contentManager.selectedContent)
        val tree = checkNotNull(UIUtil.findComponentOfType(content.component, Tree::class.java))
        val root = tree.model.root as DefaultMutableTreeNode
        return root
            .depthFirstEnumeration()
            .toList()
            .mapNotNull { ((it as DefaultMutableTreeNode).userObject as? IntellijResultRow)?.artefact?.ref }
    }

    private fun button(
        window: ToolWindow,
        command: IntellijResultCommand,
    ): JButton =
        UIUtil
            .findComponentsOfType(checkNotNull(window.contentManager.selectedContent).component, JButton::class.java)
            .single { it.text == command.label }

    private fun click(
        window: ToolWindow,
        command: IntellijResultCommand,
    ) = button(window, command).doClick(0)

    private fun clickMessage(
        window: ToolWindow,
        command: IntellijResultCommand,
    ): String {
        val message = CompletableDeferred<String>()
        return withReview({ note ->
            message.complete(note)
            DialogWrapper.OK_EXIT_CODE
        }) {
            click(window, command)
            interact { withTimeout(12_000) { message.await() } }
        }
    }

    private fun await(
        label: String,
        predicate: () -> Boolean,
    ) {
        val result =
            interact(16_000) {
                runCatching {
                    withTimeout(12_000) {
                        while (!withContext(Dispatchers.EDT) { predicate() }) delay(20)
                    }
                }
            }
        assertTrue("Expected $label. ${result.exceptionOrNull()}", result.isSuccess)
    }

    private fun isOpen(path: Path): Boolean =
        FileEditorManager.getInstance(project).openFiles.any {
            it.path ==
                path.toString()
        }

    private fun awaitFile(path: Path) = await(path.toString()) { isOpen(path) }

    private fun withFiles(
        vararg names: String,
        block: (List<Path>) -> Unit,
    ) {
        val root = Files.createTempDirectory("sarga-result-views-").toRealPath()
        val files = names.map { name -> Files.writeString(root.resolve("$name.txt"), "Verified $name") }
        try {
            block(files)
        } finally {
            val manager = FileEditorManager.getInstance(project)
            manager.openFiles.filter { Path.of(it.path) in files }.forEach(manager::closeFile)
            files.forEach(Files::delete)
            Files.delete(root)
        }
    }
}
