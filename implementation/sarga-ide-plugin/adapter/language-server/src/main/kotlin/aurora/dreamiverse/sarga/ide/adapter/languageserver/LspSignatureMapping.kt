package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import org.eclipse.lsp4j.ParameterInformation
import org.eclipse.lsp4j.SignatureInformation
import org.eclipse.lsp4j.jsonrpc.messages.Either

internal fun editorSignature(item: SourceMatch): SignatureInformation =
    SignatureInformation(item.label).apply {
        item.detail?.let(::setDocumentation)
        if (item.parameters.isNotEmpty()) {
            parameters =
                item.parameters.map { parameter ->
                    ParameterInformation().apply { label = Either.forLeft(parameter) }
                }
            activeParameter = item.activeParameter?.takeIf(item.parameters.indices::contains)
        }
    }
