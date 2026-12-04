package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * A concrete compiler-proposed edit for an authored source snapshot.
 *
 * @property kind SDK refactoring action.
 * @property id Exact candidate identity for the requested edit.
 * @property label Display value supplied by Sarga.
 * @property source Source range to which the candidate applies.
 * @property symbolId SDK identity of the declaration receiving the edit.
 */
data class EditorEditCandidate(
    val kind: String,
    val id: String,
    val label: String,
    val source: SourceSpan,
    val symbolId: String,
)
