package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RetainedTestCell
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseResult
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.VerificationClientApi

/** Keeps test actions bound to the discovered case or the verified retained matrix cell. */
internal class TestActionChoices(
    private val clients: SargaClientComposition,
) {
    fun run(
        selection: TestContextSelection,
        target: TargetModel,
    ): Result<List<ContextualAction>> =
        clients.useClients(target.ref) { binding ->
            val build = selection.build
            if (build != null && build.target != target.ref) {
                return@useClients workspaceFailure("actions.test-build", "Choose a test build for this target.")
            }
            val catalogue =
                if (build ==
                    null
                ) {
                    binding.verification.discover(target.ref)
                } else {
                    binding.verification.discoverBuild(build)
                }
            val label = if (selection.suite) "Run Suite" else "Run Case"
            val id = if (selection.suite) "test.run-suite" else "test.run-case"
            when (catalogue) {
                is Result.Failure -> {
                    Result.success(listOf(action(id, label, emptyList(), catalogue.diagnostics.firstOrNull())))
                }

                is Result.Success -> {
                    val exact = catalogue.value.singleOrNull { sameCase(it, selection.test) }
                    if (exact == null) {
                        workspaceFailure("actions.test-revision", "Select the case from the current test catalogue.")
                    } else {
                        val choice =
                            candidate(target).copy(
                                label = if (selection.suite) exact.suite else exact.id,
                                workflow = ContextualWorkflowChoice(test = selection.copy(test = exact)),
                            )
                        Result.success(listOf(action(id, label, listOf(choice))))
                    }
                }
            }
        }

    fun result(
        selected: TestCaseResult,
        target: TargetModel,
    ): Result<List<ContextualAction>> =
        clients.useClients(target.ref) { binding ->
            when (val opened = retainedResult(selected, binding.verification)) {
                is Result.Failure -> {
                    opened
                }

                is Result.Success -> {
                    val (result, retryEligible) = opened.value
                    val choice =
                        candidate(target).copy(
                            label = result.test.id,
                            workflow = ContextualWorkflowChoice(testResult = result, artefacts = result.evidence),
                        )
                    Result.success(
                        buildList {
                            add(action("test.results", "View Test Results", listOf(choice)))
                            if (result.evidence.isNotEmpty()) {
                                add(
                                    action("test.compare", "Compare Results", listOf(choice)),
                                )
                            }
                            if (retryEligible) add(action("test.retry", "Retry Failed Cell", listOf(choice)))
                        },
                    )
                }
            }
        }

    private fun retainedResult(
        selected: TestCaseResult,
        verification: VerificationClientApi,
    ): Result<RetainedTestCell> {
        val cell = selected.native
        val receipt = cell?.matrixReceipt
        return when {
            cell == null -> {
                Result.success(RetainedTestCell(selected, selected.status in retryable))
            }

            receipt == null || receipt.target != selected.test.target -> {
                workspaceFailure("actions.test-receipt", "Choose the SDK matrix that owns this cell.")
            }

            else -> {
                when (val opened = verification.retainedTestCell(receipt, cell.cellId)) {
                    is Result.Failure -> {
                        opened
                    }

                    is Result.Success -> {
                        val current = opened.value.result
                        val native = current.native
                        if (native?.matrixId == cell.matrixId && native.selectionRevision == cell.selectionRevision &&
                            current.test.target == selected.test.target
                        ) {
                            opened
                        } else {
                            workspaceFailure("actions.test-cell", "Choose a matching case from the retained matrix.")
                        }
                    }
                }
            }
        }
    }

    private fun sameCase(
        observed: TestCaseRef,
        selected: TestCaseRef,
    ): Boolean =
        observed.target == selected.target && observed.id == selected.id && observed.suite == selected.suite &&
            observed.native?.catalogueRevision == selected.native?.catalogueRevision

    private companion object {
        val retryable = setOf("failed", "skipped", "cancelled", "not-run", "unreported", "observed")
    }
}
