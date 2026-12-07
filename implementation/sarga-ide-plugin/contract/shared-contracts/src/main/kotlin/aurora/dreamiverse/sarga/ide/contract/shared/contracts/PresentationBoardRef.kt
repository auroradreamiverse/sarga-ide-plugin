package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/** Identifies the selected installation and one live host for the workspace. */
data class PresentationSessionRef(
    val workspace: WorkspaceRef,
    val presentationRevision: String,
    val manifestDigest: String,
    val hostGeneration: String,
) {
    init {
        require(presentationRevision.isNotBlank() && hostGeneration.isNotBlank())
        require(isPresentationDigest(manifestDigest)) { "The Presentation manifest must have a SHA-256 pin." }
    }
}

/** Preserves the host's catalogue selection and the exact board and entry pins when opened. */
data class PresentationBoardRef(
    val session: PresentationSessionRef,
    val boardId: String,
    val catalogueRevision: String,
    val boardRevision: String? = null,
    val sourceDigest: String? = null,
    val entryId: String? = null,
    val entryRevision: String? = null,
) {
    init {
        require(boardId.split('/').let { it.size == 4 && it.none(String::isBlank) })
        require(catalogueRevision.isNotBlank())
        require((boardRevision == null) == (sourceDigest == null))
        require(boardRevision == null || isPresentationDigest(boardRevision))
        require(sourceDigest == null || isPresentationDigest(sourceDigest))
        require(entryId == null || (entryId.isNotBlank() && boardRevision != null))
        require(entryRevision == null || (entryId != null && isPresentationDigest(entryRevision)))
    }
}

internal fun isPresentationDigest(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
