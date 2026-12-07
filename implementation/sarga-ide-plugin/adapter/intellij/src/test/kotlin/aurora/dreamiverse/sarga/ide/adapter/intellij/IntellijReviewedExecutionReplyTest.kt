package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.NativeBuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture

internal class IntellijReviewedExecutionReplyTest : IntellijNativeReplyTestCase() {
    private val controls by lazy { IntellijRunDebugViews(project) }
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val owner = TargetRef(workspace, ":course", "course", "sdk", "graph-r9", SourceDialect.KOTLIN)
    private val desktop =
        RunDestination(
            "desktop-packaged",
            "macos",
            "desktop",
            "15.0",
            "arm64",
            CapabilitySet(emptySet(), emptyMap(), "registered"),
            listOf("unreal.game.archive"),
        )
    private val tablet = desktop.copy(id = "tablet-emulator", platform = "android", kind = "emulator")
    private val action =
        BuildAction(
            "package-course",
            "development",
            listOf("client"),
            "macos",
            "arm64",
            "local",
            "unreal",
            "inputs-r9",
            listOf("package"),
            emptyList(),
            "native-r9",
            NativeBuildAction("unreal", "5.8.4", "client", "tool-r9", listOf(":course-play"), emptyList()),
        )
    private val output =
        ArtefactRef(
            workspace.root.resolve("products/Course.app"),
            "unreal.game.archive",
            "course-package",
            owner,
            null,
            null,
            "course-package-r9",
        )
    private val base =
        IntellijActionCandidate(
            "Build Course",
            owner,
            action,
            desktop,
            null,
            null,
            "client",
            false,
            null,
            null,
            null,
            null,
            null,
        )
    private val plain = IntellijActionScope(workspace, null, null, owner.module, owner)
    private val invalid =
        Diagnostic("BUILD_CONTEXT_CHANGED", "error", "Review the current source action.", null, null, null)
    private val retry = "The authored entry or SDK action changed. Review the current Sarga action again."

    fun testApprovedSourceBuildRechecksTheExactEditorContextAndUsesTheReviewedDestination() =
        withSource { file, span ->
            val route = route(base)
            context(file, span, IntellijActionContext(plain.copy(source = span), listOf(route)))
            nativeExchange("build") { payload ->
                val request = decode<WorkflowInput<BuildRequest>>(payload).input
                assertEquals(owner, request.target)
                assertEquals(action, request.declaredAction)
                assertEquals(desktop.id, request.destinationId)
                assertEquals("client", request.role)
                assertEquals(request.approvalFingerprint, request.grant.selectionFingerprint)
                CompletableFuture.completedFuture(
                    reply(BuildOutput(request, output, listOf(output), false, emptyList())),
                )
            }
            val consoles = mutableListOf<RunContentDescriptor>()
            captureRunConsoles { consoles += it }
            assertNull(sourceBuild(file, span))
            assertEquals("Build course", consoles.single().displayName)
        }

    fun testApprovedSourceBuildCannotUseAChangedDiagnosticRouteCandidateOrSource() =
        withSource { file, span ->
            val action = route(base)
            val authored = plain.copy(source = span)
            val routes =
                listOf(
                    authored to emptyList(),
                    authored to listOf(action, action),
                    authored to listOf(action.copy(id = "build.target")),
                    authored to listOf(action.copy(diagnostic = invalid)),
                    authored to listOf(action.copy(candidates = emptyList())),
                    authored to listOf(action.copy(candidates = listOf(base.copy(diagnostic = invalid)))),
                    authored to listOf(action.copy(candidates = listOf(base.copy(role = "server")))),
                    authored to
                        listOf(action.copy(candidates = listOf(base.copy(target = owner.copy(target = "server"))))),
                    authored to listOf(action.copy(candidates = listOf(base.copy(destination = tablet)))),
                    authored to
                        listOf(
                            action.copy(
                                candidates =
                                    listOf(
                                        base.copy(buildAction = this.action.copy(inputRevision = "inputs-r10")),
                                    ),
                            ),
                        ),
                    authored.copy(source = null) to listOf(action),
                    authored.copy(source = span.copy(contentDigest = "other-document")) to listOf(action),
                    authored.copy(source = span.copy(range = Range(1, 1))) to listOf(action),
                )
            for ((scope, actions) in routes) {
                context(file, span, IntellijActionContext(scope, actions))
                assertEquals(actions.toString(), retry, sourceBuild(file, span))
            }
        }

    fun testSourceBuildRejectsAnUnboundActionBeforeLookingUpAnUnrelatedWorkspace() =
        withSource { _, span ->
            val source = plain.copy(source = span)
            val missing = IntellijActionAnchor(null, null, workspace)
            val problem =
                withReview({ Messages.YES }) {
                    failure(IntellijExecutionAction.BUILD_OWNER, base, source, missing)
                }
            assertEquals(retry, problem)
        }

