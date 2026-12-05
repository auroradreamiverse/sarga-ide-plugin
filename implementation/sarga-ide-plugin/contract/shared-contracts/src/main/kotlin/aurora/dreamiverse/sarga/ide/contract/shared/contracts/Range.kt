package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Represents half-open offsets measured in UTF-16 code units within the indicated document version. */
data class Range(
    val start: Int,
    val end: Int,
) {
    init {
        require(start >= 0 && end >= start) { "A source range requires 0 <= start <= end." }
    }
}
