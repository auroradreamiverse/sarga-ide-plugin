package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Queries a page of pipeline registrations advertised for the selected project. */
data class PipelineQuery(
    val target: TargetRef,
    val term: String?,
    val cursor: String?,
    val grant: ActionGrant,
)
