package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.platform.lsp.api.customization.LspCodeActionsSupport
import com.intellij.platform.lsp.api.customization.LspOptimizeImportsDisabled
import com.intellij.platform.lsp.api.customization.LspRenameDisabled
import com.intellij.psi.PsiFileFactory
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors as Colors

internal class IntellijEditorPresentationTest : IntellijSdkPlatformTestCase() {
    private val controls get() = project.service<IntellijAdapter>()

    fun testPlatformIntentionRetainsQuickFixesButSuppressesUnreviewedNativeWorkspaceEdits() {
        val client = interact { requests.client() }
        val descriptor = client.descriptor as SargaLspClientDescriptor
        val customization = descriptor.lspCustomization
        val actions = customization.codeActionsCustomizer as LspCodeActionsSupport
        val organize =
            org.eclipse.lsp4j.CodeAction("Organize imports").apply {
                kind = org.eclipse.lsp4j.CodeActionKind.SourceOrganizeImports
            }
        val rewrite =
            org.eclipse.lsp4j.CodeAction("Rewrite declaration").apply {
                kind = org.eclipse.lsp4j.CodeActionKind.RefactorRewrite
            }
        val quickFix =
            org.eclipse.lsp4j.CodeAction("Fix source reference").apply {
                kind = org.eclipse.lsp4j.CodeActionKind.QuickFix
            }
        assertTrue(actions.createIntentionAction(client, organize) is SargaReviewedImports)
        assertNull(actions.createIntentionAction(client, rewrite))
        assertEquals(quickFix.title, actions.createIntentionAction(client, quickFix)?.text)
        assertSame(
            LspOptimizeImportsDisabled,
            customization.optimizeImportsCustomizer,
        )
        assertSame(LspRenameDisabled, customization.renameCustomizer)
    }

    fun testEmptySargaSourceStillHasANativePsiFileWithItsOwnLanguageAndNoToken() {
        val psi = PsiFileFactory.getInstance(project).createFileFromText("Build.sarga", SargaLanguage, "")
        assertTrue(psi is SargaPsiFile)
        assertSame(SargaFileType, psi.fileType)
        assertEquals(0, psi.textLength)
        assertNull(psi.node.firstChildNode)
        assertNull(psi.findElementAt(0))
    }

    fun testDocumentLexerPreservesUtf16OffsetsWhenTheEditorRestartsMidSource() {
        val lexer = SargaParserDefinition().createLexer(project)
        val authored = "// 🪷 lotus\nval radius = 7\n"
        val start = authored.indexOf("val")
        lexer.start(authored, start, authored.length, 0)
        assertSame(SargaParserDefinition.text, lexer.tokenType)
        assertEquals(start, lexer.tokenStart)
        assertEquals(authored.length, lexer.tokenEnd)
        assertEquals(0, lexer.state)
        assertSame(authored, lexer.bufferSequence)
        assertEquals(authored.length, lexer.bufferEnd)
        assertEquals("val radius = 7\n", lexer.bufferSequence.subSequence(lexer.tokenStart, lexer.tokenEnd).toString())
        lexer.advance()
        assertNull(lexer.tokenType)
        assertEquals(authored.length, lexer.tokenStart)
    }

    fun testProjectlessUnownedAndUnsavedFilesUsePlainEditorTokensBeforeTheyHaveASargaDialect() {
        val provider = SargaEditorHighlighterProvider()
        val scheme = EditorColorsManager.getInstance().globalScheme
        val source = "val radius = 7"
        val unsaved = LightVirtualFile("NewBuild.sarga", SargaFileType, source)
        withDirectories { root ->
            val saved = file(root.resolve("Build.sarga"), source)
            for ((owner, selected) in listOf(
                null to saved,
                project to null,
                project to unsaved,
                project to saved,
            )) {
                val editor = provider.getEditorHighlighter(owner, SargaFileType, selected, scheme)
                editor.setText(source)
                val token = editor.createIterator(0)
                assertEquals(source.length, token.end)
                assertNull(selected?.let(controls::dialect))
            }
        }
    }

