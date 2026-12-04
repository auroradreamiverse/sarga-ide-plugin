package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Provides read-only, paged inspection of a verified SDK receipt. */
interface ArtefactProjectionAccess {
    /** Opens the requested projection for the exact saved artefact. */
    fun project(query: ArtefactProjectionQuery): Result<ArtefactView> =
        Result.failure(
            listOf(
                Diagnostic(
                    "artefact.projection-unavailable",
                    "error",
                    "This output has no SDK projection.",
                    null,
                    null,
                    null,
                ),
            ),
        )
}
