package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Normalizes lifecycle states while retaining native details in results. */
enum class OperationPhase {
    QUEUED,
    RUNNING,
    REUSED,
    SKIPPED,
    FAILED,
    CANCELLED,
    COMPLETED,
}
