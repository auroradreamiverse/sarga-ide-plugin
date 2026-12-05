package aurora.dreamiverse.sarga.ide.contract.shared.contracts

/**
 * Carries the SDK selection and editor input for one advertised source edit.
 *
 * @property fixId Quick fix identity returned by Sarga.
 * @property diagnosticId Diagnostic to which the quick fix applies.
 * @property declarationKind Variable or function requested by extract.
 * @property name Authored name for the extracted declaration.
 * @property symbolId Exact symbol selected for inline or move.
 * @property usage Inline occurrence scope advertised by the SDK.
 * @property destination Pinned document and UTF-16 destination for extract or move.
 * @property typeSymbolId Type selected for generated members.
 * @property memberIds SDK identities of the selected members.
 * @property exportIds Selected public exports in a reviewed multi-import.
 * @property reviewedPreviewRevision Prior edit preview revision for reviewed import changes.
 */
data class EditorActionSelection(
    val fixId: String? = null,
    val diagnosticId: String? = null,
    val declarationKind: String? = null,
    val name: String? = null,
    val symbolId: String? = null,
    val usage: String? = null,
    val destination: SourceSpan? = null,
    val typeSymbolId: String? = null,
    val memberIds: List<String> = emptyList(),
    val exportIds: List<String> = emptyList(),
    val reviewedPreviewRevision: String? = null,
)
