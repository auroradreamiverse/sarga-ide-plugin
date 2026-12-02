package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies a started request and exposes the originating event stream. */
interface Operation<T> {
    val id: String
    fun events(): Stream<OperationEvent<T>>
    fun cancel(): Result<Unit>
}
