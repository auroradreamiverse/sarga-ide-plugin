package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect

internal data class TemplateEntry(
    val id: String,
    val moduleId: String,
    val exportId: String,
    val dialect: SourceDialect,
    val owner: String?,
    val receiver: String?,
    val requiredType: String?,
    val insertion: CompletionItem,
)
