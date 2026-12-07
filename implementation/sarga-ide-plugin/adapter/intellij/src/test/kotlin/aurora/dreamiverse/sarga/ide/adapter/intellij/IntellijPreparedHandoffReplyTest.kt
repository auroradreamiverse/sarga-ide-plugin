package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.google.gson.JsonElement
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import java.net.URI
import java.nio.file.Path

internal class IntellijPreparedHandoffReplyTest : IntellijNativeReplyTestCase() {
    private val preparation get() = IntellijActionPreparation(requests)
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":game", "client", "sdk", "before", SourceDialect.KOTLIN)
    private val ready = target.copy(workspace = workspace.copy(revision = 10), graphFingerprint = "prepared")
    private val source = SourceSpan(workspace.root.resolve("game/src/Course.sarga"), 7, Range(26, 34), "source-r7")
    private val scope = IntellijActionScope(workspace, source.uri, source, target.module, target)
    private val selection =
        IntellijActionSelection(
            IntellijActionSubject(source = IntellijSourceSelection(source.uri, 7, source.range)),
            workspace,
        )
    private val original = candidate(target, "Course", needsPreparation = true)
    private val action = IntellijContextualAction("game.run", "Run Game", listOf(original), null)
    private val invocation = IntellijContextualInvocation(scope, action, original)
    private val refreshed = candidate(ready, "Course desktop")
    private val refreshedScope = scope.copy(workspace = ready.workspace, preferredTarget = ready)
    private val refreshedAction = action.copy(candidates = listOf(refreshed))
    private val updated = IntellijActionContext(refreshedScope, listOf(refreshedAction))

    fun testPreparedActionKeepsTheOriginalSourceAndRebindsOnlyThePreparedTarget() {
        respond()
        val actual = approved { interact { preparation.prepare(selection, invocation) { true } } }
        assertEquals(IntellijContextualInvocation(refreshedScope, refreshedAction, refreshed), actual)
    }

    fun testPreparedActionSelectsOnlyCurrentChoicesForTheRefreshedTarget() {
        val foreign = candidate(ready.copy(module = ":tools"), "Tools")
        val pending = candidate(ready, "Still needs preparation", needsPreparation = true)
        val tablet = candidate(ready, "Course tablet")
        val offered = action.copy(candidates = listOf(foreign, pending, refreshed, tablet))
        respond(context = updated.copy(actions = listOf(offered)))
        select("Review Run Game") { options ->
            assertEquals(listOf(refreshed.menuLabel(), tablet.menuLabel()), options)
            tablet.menuLabel()
        }
        val actual = approved { interact { preparation.prepare(selection, invocation) { true } } }
        assertEquals(IntellijContextualInvocation(refreshedScope, offered, tablet), actual)
    }

    fun testCancellingThePreparedChoiceLeavesNoInvocationToDispatch() {
        val candidates = listOf(refreshed, candidate(ready, "Course tablet"))
        respond(context = updated.copy(actions = listOf(action.copy(candidates = candidates))))
        select("Review Run Game", DialogWrapper.CANCEL_EXIT_CODE) { options ->
            assertEquals(candidates.map(IntellijActionCandidate::menuLabel), options)
            options.last()
        }
        assertNull(approved { interact { preparation.prepare(selection, invocation) { true } } })
    }

    fun testRefreshedActionCannotDispatchIfTheSourceChangesWhileThePickerIsOpen() {
        var current = true
        respond(
            context =
                updated.copy(
                    actions = listOf(action.copy(candidates = listOf(refreshed, candidate(ready, "Course tablet")))),
                ),
        )
        select("Review Run Game") { options ->
            current = false
            options.last()
        }
        assertEquals("The Sarga selection changed. Open the menu again.", failure { current })
    }

    fun testRefreshRejectsEachChangeToThePreparedTargetIdentity() {
        val altered =
            listOf(
                ready.copy(workspace = ready.workspace.copy(id = "another-project")),
                ready.copy(workspace = ready.workspace.copy(root = URI("file:///different/"))),
                ready.copy(workspace = ready.workspace.copy(revision = 9)),
                ready.copy(module = ":tools"),
                ready.copy(target = "server"),
            )
        for (replacement in altered) {
            respond(prepared = replacement)
            assertEquals(
                replacement.toString(),
                "Gradle preparation did not return the same Sarga target on a refreshed project revision.",
                failure(),
            )
        }
    }

    fun testRefreshCannotUseATargetFromARevisionOtherThanTheReturnedProject() {
        respond(projectRef = ready.copy(workspace = ready.workspace.copy(revision = 11)))
        assertEquals(
            "Gradle preparation did not return the same Sarga target on a refreshed project revision.",
            failure(),
        )
    }

    fun testRefreshCannotUseAnAbsentPreparedTargetEvenWithTheRightWorkspace() {
        respond(prepared = null)
        assertEquals("Gradle preparation did not return the selected Sarga target.", failure())
    }

    fun testProviderDiagnosticsStopPreparationAndPreserveTheirCodeAndOrder() {
        val issues =
            listOf(
                diagnostic("GRADLE_MODEL_MISSING", "The game model was removed."),
                diagnostic("SOURCE_REBOUND", "The source was assigned to a different target."),
            )
        respond(diagnostics = issues)
        assertEquals(issues.joinToString("\n", transform = Diagnostic::description), failure())
    }

    fun testRefreshRejectsUnreviewableContextChangesBeforeOfferingTheChooser() {
        val variations =
            listOf(
                null,
                updated.copy(actions = emptyList()),
                updated.copy(actions = listOf(refreshedAction, refreshedAction)),
                updated.copy(scope = refreshedScope.copy(workspace = workspace)),
                updated.copy(scope = refreshedScope.copy(source = source.copy(range = Range(46, 54)))),
            )
        for (context in variations) {
            respond(context = context)
            assertEquals("Open Sarga Actions again to review this target after Gradle preparation.", failure())
        }
        respond(reviewRequired = false)
        assertEquals("Open Sarga Actions again to review this target after Gradle preparation.", failure())
    }

    fun testRefreshRejectsWhenTheSourceChangesBeforeTheProviderReplyArrives() {
        var isCurrent = true
        respond(duringReply = { isCurrent = false })
        assertEquals("Open Sarga Actions again to review this target after Gradle preparation.", failure { isCurrent })
    }

    fun testRefreshedActionDiagnosticTakesPrecedenceOverItsChoices() {
        val issue = diagnostic("ACTION_UNAVAILABLE", "The prepared target has no native launcher.")
        respond(context = updated.copy(actions = listOf(refreshedAction.copy(diagnostic = issue))))
        assertEquals(issue.description(), failure())
    }

    fun testRefreshedTargetWithOnlyStaleOrUnpreparedChoicesCannotDispatch() {
        val foreign = candidate(target, "Original revision")
        val waiting = candidate(ready, "Preparation still needed", needsPreparation = true)
        respond(context = updated.copy(actions = listOf(refreshedAction.copy(candidates = listOf(foreign, waiting)))))
        assertEquals("The prepared Sarga target has no current choice for this action.", failure())
    }

    fun testSelectedRefreshedCandidateKeepsItsOwnPrerequisiteDiagnostic() {
        val blocked = diagnostic("TOOL_PROFILE_REQUIRED", "Install the reviewed tool profile.")
        respond(
            context =
                updated.copy(
                    actions = listOf(refreshedAction.copy(candidates = listOf(refreshed.copy(diagnostic = blocked)))),
                ),
        )
        assertEquals(blocked.description(), failure())
    }

    fun testUnpreparedInvocationCanPassThroughWithoutLookingUpAnyProvider() {
        val plain = invocation.copy(candidate = refreshed)
        val withoutCandidate = invocation.copy(candidate = null)
        for (offered in listOf(plain, withoutCandidate)) {
            withReview({ note -> error("Unexpected preparation review: $note") }) {
                assertSame(offered, interact { preparation.prepare(selection, offered) { true } })
            }
        }
    }

    fun testExplicitResolutionWithoutAStaleTargetShowsCurrentDependencies() {
        val resolve =
            invocation.copy(
                action = action.copy(id = RESOLVE_DEPENDENCIES_ACTION),
                candidate = original.copy(requiresGradlePreparation = false),
            )
        withReview({ note ->
            assertEquals("Gradle dependencies are current for :game · client.", note)
            Messages.OK
        }) {
            assertNull(interact { preparation.prepare(selection, resolve) { true } })
        }
    }

    fun testExplicitResolutionRefusesMissingTargetAndMissingPreparationIdentity() {
        val resolve = action.copy(id = RESOLVE_DEPENDENCIES_ACTION)
        val cases =
            listOf(
                invocation.copy(action = resolve, candidate = null) to
                    "Select the target that needs Gradle preparation.",
                invocation.copy(candidate = original.copy(target = null)) to
                    "Select the target that needs Gradle preparation.",
                invocation.copy(candidate = original.copy(preparationFingerprint = null)) to
                    "Select a current Gradle preparation choice.",
            )
        for ((offered, expected) in cases) {
            assertEquals(
                expected,
                interact {
                    runCatching { preparation.prepare(selection, offered) { true } }.exceptionOrNull()?.message
                },
            )
        }
    }

    fun testPreparationChecksTheSelectionBothBeforeAndAfterUserApproval() {
        assertEquals(
            "The Sarga selection changed. Open the menu again.",
            withReview({ note -> error("Unexpected preparation review: $note") }) {
                interact {
                    runCatching {
                        preparation.prepare(
                            selection,
                            invocation,
                        ) { false }
                    }.exceptionOrNull()?.message
                }
            },
        )
        var current = true
        assertEquals(
            "The Sarga selection changed. Open the menu again.",
            withReview({
                current = false
                Messages.YES
            }) {
                interact {
                    runCatching {
                        preparation.prepare(
                            selection,
                            invocation,
                        ) { current }
                    }.exceptionOrNull()?.message
                }
            },
        )
        withReview({ Messages.NO }) {
            assertNull(interact { preparation.prepare(selection, invocation) { true } })
        }
    }

    fun testExplicitDependencyResolutionCompletesWithoutOpeningAnUnrelatedFollowingAction() {
        val resolve = action.copy(id = RESOLVE_DEPENDENCIES_ACTION)
        val offered = invocation.copy(action = resolve, scope = scope.copy(source = null))
        respond(context = null, actionId = resolve.id, authored = null)
        val messages = mutableListOf<String>()
        val result =
            withReview({ note ->
                messages += note
                if (note.startsWith("Resolve Gradle dependencies?")) Messages.YES else Messages.OK
            }) { interact { preparation.prepare(selection, offered) { true } } }
        assertNull(result)
        assertEquals(
            listOf(
                "Resolve Gradle dependencies?\n/course\n:game · client",
                "Resolved Gradle dependencies for :game · client.",
            ),
            messages,
        )
    }

    private fun respond(
        prepared: TargetRef? = ready,
        projectRef: TargetRef = prepared ?: ready,
        context: IntellijActionContext? = updated,
        diagnostics: List<Diagnostic> = emptyList(),
        reviewRequired: Boolean = true,
        actionId: String = action.id,
        authored: SourceSpan? = source,
        duringReply: () -> Unit = {},
    ) {
        val project =
            ProjectSnapshot(
                projectRef.workspace,
                SourceDialect.KOTLIN,
                listOf(model(projectRef)),
                projectRef,
                emptyList(),
            )
        val payload =
            mapOf(
                "project" to project,
                "target" to prepared?.let(::model),
                "context" to context,
                "diagnostics" to diagnostics,
                "reviewRequired" to reviewRequired,
            )
        nativeReply("prepareAction", payload) { request ->
            val reviewed = decode<WorkflowInput<Confirmed<JsonElement>>>(request)
            val reviewedSelection = reviewed.input.selection.asJsonObject
            assertEquals(selection, decode<IntellijActionSelection>(reviewedSelection.get("context")))
            assertEquals(actionId, reviewedSelection.get("actionId").asString)
            assertEquals(original, decode<IntellijActionCandidate>(reviewedSelection.get("candidate")))
            assertEquals(authored, reviewedSelection.get("source")?.let { decode<SourceSpan>(it) })
            assertEquals("gradle.import", reviewed.input.grant.action)
            assertEquals("prepare-client", reviewed.input.grant.selectionFingerprint)
            assertEquals(workspace, reviewed.input.grant.workspace)
            duringReply()
        }
    }

    private fun <T> approved(action: () -> T) =
        withReview({ prompt ->
            assertTrue(prompt.startsWith("Prepare Gradle for Run Game?"))
            assertTrue(prompt.contains(Path.of(workspace.root).toString()))
            assertTrue(prompt.contains("${source.uri} · 26–34"))
            Messages.YES
        }, action)

    private fun failure(stillCurrent: () -> Boolean = { true }): String? =
        approved {
            interact {
                runCatching {
                    preparation.prepare(
                        selection,
                        invocation,
                        stillCurrent,
                    )
                }.exceptionOrNull()?.message
            }
        }

    private fun model(ref: TargetRef) =
        TargetModel(
            ref,
            emptyList(),
            emptyList(),
            emptyList(),
            emptyList(),
            CapabilitySet(emptySet(), emptyMap(), "prepared"),
        )

    private fun diagnostic(
        code: String,
        message: String,
    ) = Diagnostic(code, "error", message, source, null, null)

    private fun candidate(
        owner: TargetRef,
        label: String,
        needsPreparation: Boolean = false,
    ) = IntellijActionCandidate(
        label,
        owner,
        null,
        null,
        ":play",
        null,
        "client",
        needsPreparation,
        if (needsPreparation) "prepare-client" else null,
        null,
        null,
        null,
        source,
    )
}
