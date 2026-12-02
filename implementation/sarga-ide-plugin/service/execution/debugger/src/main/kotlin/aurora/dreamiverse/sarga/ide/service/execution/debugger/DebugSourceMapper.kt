package aurora.dreamiverse.sarga.ide.service.execution.debugger

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan

internal class DebugSourceMapper {
    fun project(snapshot: DebugSnapshot): DebugSnapshot = snapshot.copy(
        frames = snapshot.frames.map { project(it, snapshot.run) },
        bindings = snapshot.bindings.map { projectBinding(it, snapshot.run) },
    )

    fun project(frame: DebugFrame, run: RunRef): DebugFrame {
        val native = frame.native
        val authored = frame.authored
        if (native == null && frame.mapping == null && (authored == null || validLocation(authored))) return frame
        if (verified(frame.mapping, native, authored, run)) return frame
        return frame.copy(native = native?.takeIf(::validLocation), authored = null, mapping = null)
    }

    fun projectBinding(binding: BreakpointBinding, run: RunRef): BreakpointBinding {
        val native = binding.native
        if (binding.mapping == null && (native == null || native == binding.spec.location && validLocation(native))) {
            return binding
        }
        if (verified(binding.mapping, native, binding.spec.location, run)) return binding
        return binding.copy(
            state = "pending",
            mapping = null,
            diagnostic = binding.diagnostic ?: Diagnostic(
                "debug.mapping-unverified", "warning", "The native breakpoint has no verified mapping for this build.",
                binding.spec.location, native, null,
            ),
        )
    }

    private fun verified(evidence: DebugSourceMapping?, native: SourceSpan?, authored: SourceSpan?, run: RunRef): Boolean =
        evidence != null && evidence.buildIdentity == run.build.identity && evidence.native == native &&
            evidence.authored == authored && validLocation(evidence.native) && validLocation(evidence.authored)
}

internal fun validLocation(location: SourceSpan): Boolean =
    location.uri.isAbsolute && location.revision?.let { it >= 0 } != false
