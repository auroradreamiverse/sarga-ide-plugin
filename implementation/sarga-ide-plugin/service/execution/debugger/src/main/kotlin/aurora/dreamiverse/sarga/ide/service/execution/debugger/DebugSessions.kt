package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugCommand
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugLaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSessionRef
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
    fun beginLaunch(
        request: DebugLaunchRequest,
        snapshot: DebugSnapshot,
    ): Result<DebugAttachment> {
        val launch = request.launch
        val run = snapshot.run
        val entry = launch.entry == null || run.entryId == launch.entry
        val selected = run.build == launch.build && run.destinationId == launch.destinationId && entry
        val role = launch.roles.isEmpty() || run.role in launch.roles
        val stopped = snapshot.mode == "paused" && snapshot.stoppedThreadId != null
        if (!selected || !role || !stopped) {
            return debugFailure("debug.launch-mismatch", "The SDK stopped a different launch or did not return a stop.")
        }
        val attachment = DebugRequest(run, snapshot.world, run.build.identity, request.grant)
        return when (val begun = begin(attachment)) {
            is Result.Failure -> {
                begun
            }

            is Result.Success -> {
                when (val accepted = accept(begun.value, snapshot)) {
                    is Result.Failure -> accepted.also { remove(begun.value) }
                    is Result.Success -> begun
                }
            }
        }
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
            snapshot.threads.any { it.id.isBlank() || it.name.isBlank() } ||
            snapshot.threads.distinctBy { it.id }.size != snapshot.threads.size ||
            snapshot.stoppedThreadId?.let { it.isBlank() || !snapshot.hasThread(it) } == true ||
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
            (command.frameId != null && (command.scopeRevision == null || session.frames.none {
                it.frameId == command.frameId && (command.threadId == null || it.threadId == command.threadId)
            })) ||
            command.threadId?.let { it.isBlank() || !session.hasThread(it) } == true) {
            return debugFailure("debug.stale-scope", "Choose the current debugger session and frame revision.")
        }
        if (command.action.isBlank() || command.expression?.isBlank() == true) {
            return debugFailure("debug.command", "Select a debugger action and provide its required input.")
        }
        val point = command.breakpoint
        if (point != null && (!validLocation(point.location) || point.hitCount?.let { it <= 0 } == true)) {
            return debugFailure("debug.breakpoint", "Choose a valid source location and positive breakpoint hit count.")
        }
        val update = command.breakpointUpdate
        if (update != null && (point != null || !update.source.isAbsolute || update.sourceFingerprint.isBlank() ||
                update.breakpoints.any { it.location.uri != update.source || !validLocation(it.location) ||
                    it.hitCount?.let { count -> count <= 0 } == true })) {
            return debugFailure("debug.breakpoint", "Choose one saved source revision and valid replacement breakpoints.")
        }
        if (command.action !in session.capabilities.available || command.action in session.capabilities.unavailable) {
            val diagnostic = session.capabilities.unavailable[command.action]
            return diagnostic?.let { Result.Failure(listOf(it)) }
                ?: debugFailure("debug.unsupported", "The selected debugger cannot perform ${command.action}.")
        }
        return Result.success(attachment)
    }

    @Synchronized
    fun observation(ref: DebugSessionRef): Result<DebugAttachment> {
        val attachment = sessions[ref.run] ?: return missing()
        val snapshot = attachment.snapshot ?: return missing()
        if (snapshot.sessionId != ref.sessionId) return missing()
        if ("debug.observe" !in snapshot.capabilities.available || "debug.observe" in snapshot.capabilities.unavailable) {
            val reason = snapshot.capabilities.unavailable["debug.observe"]
            return if (reason != null) Result.Failure(listOf(reason)) else
                debugFailure("debug.unsupported", "The selected SDK debugger does not stream runtime events.")
        }
        return Result.success(attachment)
    }

    @Synchronized
    fun observe(attachment: DebugAttachment, incoming: DebugSnapshot): Result<DebugSnapshot?> {
        val current = attachment.snapshot ?: return missing()
        val sameSession =
            sessions[incoming.run] === attachment && incoming.sessionId == current.sessionId &&
                incoming.world == current.world
        val oldStop =
            incoming.revision in 0 until current.revision ||
                (incoming.revision == current.revision && current.mode == "running" && incoming.stoppedThreadId != null)
        if (sameSession && oldStop) return Result.success(null)
        return when (val accepted = accept(attachment, incoming)) {
            is Result.Failure -> accepted
            is Result.Success -> Result.success(incoming)
        }
    }

    @Synchronized
    fun active(run: RunRef): Result<DebugAttachment> =
        sessions[run]?.takeIf { it.snapshot != null }?.let { Result.success(it) } ?: missing()

    @Synchronized
    fun currentSession(run: RunRef): Result<DebugSessionRef> =
        sessions[run]?.snapshot?.let { Result.success(DebugSessionRef(it.run, it.sessionId)) } ?: missing()

    @Synchronized
    fun remove(attachment: DebugAttachment) {
        sessions.remove(attachment.request.run, attachment)
    }

    private fun missing(): Result.Failure =
        debugFailure("debug.not-attached", "Attach to the exact run before using debugger controls.")

}

private fun DebugSnapshot.hasThread(id: String): Boolean =
    threads.any { it.id == id } || frames.any { it.threadId == id }

internal class DebugAttachment(val request: DebugRequest) {
    var snapshot: DebugSnapshot? = null
}

internal fun debugFailure(code: String, message: String): Result.Failure =
    Result.Failure(listOf(Diagnostic(code, "error", message, null, null, null)))
