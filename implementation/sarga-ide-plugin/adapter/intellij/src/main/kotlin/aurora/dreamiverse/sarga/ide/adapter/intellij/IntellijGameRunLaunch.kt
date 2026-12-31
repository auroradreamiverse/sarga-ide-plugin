package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.util.concurrent.CompletableFuture

/** Connects the scoped Game Run editor to the existing SDK review and launch operations. */
internal class IntellijGameRunLaunch(
    private val project: Project,
    private val target: TargetRef,
    private val candidate: IntellijActionCandidate,
    private val execution: IntellijExecutionProgress,
    private val validate: suspend () -> Unit,
    private val stopRun: suspend (RunRef) -> Unit,
    private val detachRun: suspend (RunRef) -> Unit,
    private val record: (RunSession) -> Unit,
) {
    private val requests get() = project.service<IntellijRequests>()
    private val builds get() = IntellijBuildChoices(requests)
    private val selection get() = IntellijRunSelection(requests)

    suspend fun open(
        configured: String?,
        debug: (suspend (BuildRunRequest, (SargaProgress) -> Unit, IntellijDebuggerObserver) -> Unit)? = null,
        attach: suspend (RunRef, IntellijDebuggerObserver) -> Unit,
        gameplay: IntellijDebugEvidenceActions,
        adopt: suspend (DebugSessionAdoption, IntellijDebuggerObserver) -> Unit,
    ) {
        val saved = candidate.evidence?.ref
        if (saved != null) reopen(saved)
        val inputs = selection.launchInputs(saved, candidate.role, candidate.buildAction, candidate.entryId) ?: return
        val review =
            IntellijGameRunSelection(
                "${target.module} · ${target.target}",
                inputs,
                saved,
                configured,
                debug != null,
            )
        openGameRunView(project, review, GameActions(review, debug, attach, gameplay, adopt))
    }

    private inner class GameActions(
        private val subject: IntellijGameRunSelection,
        private val debug: (suspend (BuildRunRequest, (SargaProgress) -> Unit, IntellijDebuggerObserver) -> Unit)?,
        private val attachRun: suspend (RunRef, IntellijDebuggerObserver) -> Unit,
        override val gameplay: IntellijDebugEvidenceActions,
        private val adopt: suspend (DebugSessionAdoption, IntellijDebuggerObserver) -> Unit,
    ) : IntellijGameRunActions {
        override val attach: suspend (RunRef, IntellijDebuggerObserver) -> Unit = { run, report ->
            checkGameAttach(requests, run)
            attachRun(run, report)
        }

        override val detach: suspend (RunRef) -> Unit = detachRun

        override val debugSaved: GameDebugAction? =
            subject.saved?.let { saved ->
                {
                    destination,
                    _,
                    arguments,
                    observe,
                    report,
                    ->
                    debugSaved(saved, destination, arguments, observe, report)
                }
            }

        override val debugNew: GameDebugAction? =
            debug?.let { start ->
                { destination, build, arguments, observe, report ->
                    val prepared = IntellijPreparedEntry(target, checkNotNull(build), destination, subject.inputs)
                    selection.reviewEntry(prepared, arguments)?.let {
                        validate()
                        start(it, observe, report)
                    }
                }
            }

        private suspend fun debugSaved(
            ref: ArtefactRef,
            destination: RunDestination,
            arguments: List<String>,
            observe: (SargaProgress) -> Unit,
            report: IntellijDebuggerObserver,
        ) {
            reopen(ref)
            val launch =
                selection.launch(
                    target,
                    destination,
                    ref,
                    inputs = subject.inputs,
                    arguments = arguments,
                ) ?: return
            validate()
            val grant =
                requests.review(
                    target.workspace,
                    "debug.launch",
                    target.graphFingerprint,
                    "Debug the exact saved build?\n${ref.identity} · ${destination.id} · ${subject.inputs.role}",
                ) ?: return
            val stopped =
                execution.run<DebugSnapshot>(
                    "Debugging saved Sarga build",
                    target,
                    DebugLaunchRequest(launch, grant),
                    observe,
                    SargaWorkflowServer::launchSavedDebug,
                )
            adopt(DebugSessionAdoption(stopped, grant), report)
        }

        override suspend fun destinations(): List<RunDestination> =
            requests.read {
                it.destinationOptions(
                    RunDestinationQuery(
                        target,
                        subject.saved,
                        entry = subject.inputs.entry,
                        role = subject.inputs.role,
                    ),
                )
            }

        override suspend fun builds(destination: RunDestination): List<BuildAction> {
            if (subject.saved != null) return emptyList()
            return this@IntellijGameRunLaunch.builds.catalogue(target, destination).filter {
                val engine = candidate.buildAction?.native?.engine
                it.canLaunch(destination, subject.inputs, null) && (engine == null || it.native?.engine == engine)
            }
        }

        override suspend fun start(
            destination: RunDestination,
            build: BuildAction?,
            arguments: List<String>,
            observe: (SargaProgress) -> Unit,
        ): RunSession? {
            val ref = subject.saved
            return if (ref == null) {
                val prepared = IntellijPreparedEntry(target, checkNotNull(build), destination, subject.inputs)
                selection.reviewEntry(prepared, arguments)?.let {
                    validate()
                    execute("Run Game", it, observe, SargaWorkflowServer::buildAndRun)
                }
            } else {
                reopen(ref)
                selection.launch(target, destination, ref, inputs = subject.inputs, arguments = arguments)?.let {
                    validate()
                    execute("Run Saved Build", it, observe, SargaWorkflowServer::runExisting)
                }
            }
        }

        override suspend fun cancel(operation: String) {
            requests.requireTrust()
            requests.query<Unit>(mapOf("id" to operation), SargaWorkflowServer::cancelOperation)
        }

        override suspend fun stop(run: RunRef) = stopRun(run)

        override suspend fun rerun(
            run: RunRef,
            observe: (SargaProgress) -> Unit,
        ): RunSession? {
            val grant =
                requests.review(
                    target.workspace,
                    "run",
                    target.graphFingerprint,
                    "Rerun the recorded build?\n${run.build.identity}\n${run.destinationId}\n${run.role}",
                ) ?: return null
            return execute("Rerun", Confirmed(run, grant), observe, SargaWorkflowServer::rerun)
        }
    }

    private suspend fun reopen(ref: ArtefactRef) {
        val reopened = requests.query<ArtefactView>(ref, SargaWorkflowServer::artefact)
        check(reopened.isAvailable() && reopened.ref == ref && ref.matchesLaunch(target, candidate)) {
            "The saved receipt does not match the selected Sarga build, entry and role."
        }
    }

    private suspend fun execute(
        title: String,
        approved: Any,
        observe: (SargaProgress) -> Unit,
        send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
    ): RunSession =
        execution
            .run<RunSession>(title, target, approved, { event ->
                event.snapshot?.let { record(decode<RunSession>(it)) }
                observe(event)
            }, send)
            .also(record)
}

private suspend fun checkGameAttach(
    requests: IntellijRequests,
    run: RunRef,
) {
    val target = checkNotNull(run.build.target) { "Select the running Sarga role." }
    val subject = IntellijActionSubject(workflow = IntellijWorkflowSelection(run = run))
    val current = requests.actionContext(IntellijActionSelection(subject, target.workspace))
    val action = current.actions.singleOrNull { it.id == "run.attach" }
    val selected = action?.candidates?.singleOrNull { it.workflow?.run == run }
    val diagnostic = action?.diagnostic ?: selected?.diagnostic
    check(selected != null && diagnostic == null) {
        diagnostic?.description() ?: "Sarga did not admit attaching to this running role."
    }
}
