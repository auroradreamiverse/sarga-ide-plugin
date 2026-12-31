package aurora.dreamiverse.sarga.ide.adapter.languageserver

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range as SourceRange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceMatch
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.CompletionCapabilities
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.InsertTextFormat
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.SemanticTokensCapabilities
import org.eclipse.lsp4j.ServerCapabilities
import org.eclipse.lsp4j.SignatureHelpCapabilities
import org.eclipse.lsp4j.SymbolKind
import org.eclipse.lsp4j.TextDocumentClientCapabilities
import org.eclipse.lsp4j.TextDocumentContentChangeEvent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class LspSourceMappingTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `maps SDK symbol categories to the corresponding editor kinds`() {
        val published =
            mapOf(
                "type" to SymbolKind.Class,
                "callable" to SymbolKind.Function,
                "property" to SymbolKind.Property,
                "ENUMMEMBER" to SymbolKind.EnumMember,
                "unclassified compiler item" to SymbolKind.Object,
            )
        for ((kind, expected) in published) assertEquals(expected, sdkSymbolKind(kind), kind)
    }

    @Test
    fun `incremental changes stay atomic across UTF-16 surrogate boundaries and CRLF`() {
        val uri = root.resolve("Preview.sarga").toUri()
        val documents = LspDocuments()
        val opened = documents.open(uri, 7, "name(\"🎮\")\r\nscene()\r\n")
        val illegal = listOf(
            TextDocumentContentChangeEvent(Range(Position(1, 0), Position(1, 5)), "world"),
            TextDocumentContentChangeEvent(Range(Position(0, 7), Position(0, 8)), "x"),
        )
        assertNull(documents.change(uri, 8, illegal))
        assertSame(opened, documents.get(uri))
        val changes = listOf(
            TextDocumentContentChangeEvent(Range(Position(0, 6), Position(0, 8)), "ring"),
            TextDocumentContentChangeEvent(Range(Position(1, 0), Position(1, 5)), "world"),
        )
        val replaced = checkNotNull(documents.change(uri, 9, changes))
        assertEquals("name(\"ring\")\r\nworld()\r\n", replaced.text)
        assertEquals(2, replaced.positions.position(replaced.text.length)?.line)
        assertNull(replaced.positions.position(replaced.text.indexOf('\n')))
        assertNull(documents.change(uri, 8, listOf(TextDocumentContentChangeEvent("stale upload"))))
        assertSame(replaced, documents.close(uri))
        assertNull(documents.get(uri))
    }

    @Test
    fun `keeps source offsets exact across mixed editor line endings`() {
        val text = "lens\rpose\n🎮\r\n"
        val file = root.resolve("StudioLens.sarga").toUri()
        val documents = LspDocuments()
        val document = documents.open(file, 1, text)
        val positions = document.positions
        assertEquals(Position(1, 0), positions.position(text.indexOf("pose")))
        val marker = text.indexOf("🎮")
        assertEquals(Position(2, 0), positions.position(marker))
        assertNull(positions.position(marker + 1))
        assertNull(positions.range(SourceRange(marker + 1, marker + 2)))
        assertEquals(Position(1, 0), Utf16Positions("lens\r").position("lens\r".length))
        assertEquals(text.length, positions.offset(Position(3, 0)))
        assertNull(positions.offset(Position(3, 1)))
        assertNull(positions.offset(Position(4, 0)))
        assertNull(positions.offset(Position(0, -1)))
        assertNull(positions.position(-1))
        assertNull(positions.position(text.length + 1))
        assertEquals(Position(0, 0), Utf16Positions("\npreview").position(0))
        val pendingSurrogate = Utf16Positions("p\uD83Dq")
        assertEquals(2, pendingSurrogate.offset(Position(0, 2)))
        assertNull(positions.offsets(Range(Position(4, 0), Position(3, 0))))
        assertNull(positions.offsets(Range(Position(2, 0), Position(1, 0))))
        assertNull(positions.offsets(Range(Position(0, 0), Position(4, 0))))
        assertNull(documents.change(file, 2, emptyList()))
        assertNull(
            documents.change(root.resolve("closed.sarga").toUri(), 2, listOf(TextDocumentContentChangeEvent("lens"))),
        )
        assertSame(document, documents.get(file))
        val changed = documents.change(file, 2, listOf(TextDocumentContentChangeEvent("val lens = camera")))
        assertEquals("val lens = camera", changed?.text)
    }

    @Test
    fun `projects a reviewed Kotlin completion and import edit into the same source revision`() {
        val uri = root.resolve("Preview.sarga").toUri()
        val target = TargetRef(WorkspaceRef("shot", root.toUri(), 11), ":", "preview", "sarga", "graph",
            SourceDialect.KOTLIN)
        val documents = LspDocuments()
        val document = documents.open(uri, 4, "package gallery\n\nren\n")
        val name = document.text.indexOf("ren")
        val span = SourceSpan(uri, 4, SourceRange(name, name + 3))
        val insertion = "render(camera)"
        val template = CompletionItem("preview.render", "render", "render(camera)", insertion, listOf("studio.render"),
            listOf(SourceRange(7, 13)), "Render a shot.", SourceEdit(span, insertion))
        val imports = listOf(SourceEdit(SourceSpan(uri, 4, SourceRange(16, 16)), "import studio.render\n"))
        val mapper = LspSourceMapping(documents)
        val item = checkNotNull(mapper.completion(template, document, target, name + 3, true, imports))
        assertEquals(InsertTextFormat.Snippet, item.insertTextFormat)
        assertEquals("render(${'$'}{1:camera})", item.textEdit.left.newText)
        assertEquals("import studio.render\n", item.additionalTextEdits.single().newText)
        assertEquals(target, (item.data as CompletionIdentity).target)
        assertEquals("Render a shot.", item.documentation.right.value)

        val edit = checkNotNull(mapper.workspaceEdit(listOf(checkNotNull(template.edit))))
        assertEquals(4, edit.documentChanges.single().left.textDocument.version)
        assertEquals(insertion, edit.documentChanges.single().left.edits.single().left.newText)
        documents.open(uri, 5, "package gallery\n\npreview")
        assertNull(mapper.workspaceEdit(listOf(checkNotNull(template.edit))))
        assertNull(mapper.authored(span))
    }

    @Test
    fun `leaves unsupported placeholders as plain text and rejects an overlapping import`() {
        val file = root.resolve("HeroShot.sarga").toUri()
        val target =
            TargetRef(WorkspaceRef("studio", root.toUri(), 1), ":", "hero", "sarga", "current", SourceDialect.KOTLIN)
        val documents = LspDocuments()
        val document = documents.open(file, 3, "val shot = ren\n")
        val prefix = document.text.indexOf("ren")
        val original = SourceRange(prefix, prefix + "ren".length)
        val span = SourceSpan(file, 3, original)
        val replacement = "render(camera)"
        val item =
            CompletionItem(
                "studio.render",
                "render",
                "render(camera)",
                replacement,
                emptyList(),
                listOf(SourceRange(replacement.indexOf("camera"), replacement.indexOf(')'))),
                null,
                SourceEdit(span, replacement),
            )
        val mapper = LspSourceMapping(documents)
        val plain = checkNotNull(mapper.completion(item, document, target, original.end, false, emptyList()))
        assertEquals(InsertTextFormat.PlainText, plain.insertTextFormat)
        assertEquals(replacement, plain.textEdit.left.newText)
        assertEquals(Range(Position(0, prefix), Position(0, original.end)), plain.textEdit.left.range)

        val overlap = SourceEdit(SourceSpan(file, 3, SourceRange(prefix, prefix)), "import studio.render\n")
        assertNull(mapper.completion(item, document, target, original.end, true, listOf(overlap)))
        val inside = overlap.copy(span = SourceSpan(file, 3, SourceRange(prefix + 1, prefix + 1)))
        assertNull(mapper.completion(item, document, target, original.end, true, listOf(inside)))
        val after = overlap.copy(span = SourceSpan(file, 3, SourceRange(original.end, original.end)))
        val adjacent = checkNotNull(mapper.completion(item, document, target, original.end, true, listOf(after)))
        assertEquals(after.replacement, adjacent.additionalTextEdits.single().newText)
        val past = item.copy(edit = SourceEdit(span.copy(revision = 2), replacement))
        assertNull(mapper.completion(past, document, target, original.end, true, emptyList()))
    }

    @Test
    fun `preserves a catalogue insertion and rejects a conflicting or stale import`() {
        val file = root.resolve("StudioLight.sarga").toUri()
        val target =
            TargetRef(
                WorkspaceRef("studio", root.toUri(), 1),
                ":",
                "lighting",
                "sarga",
                "reviewed",
                SourceDialect.KOTLIN,
            )
        val documents = LspDocuments()
        val source = documents.open(file, 1, "package studio\n\nval action = ")
        val mapper = LspSourceMapping(documents)
        val offset = source.text.length
        val insertion = "ActiveCamera(origin, camera)"
        val declaration = "aurora.dreamiverse.sarga.authoring.blender.core.execution.BlenderScriptAction.ActiveCamera"
        val template =
            CompletionItem(declaration, "ActiveCamera", insertion, insertion, emptyList(), emptyList(), null, null)
        val importOffset = source.text.indexOf("val action")
        val importEdit =
            SourceEdit(SourceSpan(file, 1, SourceRange(importOffset, importOffset)), "import $declaration\n")
        val rendered = checkNotNull(mapper.completion(template, source, target, offset, true, listOf(importEdit)))
        assertEquals(InsertTextFormat.PlainText, rendered.insertTextFormat)
        assertEquals(insertion, rendered.insertText)
        assertEquals(importEdit.replacement, rendered.additionalTextEdits.single().newText)
        assertNull(rendered.textEdit)

        val competing = importEdit.copy(span = SourceSpan(file, 1, SourceRange(offset, offset)))
        assertNull(mapper.completion(template, source, target, offset, true, listOf(competing)))
        val old = importEdit.copy(span = importEdit.span.copy(revision = 0))
        assertNull(mapper.completion(template, source, target, offset, true, listOf(old)))
        assertNull(mapper.edit(importEdit.copy(span = importEdit.span.copy(revision = null)), source))
        val beforeImport = checkNotNull(mapper.completion(template, source, target, 0, true, listOf(importEdit)))
        assertEquals(insertion, beforeImport.insertText)
        val elsewhere = importEdit.copy(span = importEdit.span.copy(uri = root.resolve("OtherLight.sarga").toUri()))
        assertNull(mapper.edit(elsewhere, source))
        val outOfBounds = importEdit.copy(span = importEdit.span.copy(range = SourceRange(offset, offset + 1)))
        assertNull(mapper.edit(outOfBounds, source))
    }

    @Test
    fun `preserves native replacements when template tab stops cannot be applied`() {
        val file = root.resolve("CameraRig.sarga").toUri()
        val target =
            TargetRef(WorkspaceRef("studio", root.toUri(), 1), ":", "camera", "sarga", "reviewed", SourceDialect.KOTLIN)
        val documents = LspDocuments()
        val source = documents.open(file, 1, "BlenderCameraSchema()")
        val mapper = LspSourceMapping(documents)
        val insertion = "BlenderCameraSchema(registry, exactVersion)"
        val declaration = "aurora.dreamiverse.sarga.authoring.blender.core.camera.authoring.BlenderCameraSchema"
        val span = SourceSpan(file, 1, SourceRange(0, source.text.length))
        val registry = SourceRange(insertion.indexOf("registry"), insertion.indexOf(','))
        val template =
            CompletionItem(
                declaration,
                "BlenderCameraSchema",
                insertion,
                insertion,
                emptyList(),
                listOf(registry),
                null,
                null,
            )
        val replacement = template.copy(edit = SourceEdit(span, "BlenderCameraSchema(sceneRegistry, engineVersion)"))
        val explicit = checkNotNull(mapper.completion(replacement, source, target, 0, true, emptyList()))
        assertEquals(InsertTextFormat.PlainText, explicit.insertTextFormat)
        assertEquals(replacement.edit?.replacement, explicit.textEdit.left.newText)

        val duplicate = template.copy(placeholders = listOf(registry, registry))
        val beyond = template.copy(placeholders = listOf(SourceRange(registry.start, insertion.length + 1)))
        for (invalid in listOf(duplicate, beyond)) {
            val plain = checkNotNull(mapper.completion(invalid, source, target, 0, true, emptyList()))
            assertEquals(InsertTextFormat.PlainText, plain.insertTextFormat)
            assertEquals(insertion, plain.insertText)
        }
    }

    @Test
    fun `encodes only known single-line semantic ranges for the selected revision`() {
        val uri = root.resolve("Scene.sarga").toUri()
        val documents = LspDocuments()
        val document = documents.open(uri, 3, "view()\nring")
        val tokens =
            listOf(
                SourceMatch("ring", "property", SourceSpan(uri, 3, SourceRange(7, 11)), null),
                SourceMatch("view", "function", SourceSpan(uri, 3, SourceRange(0, 4)), null),
                SourceMatch("previous", "function", SourceSpan(uri, 2, SourceRange(0, 4)), null),
                SourceMatch("unsupported extension", "custom", SourceSpan(uri, 3, SourceRange(4, 6)), null),
                SourceMatch("overlap", "function", SourceSpan(uri, 3, SourceRange(2, 6)), null),
                SourceMatch("multiple lines", "function", SourceSpan(uri, 3, SourceRange(6, 8)), null),
                SourceMatch("empty", "property", SourceSpan(uri, 3, SourceRange(11, 11)), null),
                SourceMatch(
                    "another file",
                    "function",
                    SourceSpan(root.resolve("Other.sarga").toUri(), 3, SourceRange(0, 4)),
                    null,
                ),
            )
        val mapped = LspSourceMapping(documents).semantic(tokens, document, listOf("function", "property"))
        assertEquals(listOf(0, 0, 4, 0, 0, 1, 0, 4, 1, 0), mapped.data)
        assertEquals("3", mapped.resultId)
    }

    @Test
    fun `uses native semantic scopes only for SDK reported build roles`() {
        val uri = root.resolve("Studio.sarga").toUri()
        val document = LspDocuments()
        val source = document.open(uri, 7, "Ring Studio Delivery")
        val tokens =
            listOf(
                SourceMatch("Ring", "sarga.component", SourceSpan(uri, 7, SourceRange(0, 4)), null),
                SourceMatch("Studio", "sarga.assembly", SourceSpan(uri, 7, SourceRange(5, 11)), null),
                SourceMatch("Delivery", "sarga.pipeline", SourceSpan(uri, 7, SourceRange(12, 20)), null),
            )
        val encoded = LspSourceMapping(document).semantic(tokens, source, listOf("class", "struct", "namespace"))
        assertEquals(listOf(0, 0, 4, 0, 0, 0, 5, 6, 1, 0, 0, 7, 8, 2, 0), encoded.data)
        assertEquals("function", declaredRoleToken("function"))
    }

    @Test
    fun `negotiates native completion signature help and semantic tokens for a static client`() {
        val server = ServerCapabilities()
        val capabilities =
            TextDocumentClientCapabilities().apply {
                completion = CompletionCapabilities().apply { dynamicRegistration = false }
                signatureHelp = SignatureHelpCapabilities().apply { dynamicRegistration = false }
                semanticTokens = SemanticTokensCapabilities().apply { dynamicRegistration = false }
            }
        advertiseStaticAuthoring(server, capabilities)
        assertEquals(listOf("."), server.completionProvider.triggerCharacters)
        assertEquals(listOf("(", ","), server.signatureHelpProvider.triggerCharacters)
        assertEquals(SargaTextDocumentService.tokenTypes, server.semanticTokensProvider.legend.tokenTypes)
    }

    @Test
    fun `uses the compiler declaration extent and keeps the selected name inside it`() {
        val uri = root.resolve("Studio.sarga").toUri()
        val documents = LspDocuments()
        val opened = documents.open(uri, 5, "class Studio {\n    val lights = 4\n}")
        val name = SourceSpan(uri, 5, SourceRange(6, 12))
        val extent = SourceSpan(uri, 5, SourceRange(0, opened.text.length))
        val symbol = SourceMatch("Studio", "class", name, null, declaration = extent)
        val mapper = LspSourceMapping(documents)
        val outline = checkNotNull(mapper.outline(symbol, opened, SymbolKind.Class))
        assertEquals(Range(Position(0, 6), Position(0, 12)), outline.selectionRange)
        assertEquals(Range(Position(0, 0), Position(2, 1)), outline.range)
        val stale = symbol.copy(declaration = extent.copy(revision = 4))
        assertEquals(outline.selectionRange, mapper.outline(stale, opened, SymbolKind.Class)?.range)
        val detached = symbol.copy(source = name.copy(revision = 4))
        assertNull(mapper.outline(detached, opened, SymbolKind.Class))
    }

    @Test
    fun `rejects the whole formatting response if an edit crosses the reviewed selection`() {
        val uri = root.resolve("Studio.sarga").toUri()
        val documents = LspDocuments()
        val document = documents.open(uri, 5, "  studio(1)\n  publish()")
        val mapper = LspSourceMapping(documents)
        val selection = SourceRange(2, 11)
        val inside = SourceEdit(SourceSpan(uri, 5, SourceRange(9, 10)), "2")
        val outside = SourceEdit(SourceSpan(uri, 5, SourceRange(13, 14)), "")
        assertEquals(1, sourceRangeEdits(mapper, document, selection, listOf(inside)).size)
        assertTrue(sourceRangeEdits(mapper, document, selection, listOf(inside, outside)).isEmpty())
    }

    @Test
    fun `presents SDK signature parameters and ignores an invalid active index`() {
        val uri = root.resolve("Render.sarga").toUri()
        val source = SourceSpan(uri, 5, SourceRange(0, 11))
        val signature =
            SourceMatch(
                "renderStill(output, frame)",
                "signatureHelp",
                source,
                null,
                parameters = listOf("output", "frame"),
                activeParameter = 1,
            )
        val mapped = editorSignature(signature)
        assertEquals(listOf("output", "frame"), mapped.parameters.map { it.label.left })
        assertEquals(1, mapped.activeParameter)
        assertNull(editorSignature(signature.copy(activeParameter = 2)).activeParameter)
    }

    @Test
    fun `keeps an SDK declaration link only while its reviewed saved contents still match`() {
        val path = root.resolve("CourseProject.sarga")
        Files.writeString(path, "val courseProject = project")
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))
        val span = SourceSpan(path.toUri(), null, SourceRange(4, 17), digest)
        val workspace = root.toRealPath().toUri()
        val mapper = LspSourceMapping(LspDocuments())

        assertEquals(Range(Position(0, 4), Position(0, 17)), mapper.location(span, workspace)?.range)
        Files.writeString(path, "val anotherValue = project")
        assertNull(mapper.location(span, workspace))
    }

    @Test
    fun `checks saved locations and keeps diagnostics on the editor owned file`() {
        val studio = Files.createDirectory(root.resolve("studio")).toRealPath()
        val origin = Files.writeString(studio.resolve("Band.sarga"), "val ring = preview")
        val unrelated = Files.writeString(root.resolve("Notes.sarga"), "val draft = preview")
        val owned = SourceSpan(origin.toUri(), null, SourceRange(4, 8))
        val documents = LspDocuments()
        val mapper = LspSourceMapping(documents)
        assertEquals(Range(Position(0, 4), Position(0, 8)), mapper.location(owned, studio.toUri())?.range)
        assertNull(mapper.location(owned.copy(uri = unrelated.toUri()), studio.toUri()))
        assertNull(mapper.location(owned.copy(revision = 1), studio.toUri()))
        assertNull(mapper.location(owned.copy(uri = studio.toUri()), studio.toUri()))
        val unsaved = java.net.URI.create("untitled:StudioPreview.sarga")
        assertNull(mapper.location(owned.copy(uri = unsaved), studio.toUri()))
        assertNull(mapper.location(owned, unsaved))
        Files.delete(origin)
        assertNull(mapper.location(owned, studio.toUri()))

        val source = documents.open(origin.toUri(), 1, "val ring = preview")
        val authored = owned.copy(revision = 1)
        for ((severity, mapped) in mapOf(
            "warning" to DiagnosticSeverity.Warning,
            "hint" to DiagnosticSeverity.Hint,
            "notice" to DiagnosticSeverity.Information,
        )) {
            val diagnostic = Diagnostic("authoring.preview", severity, "Check the preview", authored, null, null)
            assertEquals(mapped, mapper.diagnostic(diagnostic, source)?.severity)
            assertNull(mapper.diagnostic(diagnostic.copy(authored = authored.copy(uri = unrelated.toUri())), source))
        }
    }

    @Test
    fun `maps alias edits to the exact editor buffer and rejects ambiguous or closed sources`() {
        val studio = Files.createDirectory(root.resolve("camera")).toRealPath()
        val linked = Files.createSymbolicLink(root.resolve("workspace-alias"), studio)
        val source = Files.writeString(studio.resolve("Lens.sarga"), "val power = 1").toUri()
        val alias = linked.resolve("Lens.sarga").toUri()
        val companion = studio.resolve("Rig.sarga").toUri()
        val documents = LspDocuments()
        val opened = documents.open(alias, 2, "val power = 2", source)
        val direct = documents.open(source, 1, "val power = 1")
        documents.open(companion, 3, "val rig = camera")
        val mapper = LspSourceMapping(documents)
        val selected = SourceSpan(source, 2, SourceRange(4, 9))
        val addition = SourceEdit(SourceSpan(companion, 3, SourceRange(4, 7)), "studioRig")
        val edits = listOf(SourceEdit(selected, "focalPower"), addition)
        assertNull(mapper.location(selected, studio.toUri()))
        assertNull(mapper.location(selected.copy(revision = null), studio.toUri(), opened))
        assertNull(mapper.authored(addition.span.copy(uri = studio.resolve("Other.sarga").toUri())))
        assertNull(mapper.location(selected, studio.toUri(), direct))
        assertEquals(alias.toString(), mapper.location(selected, studio.toUri(), opened)?.uri)
        val preview = checkNotNull(mapper.workspaceEdit(edits, opened))
        assertEquals(
            alias.toString(),
            preview.documentChanges
                .first()
                .left.textDocument.uri,
        )
        assertEquals(
            2,
            preview.documentChanges
                .first()
                .left.textDocument.version,
        )
        documents.close(companion)
        assertNull(mapper.workspaceEdit(edits, opened))
        documents.close(source)
        assertEquals(alias.toString(), mapper.location(selected, studio.toUri())?.uri)
    }

    @Test
    fun `publishes a current SDK diagnostic without a source range`() {
        val uri = root.resolve("CourseTarget.sarga").toUri()
        val documents = LspDocuments()
        val document = documents.open(uri, 9, "val courseTarget = editor")
        val mapper = LspSourceMapping(documents)
        val message = "The selected Sarga SDK could not answer."
        val diagnostic = Diagnostic("sdk.ide-request", "error", message, null, null, null)
        val mapped = checkNotNull(mapper.diagnostic(diagnostic, document))

        assertEquals(DiagnosticSeverity.Error, mapped.severity)
        assertEquals(diagnostic.code, mapped.code.left)
        assertEquals(diagnostic.message, mapped.message.left)
        assertEquals(Range(Position(0, 0), Position(0, 0)), mapped.range)
        val stale = diagnostic.copy(authored = SourceSpan(uri, 8, SourceRange(4, 16)))
        assertNull(mapper.diagnostic(stale, document))
    }
}
