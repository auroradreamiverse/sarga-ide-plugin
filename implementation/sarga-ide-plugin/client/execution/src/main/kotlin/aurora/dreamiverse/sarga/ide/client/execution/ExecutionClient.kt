package aurora.dreamiverse.sarga.ide.client.execution

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AuthoredRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildActionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRunRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ExecutionClientApi
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeCapture
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInsightsAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RuntimeInspectionPort
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

@Suppress("TooManyFunctions") // Implements the shared execution facade across service ports.
class ExecutionClient(
    private val buildService: BuildPort,
    private val runs: RunPort,
    private val launchFlow: GameLaunchFlow,
    private val debugging: DebugAttachFlow,
    private val inspectService: RuntimeInspectionPort,
) : ExecutionClientApi,
    RuntimeInsightsAccess by inspectService {
    override val buildCatalogue: BuildActionAccess get() = buildService
    override val runCatalogue: RunDestinationAccess get() = runs

    override fun validate(request: BuildRequest) = buildService.validate(request)
    override fun build(request: BuildRequest) = buildService.build(request)
    override fun destinations(target: TargetRef) = runs.destinations(target)

    override fun buildAndRun(request: BuildRunRequest) =
        if (request.debugGrant == null) launchFlow.buildAndRun(request) else debugging.runForAttach(request)

    override fun runAuthored(request: AuthoredRunRequest) = runs.runAuthored(request)

    override fun runExisting(request: LaunchRequest) = launchFlow.exact(request)

    override fun rerun(
        run: RunRef,
        grant: ActionGrant,
    ) = launchFlow.rerun(run, grant)

    override fun runStatus(run: RunRef) = runs.status(run)

    override fun debugSession(run: RunRef) = debugging.currentSession(run)

    override fun stop(run: RunRef) = runs.stop(run)
    override fun debugGame(request: BuildRunRequest, role: String) = debugging.start(request, role)

    override fun debugExisting(request: DebugLaunchRequest) = debugging.startExisting(request)

    override fun attach(request: DebugRequest) = debugging.attach(request)
    override fun observeDebug(session: DebugSessionRef) = debugging.observe(session)
    override fun debug(command: DebugCommand) = debugging.command(command)
    override fun detach(run: RunRef) = debugging.detach(run)
    override fun inspect(query: InspectionQuery) = inspectService.inspect(query)
    override fun capture(request: CaptureRequest) = inspectService.capture(request)
    override fun compareCaptures(before: RuntimeCapture, after: RuntimeCapture) = inspectService.compare(before, after)
    override fun openNative(run: RunRef, tool: String, grant: ActionGrant) = inspectService.openNative(run, tool, grant)
}
