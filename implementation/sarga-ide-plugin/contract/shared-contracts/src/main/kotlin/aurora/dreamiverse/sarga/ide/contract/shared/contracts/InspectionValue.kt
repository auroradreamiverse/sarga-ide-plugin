package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Returns a representation with its type, origin and optional source.
 *
 * @property childReference Opaque debugger handle for expandable children, when available.
 */
data class InspectionValue(
    val name: String,
    val type: String,
    val display: String,
    val source: SourceSpan?,
    val childReference: String? = null,
)