    fun testWorkspaceRevisionChangesOnlyTheDialectOfItsOwnOpenEditor() =
        withDirectories { root ->
            val studio = Files.createDirectory(root.resolve("Studio"))
            val outside = Files.createDirectory(root.resolve("Unaffiliated"))
            val kotlinSource = file(studio.resolve("Preview.sarga"), "val radius = 7")
            val preserved = file(outside.resolve("Preview.sarga"), "val thickness = 3")
            val studioProject = WorkspaceRef("studio", studio.toUri(), 1)
            val outsideProject = WorkspaceRef("unaffiliated", outside.toUri(), 1)
            publish(studioProject, SourceDialect.KOTLIN)
            publish(outsideProject, SourceDialect.KOTLIN)
            val manager = FileEditorManager.getInstance(project)
            val scene =
                checkNotNull(
                    manager.openTextEditor(OpenFileDescriptor(project, kotlinSource), false),
                ) as EditorEx
            val other = checkNotNull(manager.openTextEditor(OpenFileDescriptor(project, preserved), false)) as EditorEx
            try {
                assertEquals(3, scene.highlighter.createIterator(0).end)
                val keep = other.highlighter
                val choice = studioProject.copy(revision = 2)
                publish(choice, SourceDialect.JAVA)
                assertSame(keep, other.highlighter)
                assertEquals(SourceDialect.JAVA, controls.dialect(kotlinSource))
                assertEquals(SourceDialect.KOTLIN, controls.dialect(preserved))
                assertEquals(3, other.highlighter.createIterator(0).end)
                close(choice)
                assertNull(controls.dialect(kotlinSource))
                assertEquals(scene.document.textLength, scene.highlighter.createIterator(0).end)
                assertSame(keep, other.highlighter)
            } finally {
                manager.closeFile(kotlinSource)
                manager.closeFile(preserved)
                close(studioProject)
                close(outsideProject)
            }
        }

    fun testNestedPublishedWorkspaceOverridesOnlyItsOwnProjectFolder() =
        withDirectories { root ->
            val module = Files.createDirectory(root.resolve("Studio"))
            val child = Files.createDirectory(module.resolve("Materials"))
            val lookalike = Files.createDirectory(module.resolve("MaterialsArchive"))
            val source = file(child.resolve("Library.sarga"), "class Material {}")
            val sibling = file(lookalike.resolve("Library.sarga"), "val material = 7")
            val workspace = WorkspaceRef("studio", module.toUri(), 1)
            val nested = WorkspaceRef("materials", child.toUri(), 2)
            publish(workspace, SourceDialect.KOTLIN)
            publish(nested, SourceDialect.JAVA)
            try {
                assertEquals(nested, controls.projectFor(source)?.project?.workspace)
                assertEquals(SourceDialect.JAVA, controls.dialect(source))
                assertEquals(workspace, controls.projectFor(sibling)?.project?.workspace)
                assertEquals(SourceDialect.KOTLIN, controls.dialect(sibling))
                close(nested)
                assertEquals(workspace, controls.projectFor(source)?.project?.workspace)
                assertEquals(SourceDialect.KOTLIN, controls.dialect(source))
            } finally {
                close(nested)
                close(workspace)
            }
        }

    fun testGrammarRetainsCommentStateAndLiteralColorsAcrossMultilineSourceChanges() =
        withDirectories { root ->
            val source = "/* comment starts\nkeyword val continued */\nval radius = 7\n"
            val file = file(root.resolve("Preview.sarga"), source)
            val ref = WorkspaceRef("preview", root.toUri(), 1)
            publish(ref, SourceDialect.KOTLIN)
            try {
                val editor =
                    SargaEditorHighlighterProvider().getEditorHighlighter(
                        project,
                        SargaFileType,
                        file,
                        EditorColorsManager.getInstance().globalScheme,
                    )
                for (line in listOf(source, source.trimEnd(), source.replace("7", "42"))) {
                    editor.setText(line)
                    val inComment = editor.createIterator(line.indexOf("keyword"))
                    val declaration = editor.createIterator(line.indexOf("val radius"))
                    val literal = editor.createIterator(line.lastIndexOf('=') + 2)
                    assertTrue(inComment.tokenType.toString().startsWith("comment"))
                    assertTrue(
                        declaration.tokenType.toString().startsWith("keyword") ||
                            declaration.tokenType.toString() == "storage",
                    )
                    assertEquals("constant.numeric", literal.tokenType.toString())
                }
            } finally {
                close(ref)
            }
        }

