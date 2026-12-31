package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession

class GameLaunchFlow(
    private val artefacts: ArtefactPort,
    private val build: BuildPort,
    private val run: RunPort,
) {
    /** Builds the reviewed target and launches its verified primary receipt. */
    fun buildAndRun(request: BuildRunRequest): Operation<RunSession> =
        ExecutionOperation("build-and-run") {
            val (built, destination) = buildSelection(request)
            runExact(built, destination)
        }

    /** Builds and reopens the exact archive before its configuration-stop debugger is started. */
    fun buildAndDebug(
        request: BuildRunRequest,
        start: (LaunchRequest) -> Operation<DebugSnapshot>,
    ): Operation<DebugSnapshot> =
        ExecutionOperation("debug-game") {
            approve(request.debugGrant, request.launch.target, "debug.launch")
            val launch = request.launch.copy(debug = false)
            approve(launch.grant, launch.target, "run")
            val (built, destination) =
                if (launch.build == null) {
                    buildSelection(request.copy(launch = launch))
                } else {
                    if (request.build.target != launch.target || request.build.variant != launch.variant) {
                        reject("execution.build-selection", "Choose the same target and variant.")
                    }
                    launch to null
                }
            debugExact(built, destination, start)
        }

    /** Opens the reviewed saved build and starts the debugger on that receipt. */
    fun debugExisting(
        request: DebugLaunchRequest,
        start: (DebugLaunchRequest) -> Operation<DebugSnapshot>,
    ): Operation<DebugSnapshot> =
        ExecutionOperation("debug-saved-build") {
            val launch = request.launch.copy(debug = false)
            approve(request.grant, launch.target, "debug.launch")
            approve(launch.grant, launch.target, "run")
            debugExact(launch, null) { reviewed -> start(request.copy(launch = reviewed)) }
        }

    private fun ExecutionOperation<DebugSnapshot>.debugExact(
        launch: LaunchRequest,
        destination: RunDestination?,
        start: (LaunchRequest) -> Operation<DebugSnapshot>,
    ) {
        val exact = launch.build ?: reject("run.build-required", "Select the exact built artefact before debugging.")
        val reopened = accept(artefacts.open(exact))
        val current = reopened.metadata["availability"].let { it == null || it == "current" }
        if (reopened.ref != exact || !current) {
            reject("execution.run-selection", "The provider did not reopen the exact current build receipt.")
        }
        val plan = review(launch)
        if (plan.destination.id != launch.destinationId || (destination != null && plan.destination != destination)) {
            reject("execution.destination-changed", "Review the updated destination before debugging.")
        }
        finishWith(startChild { start(launch.copy(debug = true)) })
    }

    private fun <T> ExecutionOperation<T>.buildSelection(
        request: BuildRunRequest,
    ): Pair<LaunchRequest, RunDestination> {
        val launch = request.launch
        val selection = request.build
        if (selection.target != launch.target || selection.variant != launch.variant || launch.build != null) {
            reject("execution.build-selection", "Choose a build and launch for the same target and variant.")
        }
        if (selection.destinationId != null && selection.destinationId != launch.destinationId) {
            reject("execution.build-destination", "Choose the same destination for the build and launch.")
        }
        approve(launch.grant, launch.target, "run")
        val preview = review(launch)
        val output = await(startChild { build.build(selection) })
        evidence(
            "build-output",
            if (output.reused) OperationPhase.REUSED else OperationPhase.COMPLETED,
            output.produced,
            output.diagnostics,
        )
        val exact = output.primary ?: reject("execution.build-output", "The build reported no primary launch artefact.")
        return launch.copy(build = exact) to preview.destination
    }

    /** Launches an existing artefact after verifying the approved selection. */
    fun exact(request: LaunchRequest): Operation<RunSession> =
        ExecutionOperation("run-existing") {
            runExact(request)
        }

    /** Requests fresh approval for the original build and destination. */
    fun rerun(
        ref: RunRef,
        grant: ActionGrant,
    ): Operation<RunSession> =
        ExecutionOperation("rerun") {
            val saved = accept(run.resumeInputs(ref))
            if (saved.build != ref.build || saved.destinationId != ref.destinationId ||
                saved.target != ref.build.target
            ) {
                reject("execution.run-selection", "Select the original build and destination from the recorded run.")
            }
            runExact(saved.copy(grant = grant, restartOf = ref.takeIf { it.nativeRunId != null }))
        }

    private fun ExecutionOperation<RunSession>.runExact(
        request: LaunchRequest,
        expected: RunDestination? = null,
    ) {
        approve(request.grant, request.target, "run")
        val selected = request.build ?: reject("run.build-required", "Select the exact built artefact before launch.")
        val opened = accept(artefacts.open(selected))
        if (opened.ref != selected) {
            reject("execution.run-selection", "The provider reopened a different build receipt.")
        }
        val plan = review(request)
        if (expected != null && plan.destination != expected) {
            reject("execution.destination-changed", "Review the updated destination before running the build.")
        }
        finishWith(startChild { run.launch(plan, request.grant) })
    }

    private fun <T> ExecutionOperation<T>.review(request: LaunchRequest): LaunchPlan {
        val plan = accept(run.resolve(request))
        val errors = plan.prerequisites.filter { it.severity.equals("error", ignoreCase = true) }
        if (errors.isNotEmpty()) reject(errors)
        return plan
    }
}
