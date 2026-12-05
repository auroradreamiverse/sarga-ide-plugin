package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Returns an attributable slice and a continuation when the provider has more data. */
data class Page<T>(
    val items: List<T>,
    val next: String?,
    val revision: String,
)
