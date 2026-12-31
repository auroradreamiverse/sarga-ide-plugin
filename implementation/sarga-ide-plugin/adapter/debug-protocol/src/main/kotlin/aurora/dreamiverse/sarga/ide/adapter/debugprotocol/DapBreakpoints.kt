package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointSpec
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.eclipse.lsp4j.debug.Breakpoint
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.SourceBreakpoint

/** Reconciles the editor's complete saved-source breakpoint selection with native bindings. */
internal class DapBreakpoints(
    private val files: DapSourceFiles,
    private val reviewedSource: SourceSpan? = null,
) {
    fun apply(
        request: SetBreakpointsArguments,
        capabilities: Set<String>,
        replace: (BreakpointUpdate) -> List<BreakpointBinding>,
    ): Array<Breakpoint> {
        val selected =
            request.breakpoints ?: (request.lines ?: intArrayOf())
                .map { line ->
                    SourceBreakpoint().apply { this.line = line }
                }.toTypedArray()
        val file =
            if ("breakpoints.replace" in capabilities && request.sourceModified != true) {
                files.breakpointSource(request.source)
            } else {
                null
            }
        val unavailable =
            when {
                "breakpoints.replace" !in capabilities -> "The selected SDK debugger cannot replace source breakpoints."

                request.sourceModified == true -> "Save the source and verify it against the current build before setting breakpoints."

                file == null -> "Choose a saved source file within this Sarga project."

                files.changedSinceReview(
                    file,
                    reviewedSource,
                ) -> "This source changed after Debug review. Start a new reviewed session."

                else -> null
            }
        if (unavailable != null || file == null) {
            return selected.map { fallback(it, request, unavailable) }.toTypedArray()
        }
        return bind(file, request, selected, capabilities, replace)
    }

    private fun bind(
        file: DapSavedSource,
        request: SetBreakpointsArguments,
        selected: Array<SourceBreakpoint>,
        capabilities: Set<String>,
        replace: (BreakpointUpdate) -> List<BreakpointBinding>,
    ): Array<Breakpoint> {
        val proposed = selected.map { point -> select(file, point, capabilities) }
        val update = BreakpointUpdate(file.uri, file.fingerprint, proposed.mapNotNull { it.spec })
        val bindings = replace(update)
        val current = files.breakpointSource(request.source)?.fingerprint == update.sourceFingerprint
        return selected
            .zip(proposed)
            .map { (point, selection) ->
                if (current) {
                    val binding = selection.spec?.let { spec -> bindings.singleOrNull { it.spec == spec } }
                    outcome(point, request, selection, binding)
                } else {
                    fallback(point, request, "The saved source changed while the SDK was binding breakpoints.")
                }
            }.toTypedArray()
    }

    private fun outcome(
        point: SourceBreakpoint,
        request: SetBreakpointsArguments,
        selection: Proposed,
        binding: BreakpointBinding?,
    ): Breakpoint {
        val message = selection.reason ?: binding?.diagnostic?.message ?: "Waiting for a native binding."
        val display = fallback(point, request, message)
        if (binding?.state != "bound") return display
        val source = binding.mapping?.authored ?: binding.authored ?: binding.native
        val actual = source?.let(files::coordinates)
        if (actual == null) {
            display.message = binding.diagnostic?.message ?: "The SDK binding has no current source mapping."
        } else {
            display.setVerified(true)
            val authored = binding.mapping?.authored ?: binding.authored
            val sameSource = source.uri == selection.spec?.location?.uri
            display.message = binding.diagnostic?.message
                ?: "Bound at a native location. Authored source mapping is unavailable.".takeUnless {
                    authored != null ||
                        sameSource
                }
            if (authored != null || sameSource) {
                display.source = actual.source
                display.line = actual.from.line
                display.column = actual.from.column
                display.endLine = actual.to.line
                display.endColumn = actual.to.column
            }
        }
        return display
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
