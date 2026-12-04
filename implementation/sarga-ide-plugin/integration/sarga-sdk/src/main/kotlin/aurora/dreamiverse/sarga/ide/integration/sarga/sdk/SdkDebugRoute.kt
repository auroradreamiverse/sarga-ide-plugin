package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionAdoption
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkDebugAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef

/** Selects the SDK connection for a debugger launch or the exact run being controlled. */
internal class SdkDebugRoute(
    private val sessions: SdkBindings,
) : SdkDebugAccess {
    override fun checkManagedAttach(
        target: TargetRef,
        destinationId: String,
    ): Result<Unit> =
        when (val opened = sessions.open(target)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.debugger.checkManagedAttach(target, destinationId)
        }

    override fun launch(request: DebugLaunchRequest): Operation<DebugSnapshot> =
        when (val opened = sessions.open(request.launch.target)) {
            is Result.Failure -> SdkOperation("debug.launch") { opened }
            is Result.Success -> opened.value.debugger.launch(request)
        }

    override fun adopt(request: DebugSessionAdoption): Operation<DebugSnapshot> =
        when (val opened = owner(request.snapshot.run)) {
            is Result.Failure -> SdkOperation("debug.adopt") { opened }
            is Result.Success -> opened.value.debugger.adopt(request)
        }

    override fun attach(request: DebugRequest): Operation<DebugSnapshot> =
        when (val opened = owner(request.run)) {
            is Result.Failure -> SdkOperation("debug.attach") { opened }
            is Result.Success -> opened.value.debugger.attach(request)
        }

    override fun command(command: DebugCommand): Result<DebugSnapshot> =
        when (val opened = owner(command.run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.debugger.command(command)
        }

    override fun observe(session: DebugSessionRef): Operation<DebugSnapshot> =
        when (val opened = owner(session.run)) {
            is Result.Failure -> SdkOperation("debug.observe") { opened }
            is Result.Success -> opened.value.debugger.observe(session)
        }

    override fun detach(run: RunRef): Result<Unit> =
        when (val opened = owner(run)) {
            is Result.Failure -> opened
            is Result.Success -> opened.value.debugger.detach(run)
        }

    private fun owner(run: RunRef): Result<SdkConnection> =
        run.build.target?.let(sessions::open)
            ?: sdkFailure("sdk.run-unknown", "Choose a run with a bound Sarga target.")
}
