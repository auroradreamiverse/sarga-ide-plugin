package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Groups the six editor-facing interfaces scoped to one workspace activation. */
data class IdeClients(
    val project: ProjectClientApi,
    val authoring: AuthoringClientApi,
    val execution: ExecutionClientApi,
    val creative: CreativeClientApi,
    val verification: VerificationClientApi,
    val delivery: DeliveryClientApi,
)
