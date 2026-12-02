package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import org.eclipse.lsp4j.debug.Breakpoint
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SourceBreakpoint

/** Reconciles the editor's complete saved-source breakpoint selection with native bindings. */
internal class DapBreakpoints(private val files: DapSourceFiles) {
    fun apply(
        request: SetBreakpointsArguments,
        capabilities: Set<String>,
        replace: (BreakpointUpdate) -> List<BreakpointBinding>,
    ): Array<Breakpoint> {
        val selected = request.breakpoints ?: (request.lines ?: intArrayOf()).map { line ->
            SourceBreakpoint().apply { this.line = line }
        }.toTypedArray()
        val file = if ("breakpoints.replace" in capabilities && request.sourceModified != true) {
            files.breakpointSource(request.source)
        } else {
            null
        }
        val unavailable = when {
            "breakpoints.replace" !in capabilities -> "The selected SDK debugger cannot replace source breakpoints."
            request.sourceModified == true -> "Save the source and verify it against the current build before setting breakpoints."
            file == null -> "Choose a saved source file within this Sarga project."
            else -> null
        }
        if (unavailable != null || file == null) {
            return selected.map { fallback(it, request, unavailable) }.toTypedArray()
        }
        val proposed = selected.map { point -> select(file, point, capabilities) }
        val update = BreakpointUpdate(file.uri, file.fingerprint, proposed.mapNotNull { it.spec })
        val bindings = replace(update)
        return selected.zip(proposed).map { (point, selection) ->
            val binding = selection.spec?.let { spec -> bindings.singleOrNull { it.spec == spec } }
            val verified = binding?.state == "bound" && binding.native != null
            val actual = if (verified) files.coordinates(binding.mapping?.authored ?: binding.spec.location) else null
            fallback(point, request, selection.reason ?: binding?.diagnostic?.message ?: "Waiting for a native binding.").apply {
                if (verified) {
                    setVerified(true)
                    message = binding.diagnostic?.message
                    actual?.let {
                        source = it.source
                        line = it.from.line
                        column = it.from.column
                        endLine = it.to.line
                        endColumn = it.to.column
                    }
                }
            }
        }.toTypedArray()
    }

    private fun select(file: DapSavedSource, point: SourceBreakpoint, capabilities: Set<String>): Proposed {
        val span = file.span(point.line, point.column) ?: return Proposed(null, "The position is outside the saved source.")
        val hit = point.hitCondition?.toIntOrNull()?.takeIf { it > 0 }
        val reason = when {
            point.mode != null -> "The adapter does not have a typed SDK binding for this breakpoint mode."
            point.condition != null && "breakpoints.conditional" !in capabilities -> "Conditional breakpoints are unavailable."
            point.logMessage != null && "breakpoints.log" !in capabilities -> "Logpoints are unavailable."
            point.hitCondition != null && ("breakpoints.hit-count" !in capabilities || hit == null) ->
                "The debugger requires a supported positive integer hit count."
            else -> null
        }
        val spec = if (reason == null) BreakpointSpec(span, point.condition, hit, point.logMessage, null) else null
        return Proposed(spec, reason)
    }

    private fun fallback(point: SourceBreakpoint, request: SetBreakpointsArguments, reason: String?): Breakpoint =
        Breakpoint().apply {
            setVerified(false)
            source = request.source
            line = point.line
            column = point.column
            message = reason
        }

    private data class Proposed(val spec: BreakpointSpec?, val reason: String?)
}