    fun testKotlinHighlightingLexerRestartsWithinAMultilineCommentAndStopsAtTheRequestedOffset() =
        withDirectories { root ->
            val text = "/* 🪷 storyboard\nval is part of the comment */\nval radius = 72\n"
            val source = file(root.resolve("Board.sarga"), text)
            val workspace = WorkspaceRef("board", root.toUri(), 1)
            publish(workspace, SourceDialect.KOTLIN)
            try {
                val lexer =
                    SargaEditorHighlighterProvider()
                        .getEditorHighlighter(
                            project,
                            SargaFileType,
                            source,
                            EditorColorsManager.getInstance().globalScheme,
                        ).syntaxHighlighter.highlightingLexer
                val start = text.indexOf("part")
                val end = text.lastIndexOf("72") + 1
                lexer.start(text, start, end, 1)
                assertEquals(text, lexer.bufferSequence)
                assertEquals(end, lexer.bufferEnd)
                assertEquals(start, lexer.tokenStart)
                assertTrue(lexer.tokenType.toString().startsWith("comment"))
                val scanned = StringBuilder()
                val scopes = mutableListOf<String>()
                while (lexer.tokenType != null) {
                    assertTrue(lexer.tokenEnd <= end)
                    scopes += lexer.tokenType.toString()
                    scanned.append(lexer.bufferSequence.subSequence(lexer.tokenStart, lexer.tokenEnd))
                    lexer.advance()
                }
                assertEquals(text.substring(start, end), scanned.toString())
                assertEquals(end, lexer.tokenEnd)
                assertEquals("constant.numeric", scopes.last())
            } finally {
                close(workspace)
            }
        }

    fun testJavaHighlightingLexerCoversEveryCharacterAndResetsBetweenEmptyAndEditedBuffers() =
        withDirectories { root ->
            val text =
                """
                /** Arrival storyboard. */
                public class Course {
                    int frame = 17;
                    String caption = "Arrival";
                }
                """.trimIndent()
            val source = file(root.resolve("Course.sarga"), text)
            val workspace = WorkspaceRef("course", root.toUri(), 1)
            publish(workspace, SourceDialect.JAVA)
            try {
                val lexer =
                    SargaEditorHighlighterProvider()
                        .getEditorHighlighter(
                            project,
                            SargaFileType,
                            source,
                            EditorColorsManager.getInstance().globalScheme,
                        ).syntaxHighlighter.highlightingLexer
                lexer.start("", 0, 0, 0)
                assertNull(lexer.tokenType)
                assertEquals(0, lexer.tokenEnd)
                lexer.start(text, 0, text.length, 0)
                val scanned = StringBuilder()
                while (lexer.tokenType != null) {
                    assertEquals(scanned.length, lexer.tokenStart)
                    assertTrue(lexer.tokenEnd > lexer.tokenStart)
                    assertTrue(lexer.tokenEnd <= text.length)
                    scanned.append(lexer.bufferSequence.subSequence(lexer.tokenStart, lexer.tokenEnd))
                    lexer.advance()
                }
                assertEquals(text, scanned.toString())
                assertEquals(SourceDialect.JAVA, controls.dialect(source))
                assertEquals(text.length, lexer.bufferEnd)

                val shortened = text.substringBefore("int frame").trimEnd()
                lexer.start(shortened, 0, shortened.length, 0)
                assertEquals(shortened, lexer.bufferSequence)
                var end = 0
                while (lexer.tokenType != null) {
                    assertEquals(end, lexer.tokenStart)
                    end = lexer.tokenEnd
                    lexer.advance()
                }
                assertEquals(shortened.length, end)
                assertEquals(end, lexer.bufferEnd)
            } finally {
                close(workspace)
            }
        }

