package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsScheme
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.ex.util.LexerEditorHighlighter
import com.intellij.openapi.fileTypes.EditorHighlighterProvider
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainSyntaxHighlighter
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.tree.IElementType
import org.eclipse.tm4e.core.grammar.IGrammar
import org.eclipse.tm4e.core.grammar.IStateStack
import org.eclipse.tm4e.core.registry.IGrammarSource
import org.eclipse.tm4e.core.registry.Registry
import java.time.Duration
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors

internal class SargaEditorHighlighterProvider : EditorHighlighterProvider {
    override fun getEditorHighlighter(
        project: Project?,
        fileType: FileType,
        virtualFile: VirtualFile?,
        colors: EditorColorsScheme,
    ): LexerEditorHighlighter {
        val dialect = virtualFile?.let { project?.service<IntellijAdapter>()?.dialect(it) }
        val highlighter =
            if (dialect ==
                null
            ) {
                PlainSyntaxHighlighter()
            } else {
                SargaSyntaxHighlighter(grammars.getValue(dialect))
            }
        return LexerEditorHighlighter(highlighter, colors)
    }

    private companion object {
        val grammars by lazy {
            val registry = Registry()
            SourceDialect.entries.associateWith { dialect ->
                val path = "/syntaxes/sarga-${dialect.name.lowercase()}.tmLanguage.json"
                val source =
                    checkNotNull(SargaEditorHighlighterProvider::class.java.getResourceAsStream(path)) {
                        "Missing generated grammar $path"
                    }.bufferedReader(Charsets.UTF_8).use { it.readText() }
                registry.addGrammar(IGrammarSource.fromString(IGrammarSource.ContentType.JSON, source))
            }
        }
    }
}

private class SargaSyntaxHighlighter(
    private val grammar: IGrammar,
) : SyntaxHighlighterBase() {
    override fun getHighlightingLexer(): Lexer = SargaGrammarLexer(grammar)

    override fun getTokenHighlights(tokenType: IElementType): Array<TextAttributesKey> =
        pack((tokenType as? ScopeColor)?.color)
}

private class ScopeColor(
    val scope: String,
    val color: TextAttributesKey?,
) : IElementType(scope, SargaLanguage)

private class SargaGrammarLexer(
    private val grammar: IGrammar,
) : LexerBase() {
    private data class Span(
        val start: Int,
        val end: Int,
        val type: ScopeColor,
    )

    private var source: CharSequence = ""
    private var end = 0
    private var spans = emptyList<Span>()
    private var index = 0

    override fun start(
        buffer: CharSequence,
        startOffset: Int,
        endOffset: Int,
        initialState: Int,
    ) {
        source = buffer
        end = endOffset
        index = 0
        spans =
            buildList {
                var lineStart = 0
                var previous: IStateStack? = null
                var retryBudget = firstTimeoutRetryLimit.toNanos()
                while (lineStart < endOffset) {
                    val newline = buffer.indexOf('\n', lineStart)
                    val lineEnd = if (newline in lineStart until endOffset) newline + 1 else endOffset
                    val line = buffer.subSequence(lineStart, lineEnd).toString()
                    val initial = grammar.tokenizeLine(line, previous, lineTimeLimit)
                    val result =
                        if (initial.isStoppedEarly && retryBudget > 0) {
                            // TextMate compiles some pattern groups on first use. Retry from the last complete line state.
                            val started = System.nanoTime()
                            val completed = grammar.tokenizeLine(line, previous, Duration.ofNanos(retryBudget))
                            retryBudget -= System.nanoTime() - started
                            completed
                        } else {
                            initial
                        }
                    var offset = maxOf(startOffset, lineStart)
                    for (token in result.tokens) {
                        val left = (lineStart + token.startIndex).coerceIn(offset, maxOf(offset, lineEnd))
                        val right = (lineStart + token.endIndex).coerceAtMost(lineEnd)
                        if (right <= offset) continue
                        if (left > offset) add(Span(offset, left, plain))
                        add(Span(left, right, token.scopes.asReversed().firstNotNullOfOrNull(::colorFor) ?: plain))
                        offset = right
                    }
                    if (offset < lineEnd) add(Span(offset, lineEnd, plain))
                    if (!result.isStoppedEarly) previous = result.ruleStack
                    lineStart = lineEnd
                }
            }
    }

    override fun getTokenType() = spans.getOrNull(index)?.type

    override fun getTokenStart() = spans.getOrNull(index)?.start ?: end

    override fun getTokenEnd() = spans.getOrNull(index)?.end ?: end

    override fun getState() = if (tokenStart == 0) 0 else 1

    override fun getBufferSequence() = source

    override fun getBufferEnd() = end

    override fun advance() {
        index++
    }

    private companion object {
        val lineTimeLimit: Duration = Duration.ofMillis(15)
        val firstTimeoutRetryLimit: Duration = Duration.ofMillis(200)
        val plain = ScopeColor("text", null)
        val colors =
            listOf(
                ScopeColor("comment.line", Colors.LINE_COMMENT),
                ScopeColor("comment.block.documentation", Colors.DOC_COMMENT),
                ScopeColor("comment.block.javadoc", Colors.DOC_COMMENT),
                ScopeColor("comment", Colors.BLOCK_COMMENT),
                ScopeColor("constant.numeric", Colors.NUMBER),
                ScopeColor("constant", Colors.CONSTANT),
                ScopeColor("entity.name.function", Colors.FUNCTION_DECLARATION),
                ScopeColor("entity.name.type", Colors.CLASS_NAME),
                ScopeColor("keyword.operator", Colors.OPERATION_SIGN),
                ScopeColor("keyword", Colors.KEYWORD),
                ScopeColor("storage", Colors.KEYWORD),
                ScopeColor("string", Colors.STRING),
                ScopeColor("support.class", Colors.CLASS_REFERENCE),
                ScopeColor("support.function", Colors.FUNCTION_CALL),
                ScopeColor("variable.parameter", Colors.PARAMETER),
            )

        fun colorFor(scope: String): ScopeColor? =
            colors.firstOrNull { scope == it.scope || scope.startsWith(it.scope + ".") }
    }
}