    fun testNativeDestinationOffersTheSdkOrderAndPersistsTheChosenTargetOnly() {
        val candidate = base.copy(entryId = ":course-play", destination = tablet)
        val unsupported = desktop.copy(id = "unavailable", prerequisites = listOf(invalid))
        nativeRead("destinationOptions", listOf(unsupported, desktop, tablet)) { payload ->
            val query = decode<RunDestinationQuery>(payload)
            assertEquals(owner, query.target)
            assertEquals(":course-play", query.entry)
            assertEquals("client", query.role)
            assertNull(query.build)
        }
        select("Sarga Run Destination") { entries ->
            assertTrue(entries.first().startsWith("tablet-emulator · android"))
            assertTrue(entries.any { it.contains(invalid.message) })
            entries.first()
        }
        withReview({ note ->
            assertEquals("Selected tablet-emulator for :course · course.", note)
            Messages.OK
        }) {
            interact { controls.contextual(IntellijExecutionAction.DESTINATION, plain, candidate, anchor()) }
        }
        assertEquals(tablet.id, controls.configuredDestination(owner))
        assertEquals("", controls.configuredDestination(owner.copy(target = "server")))
        assertEquals("", controls.configuredDestination(owner.copy(module = ":other")))
        assertEquals(tablet.id, controls.configuredDestination(owner.copy(graphFingerprint = "graph-r10")))
        nativeRead("destinationOptions", listOf(desktop, tablet))
        select("Sarga Run Destination", DialogWrapper.CANCEL_EXIT_CODE) { labels -> labels.first() }
        interact { controls.contextual(IntellijExecutionAction.DESTINATION, plain, candidate, anchor()) }
        assertEquals(tablet.id, controls.configuredDestination(owner))
    }

    fun testBlockedSelectedDestinationDoesNotReplaceTheSavedDefault() {
        val blocked = tablet.copy(prerequisites = listOf(invalid))
        val prior = controls.configuredDestination(owner)
        nativeRead("destinationOptions", listOf(desktop, blocked))
        select("Sarga Run Destination") { labels -> labels.single { it.startsWith(blocked.id) } }
        assertEquals(invalid.message, failure(IntellijExecutionAction.DESTINATION, base))
        assertEquals(prior, controls.configuredDestination(owner))
    }

    fun testRoleControlsRejectForeignAndUnresolvedRunsBeforeContactingSarga() {
        val other =
            RunRef("client-run", output.copy(target = owner.copy(target = "other")), desktop.id, "client", "123")
        for (command in listOf(
            IntellijExecutionAction.ATTACH,
            IntellijExecutionAction.DETACH,
            IntellijExecutionAction.STOP,
            IntellijExecutionAction.RESTART,
        )) {
            assertEquals("Select the exact Sarga run and role for this action.", failure(command, base))
            assertEquals(
                "The selected run belongs to a different Sarga target.",
                failure(command, base.copy(workflow = workflow(other))),
            )
            assertEquals("Select the target that owns this Sarga action.", failure(command, base.copy(target = null)))
            assertEquals(invalid.description(), failure(command, base.copy(diagnostic = invalid)))
            assertEquals(
                "Prepare the selected Sarga target before continuing.",
                failure(command, base.copy(requiresGradlePreparation = true)),
            )
        }
    }

    private fun sourceBuild(
        file: VirtualFile,
        span: SourceSpan,
    ): String? =
        withReview({ note ->
            assertTrue(note.contains("Destination · ${desktop.id}") && note.contains("Role · client"))
            Messages.YES
        }) { failure(IntellijExecutionAction.BUILD_OWNER, base, plain.copy(source = span), anchor(file)) }

    private fun context(
        file: VirtualFile,
        source: SourceSpan,
        result: IntellijActionContext,
    ) {
        nativeReply("actionContext", result) { payload ->
            assertEquals(
                IntellijActionSelection(IntellijActionSubject(resource = source.uri), workspace),
                decode<IntellijActionSelection>(payload),
            )
            assertEquals(source.uri, file.toNioPath().toUri())
        }
    }

    private fun route(candidate: IntellijActionCandidate) =
        IntellijContextualAction("build.owning-target", "Build Owning Target", listOf(candidate), null)

    private fun anchor(file: VirtualFile? = null) = IntellijActionAnchor(file, null, workspace)

    private fun failure(
        action: IntellijExecutionAction,
        selected: IntellijActionCandidate,
        scope: IntellijActionScope = plain,
        anchor: IntellijActionAnchor = anchor(),
    ): String? =
        interact {
            runCatching { controls.contextual(action, scope, selected, anchor) }.exceptionOrNull()?.message
        }

    private fun workflow(run: RunRef): IntellijWorkflowChoice =
        IntellijWorkflowChoice(
            null,
            null,
            null,
            null,
            null,
            null,
            run,
            null,
            null,
            null,
            emptyList(),
            emptyList(),
            null,
            null,
            null,
            null,
        )

    private fun withSource(exercise: (VirtualFile, SourceSpan) -> Unit) {
        val original =
            environmentPath(
                "SARGA_INTELLIJ_COURSE_PROJECT",
            ).resolve(Path.of("src", "main", "sarga", "example", "Course.sarga"))
        val directory = Files.createTempDirectory("sarga-reviewed-source-").toRealPath()
        val path = Files.copy(original, directory.resolve("Course.sarga"))
        val text = Files.readString(path)
        val span = SourceSpan(path.toUri(), 1, Range(0, text.length), runSourceDigest(text))
        try {
            exercise(checkNotNull(VfsUtil.findFile(path, true)), span)
        } finally {
            Files.delete(path)
            Files.delete(directory)
        }
    }
}
