package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Names a native scope in one stopped frame.
 *
 * @property frameId Provider frame that owns the scope.
 * @property name Scope label reported by the provider.
 * @property category Native classification such as locals or registers.
 * @property reference Opaque handle for requesting the scope's variables at this stop.
 */
data class DebugScope(
    val frameId: String,
    val name: String,
    val category: String,
    val reference: String,
)
