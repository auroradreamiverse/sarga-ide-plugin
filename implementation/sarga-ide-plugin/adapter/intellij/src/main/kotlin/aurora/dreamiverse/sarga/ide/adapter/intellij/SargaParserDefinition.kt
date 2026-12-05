package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.extapi.psi.PsiFileBase
import com.intellij.lang.ASTNode
import com.intellij.lang.ParserDefinition
import com.intellij.lang.PsiParser
import com.intellij.lexer.Lexer
import com.intellij.lexer.LexerBase
import com.intellij.openapi.project.Project
import com.intellij.psi.FileViewProvider
import com.intellij.psi.tree.IElementType
import com.intellij.psi.tree.IFileElementType
import com.intellij.psi.tree.TokenSet

/** Provides a PSI file and native document ranges for the shared language server. */
internal class SargaParserDefinition : ParserDefinition {
    override fun createLexer(project: Project): Lexer = SargaDocumentLexer()
    override fun createParser(project: Project) = PsiParser { root, builder ->
        val marker = builder.mark()
        if (!builder.eof()) builder.advanceLexer()
        marker.done(root)
        builder.treeBuilt
    }

    override fun getFileNodeType() = file
    override fun getCommentTokens(): TokenSet = TokenSet.EMPTY
    override fun getStringLiteralElements(): TokenSet = TokenSet.EMPTY
    override fun createElement(node: ASTNode) = ASTWrapperPsiElement(node)
    override fun createFile(viewProvider: FileViewProvider) = SargaPsiFile(viewProvider)

    companion object {
        private val file = IFileElementType(SargaLanguage)
        internal val text = IElementType("SARGA_DOCUMENT", SargaLanguage)
    }
}

internal class SargaPsiFile(viewProvider: FileViewProvider) : PsiFileBase(viewProvider, SargaLanguage) {
    override fun getFileType() = SargaFileType
}

private class SargaDocumentLexer : LexerBase() {
    private var source: CharSequence = ""
    private var end = 0
    private var offset = 0

    override fun start(buffer: CharSequence, startOffset: Int, endOffset: Int, initialState: Int) {
        source = buffer
        offset = startOffset
        end = endOffset
    }

    override fun getTokenType() = SargaParserDefinition.text.takeIf { offset < end }
    override fun getTokenStart() = offset
    override fun getTokenEnd() = end
    override fun getState() = 0
    override fun getBufferSequence() = source
    override fun getBufferEnd() = end
    override fun advance() { offset = end }
}
