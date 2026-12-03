package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CatalogueRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan

internal class TemplateFilter {
    fun applicable(
        catalogue: CatalogueRef,
        entries: Map<String, TemplateEntry>,
        context: SemanticContext,
    ): List<CompletionItem> {
        val dialect = context.source.target.dialect
        if (catalogue.dialect != dialect || context.accessibleExports.isEmpty()) return emptyList()
        val withCompatibleModules = context.moduleFingerprints.filter { (module, fingerprint) ->
            catalogue.moduleFingerprints[module] == fingerprint
        }.keys
        if (withCompatibleModules.isEmpty() && context.publishedExports.isEmpty()) return emptyList()

        val text = context.source.text
        val range = tokenRange(text, context.offset)
        val prefix = text.substring(range.start, context.offset).trimStart('`')
        var previous = range.start - 1
        while (previous >= 0 && text[previous].isWhitespace()) previous--
        val memberAccess = previous >= 0 && text[previous] == '.'
        val afterNew = dialect == SourceDialect.JAVA && previous >= 2 &&
            text.regionMatches(previous - 2, "new", 0, 3) &&
            (previous == 2 || !Character.isJavaIdentifierPart(text.codePointBefore(previous - 2)))
        val receiver = context.receiver?.normalized()
        val expected = context.expectedType?.normalized()
        val source = SourceSpan(context.source.uri, context.source.version, range)
        return context.accessibleExports.mapNotNull { export ->
            val entry = entries[export] ?: return@mapNotNull null
            val item = entry.insertion
            val qualified = memberAccess && entry.receiver == null && entry.owner != null && entry.owner.normalized() == receiver
            val typed = when {
                afterNew && item.label.startsWith("new ") -> "new "
                qualified && '.' in item.label -> item.label.substringBeforeLast('.') + "."
                else -> ""
            }
            val published = context.publishedExports[export]
            val stableExport = if (published == null) {
                entry.moduleId in withCompatibleModules
            } else {
                published.moduleId == entry.moduleId && published.moduleFingerprint == context.moduleFingerprints[entry.moduleId] &&
                    published.signature.normalized() == item.signature?.normalized()
            }
            val selectedReceiver = published?.receiverType?.normalized() ?: receiver
            val compatibleReceiver = entry.receiver?.let { it.normalized() == selectedReceiver }
                ?: (!memberAccess || qualified && typed.isNotEmpty())
            val compatibleType = expected == null || entry.requiredType == null || entry.requiredType.normalized() == expected
            if (!stableExport || entry.exportId != export || entry.dialect != dialect ||
                !compatibleReceiver || !compatibleType || !item.label.removePrefix(typed).trimStart('`').startsWith(prefix) ||
                !item.insertion.startsWith(typed) || item.placeholders.any { it.start < typed.length }) {
                return@mapNotNull null
            }
            val insertion = item.insertion.removePrefix(typed)
            val placeholders = item.placeholders.map { Range(it.start - typed.length, it.end - typed.length) }
            item.copy(
                insertion = insertion,
                placeholders = placeholders,
                imports = if (qualified) item.imports.filterNot { it == entry.owner } else item.imports,
                edit = SourceEdit(source, insertion),
            )
        }
    }

    private fun tokenRange(text: String, offset: Int): Range {
        var start = offset
        while (start > 0) {
            val point = text.codePointBefore(start)
            if (!Character.isJavaIdentifierPart(point)) break
            start -= Character.charCount(point)
        }
        var end = offset
        while (end < text.length) {
            val point = text.codePointAt(end)
            if (!Character.isJavaIdentifierPart(point)) break
            end += Character.charCount(point)
        }
        if (start > 0 && text[start - 1] == '`') {
            start--
            if (end < text.length && text[end] == '`') end++
        }
        return Range(start, end)
    }

    private fun String.normalized(): String = filterNot(Char::isWhitespace)
}

internal fun String.validOffset(offset: Int): Boolean =
    offset in 0..length && (offset == 0 || offset == length ||
        !(this[offset - 1].isHighSurrogate() && this[offset].isLowSurrogate()))
