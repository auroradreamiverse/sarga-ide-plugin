package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef

internal class DebugSessions {
    private val sessions = mutableMapOf<RunRef, DebugAttachment>()

    @Synchronized
    fun begin(request: DebugRequest): Result<DebugAttachment> {
        if (request.run in sessions) return debugFailure("debug.already-attached", "The selected run already has a debugger request.")
        val attachment = DebugAttachment(request)
        sessions[request.run] = attachment
        return Result.success(attachment)
    }

    @Synchronized
    fun accept(attachment: DebugAttachment, snapshot: DebugSnapshot): Result<Unit> {
        val run = attachment.request.run
        if (sessions[run] !== attachment) return missing()
        val previous = attachment.snapshot
        val world = attachment.request.world
        if (snapshot.run != run || snapshot.sessionId.isBlank() || snapshot.mode.isBlank() || snapshot.revision < 0 ||
            snapshot.world?.isBlank() == true || (world != null && snapshot.world != world) ||
            (previous != null && (snapshot.sessionId != previous.sessionId || snapshot.world != previous.world ||
                snapshot.revision < previous.revision)) ||
            snapshot.frames.any { it.frameId.isBlank() || it.threadId.isBlank() } ||
            snapshot.frames.distinctBy { it.frameId }.size != snapshot.frames.size ||
            snapshot.events.any { it.run != run }) {
            return debugFailure("debug.snapshot-mismatch", "The SDK returned debugger data for a different session, scope or revision.")
        }
        attachment.snapshot = snapshot
        return Result.success(Unit)
    }

    @Synchronized
    fun validate(command: DebugCommand): Result<DebugAttachment> {
        val attachment = sessions[command.run] ?: return missing()
        val session = attachment.snapshot ?: return missing()
        if (command.sessionId != session.sessionId ||
            (command.scopeRevision != null && command.scopeRevision != session.revision) ||
            (command.frameId != null && (command.scopeRevision == null || session.frames.none { it.frameId == command.frameId }))) {
            return debugFailure("debug.stale-scope", "Choose the current debugger session and frame revision.")
        }
        if (command.action.isBlank() || command.expression?.isBlank() == true) {
            return debugFailure("debug.command", "Select a debugger action and provide its required input.")
        }
        val point = command.breakpoint
        if (point != null && (!validLocation(point.location) || point.hitCount?.let { it <= 0 } == true)) {
            return debugFailure("debug.breakpoint", "Choose a valid source location and positive breakpoint hit count.")
        }
        if (command.action !in session.capabilities.available || command.action in session.capabilities.unavailable) {
            val diagnostic = session.capabilities.unavailable[command.action]
            return diagnostic?.let { Result.Failure(listOf(it)) }
                ?: debugFailure("debug.unsupported", "The selected debugger cannot perform ${command.action}.")
        }
        return Result.success(attachment)
    }

    @Synchronized
    fun active(run: RunRef): Result<DebugAttachment> =
        sessions[run]?.takeIf { it.snapshot != null }?.let { Result.success(it) } ?: missing()

    @Synchronized
    fun remove(attachment: DebugAttachment) {
        sessions.remove(attachment.request.run, attachment)
    }

    private fun missing(): Result.Failure =
        debugFailure("debug.not-attached", "Attach to the exact run before using debugger controls.")

}

internal class DebugAttachment(val request: DebugRequest) {
    var snapshot: DebugSnapshot? = null
}

internal fun debugFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