    fun testJavaHighlighterColorsTheInitialDocumentationAndDeclarationInTheSameBuffer() =
        withDirectories { root ->
            val text =
                """
                /** Arrival storyboard. */
                public class Course {
                    int frame = 17;
                    String caption = "Arrival";
                }
                """.trimIndent()
            val source = file(root.resolve("Course.sarga"), text)
            val workspace = WorkspaceRef("course", root.toUri(), 1)
            publish(workspace, SourceDialect.JAVA)
            try {
                val highlighter =
                    SargaEditorHighlighterProvider().getEditorHighlighter(
                        project,
                        SargaFileType,
                        source,
                        EditorColorsManager.getInstance().globalScheme,
                    )
                highlighter.setText(text)
                val expected =
                    listOf(
                        "Arrival storyboard" to Colors.DOC_COMMENT,
                        "class" to Colors.KEYWORD,
                        "17" to Colors.NUMBER,
                        "Arrival\"" to Colors.STRING,
                    )
                for ((word, attributes) in expected) {
                    val offset = text.indexOf(word)
                    val token = highlighter.createIterator(offset)
                    assertTrue("$word is inside an actual token.", offset in token.start until token.end)
                    assertTrue(
                        "$word has scope ${token.tokenType}.",
                        attributes in highlighter.syntaxHighlighter.getTokenHighlights(token.tokenType),
                    )
                }
            } finally {
                close(workspace)
            }
        }

    fun testPublishingADialectRefreshesOnlyVersionedSargaEditorsInTheProject() =
        withDirectories { root ->
            val editorFile = file(root.resolve("Course.sarga"), "val period = 17")
            val documentFile = file(root.resolve("Course.txt"), "val is only prose in this file")
            val workspace = WorkspaceRef("course", root.toUri(), 1)
            val notes =
                checkNotNull(
                    FileEditorManager
                        .getInstance(
                            project,
                        ).openTextEditor(OpenFileDescriptor(project, documentFile, 0), false),
                ) as EditorEx
            val owning =
                checkNotNull(
                    FileEditorManager
                        .getInstance(
                            project,
                        ).openTextEditor(OpenFileDescriptor(project, editorFile, 0), false),
                ) as EditorEx
            val factory = EditorFactory.getInstance()
            val unattached = factory.createEditor(factory.createDocument("public class Notes {}")) as EditorEx
            try {
                val noteHighlighter = notes.highlighter
                val initial = owning.highlighter
                val unattachedHighlighter = unattached.highlighter
                publish(workspace, SourceDialect.KOTLIN)
                assertSame(noteHighlighter, notes.highlighter)
                assertSame(unattachedHighlighter, unattached.highlighter)
                assertNotSame(initial, owning.highlighter)
                assertEquals(3, owning.highlighter.createIterator(0).end)
                close(workspace)
                assertSame(noteHighlighter, notes.highlighter)
                assertSame(unattachedHighlighter, unattached.highlighter)
                assertEquals(owning.document.textLength, owning.highlighter.createIterator(0).end)
            } finally {
                factory.releaseEditor(unattached)
                FileEditorManager.getInstance(project).closeFile(editorFile)
                FileEditorManager.getInstance(project).closeFile(documentFile)
                close(workspace)
            }
        }

    private fun publish(
        workspace: WorkspaceRef,
        dialect: SourceDialect,
    ) {
        controls.projectChanged(
            ProjectChange(
                workspace.root,
                ProjectSnapshot(workspace, dialect, emptyList(), null, emptyList()),
                false,
            ),
        )
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun close(workspace: WorkspaceRef) {
        controls.projectChanged(ProjectChange(workspace.root, null, false))
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun withDirectories(exercise: (Path) -> Unit) {
        val root = Files.createTempDirectory("sarga-editor-presentation-").toRealPath()
        try {
            exercise(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun file(
        path: Path,
        text: String,
    ) = checkNotNull(VfsUtil.findFile(Files.writeString(path, text), true))
}
