package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.eclipse.lsp4j.CallHierarchyIncomingCallsParams
import org.eclipse.lsp4j.CallHierarchyPrepareParams
import org.eclipse.lsp4j.Position
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijSourceActionsTest : IntellijSdkPlatformTestCase() {
    fun testOrganizeImportsReviewsTheExactRevisionAndKeepsTheUsedAlias() =
        withSources { studio, directory ->
            val source = open(directory.resolve("Review.sarga"))
            invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.NO) {
                assertTrue(it, it.contains("import java.io.File"))
            }
            assertEquals(REVIEW_SOURCE, source.editor.document.text)
            val stale =
                runCatching {
                    invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.YES) {
                        assertTrue(it, it.contains("import java.io.File"))
                        append(source.editor, "// newer editor contents\n")
                    }
                }
            val failure = checkNotNull(stale.exceptionOrNull()?.message)
            assertTrue(
                failure.contains("changed") || failure.contains("current document") ||
                    failure.contains("STALE_DOCUMENT"),
            )
            assertTrue(
                source.editor.document.text
                    .contains("import java.io.File"),
            )
            assertTrue(
                source.editor.document.text
                    .endsWith("// newer editor contents\n"),
            )

            invoke(source, studio, IntellijSourceAction.ORGANIZE_IMPORTS, Messages.YES) {
                assertTrue(it, it.contains("import java.io.File"))
                assertFalse(it.contains("Before: import java.net.URI as Url"))
            }
            assertFalse(
                source.editor.document.text
                    .contains("import java.io.File"),
            )
            assertTrue(
                source.editor.document.text
                    .contains("import java.net.URI as Url"),
            )
            assertEquals(REVIEW_SOURCE, Files.readString(source.file.toNioPath()))
        }

    fun testNativeLspRetainsEveryCallSiteIncludingAnUnsavedCaller() =
        withSources { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            append(peer.editor, "fun unsavedShade() = reviewShade()\n")
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "reviewShade")
            awaitContext(source, studio, IntellijSourceAction.CALL_HIERARCHY)
            val calls =
                interact {
                    val client = requests.client()
                    val document = client.getDocumentIdentifier(source.file)
                    val declaration = CallHierarchyPrepareParams(document, Position(5, 5))
                    val item =
                        client
                            .sendRequest {
                                it.textDocumentService.prepareCallHierarchy(
                                    declaration,
                                )
                            }.orEmpty()
                            .single()
                    client
                        .sendRequest {
                            it.textDocumentService.callHierarchyIncomingCalls(
                                CallHierarchyIncomingCallsParams(item),
                            )
                        }.orEmpty()
                }
            val byName = calls.associateBy { it.from.name }
            val repeated = checkNotNull(byName["sameFileShades"])
            val unsaved = checkNotNull(byName["unsavedShade"])
            assertEquals(source.file.toNioPath(), Path.of(java.net.URI(repeated.from.uri)))
            assertEquals(listOf(Position(6, 23), Position(6, 39)), repeated.fromRanges.map { it.start })
            assertEquals(peer.file.toNioPath(), Path.of(java.net.URI(unsaved.from.uri)))
            assertEquals(listOf(Position(2, 21)), unsaved.fromRanges.map { it.start })
            assertEquals(PEER_SOURCE, Files.readString(peer.file.toNioPath()))
        }

    fun testRenameReviewsBothOpenFilesAndAppliesAnUnsavedCrossFileEditTogether() =
        withSources { studio, directory ->
            val peer = open(directory.resolve("Peer.sarga"))
            append(peer.editor, "fun unsavedShade() = reviewShade()\n")
            val source = open(directory.resolve("Review.sarga"))
            moveCaret(source.editor, "reviewShade")
            val input = TestDialogManager.setTestInputDialog { "toneShade" }
            try {
                invoke(source, studio, IntellijSourceAction.RENAME, Messages.NO) {
                    assertTrue(it.contains("Review.sarga"))
                    assertTrue(it.contains("Peer.sarga"))
                }
                assertTrue(
                    source.editor.document.text
                        .contains("fun reviewShade()"),
                )
                assertTrue(
                    peer.editor.document.text
                        .contains("fun unsavedShade() = reviewShade()"),
                )
                invoke(source, studio, IntellijSourceAction.RENAME, Messages.YES) {
                    assertTrue(it.contains("After: toneShade"))
                }
                assertTrue(
                    source.editor.document.text
                        .contains("fun toneShade()"),
                )
                assertTrue(
                    peer.editor.document.text
                        .contains("fun unsavedShade() = toneShade()"),
                )
                assertEquals(REVIEW_SOURCE, Files.readString(source.file.toNioPath()))
                assertEquals(PEER_SOURCE, Files.readString(peer.file.toNioPath()))
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
        }

    fun testJavaSourceDoesNotOfferOrganizeImports() =
        withSources(SourceDialect.JAVA) { studio, directory ->
            val source = open(directory.resolve("GearPreview.sarga"))
            val (_, context) = awaitContext(source, studio, IntellijSourceAction.DEFINITION)
            val organize = context.actions.single { it.id == IntellijSourceAction.ORGANIZE_IMPORTS.id }
            assertTrue(organize.diagnostic != null || organize.candidates.all { it.diagnostic != null })
            assertEquals(JAVA_SOURCE, source.editor.document.text)
        }

    fun testExtractInlineAndMemberGenerationUseReviewedSdkChanges() =
        withSources { studio, directory ->
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "3 + 4")
            select("Extract Sarga Declaration") { choices -> choices.single { it == "Variable" } }
            val input = TestDialogManager.setTestInputDialog { "totalHeat" }
            try {
                invoke(source, studio, IntellijSourceAction.EXTRACT, Messages.YES) {
                    assertTrue(it.contains("totalHeat"))
                }
            } finally {
                TestDialogManager.setTestInputDialog(input)
            }
            assertTrue(
                source.editor.document.text
                    .contains("return totalHeat"),
            )
            selectText(source.editor, "radius", last = true)
            select("Inline Sarga Symbol") { choices -> choices.single { it == "All uses in scope" } }
            invoke(source, studio, IntellijSourceAction.INLINE, Messages.YES) {
                assertTrue(it.contains("studio"))
            }
            assertTrue(
                source.editor.document.text
                    .contains("return (\"studio\" as kotlin.String)"),
            )
            assertEquals(REFACTOR_SOURCE, Files.readString(source.file.toNioPath()))

            val members = open(directory.resolve("Members.sarga"))
            selectText(members.editor, "DefaultLighting")
            select("Generate Sarga Members") { choices -> choices.single { it.contains("shade") } }
            invoke(members, studio, IntellijSourceAction.GENERATE_MEMBERS, Messages.YES) {
                assertTrue(it.contains("override fun shade"))
            }
            assertTrue(
                members.editor.document.text
                    .contains("override fun shade(): Int"),
            )
        }

    fun testMoveReviewsTheDestinationAlongsideTheOrigin() =
        withSources { studio, directory ->
            val destination = open(directory.resolve("Destination.sarga"))
            val source = open(directory.resolve("Refactor.sarga"))
            selectText(source.editor, "movableShade")
            select("Move Sarga Declaration") { choices -> choices.single { it.endsWith("/Destination.sarga") } }
            invoke(source, studio, IntellijSourceAction.MOVE, Messages.YES) {
                assertTrue(it.contains("Refactor.sarga"))
                assertTrue(it.contains("Destination.sarga"))
            }
            assertFalse(
                source.editor.document.text
                    .contains("movableShade"),
            )
            assertTrue(
                destination.editor.document.text
                    .contains("private fun movableShade() = 9"),
            )
            assertEquals(DESTINATION_SOURCE, Files.readString(destination.file.toNioPath()))
        }

    private fun invoke(
        source: OpenSource,
        studio: ProjectSnapshot,
        action: IntellijSourceAction,
        answer: Int,
        review: (String) -> Unit,
    ) {
        val (anchor) = awaitContext(source, studio, action)
        var approvals = 0
        val previous =
            TestDialogManager.setTestDialog { detail ->
                review(detail)
                approvals++
                answer
            }
        try {
            interact { project.service<IntellijMenuContext>().invoke(anchor, action.id) }
            assertEquals(1, approvals)
        } finally {
            TestDialogManager.setTestDialog(previous)
        }
    }

    private fun awaitContext(
        source: OpenSource,
        studio: ProjectSnapshot,
        action: IntellijSourceAction,
    ): Pair<IntellijActionAnchor, IntellijActionContext> {
        val editor = source.editor
        val snapshot =
            IntellijActionSource(
                editor.document,
                editor.document.modificationStamp,
                editor.selectedRange(),
                editor.caretModel.offset,
            )
        val anchor = IntellijActionAnchor(source.file, null, studio.workspace, snapshot)
        return interact {
            withTimeout(20_000) {
                var context: IntellijActionContext? = null
                while (context?.actions?.none { it.id == action.id && it.candidates.isNotEmpty() } != false) {
                    context = runCatching { requests.actionContext(checkNotNull(anchor.request(requests))) }.getOrNull()
                    if (context?.actions?.any { it.id == action.id && it.candidates.isNotEmpty() } != true) delay(50)
                }
                anchor to checkNotNull(context)
            }
        }
    }

    private fun withSources(
        dialect: SourceDialect = SourceDialect.KOTLIN,
        verify: (ProjectSnapshot, Path) -> Unit,
    ) {
        assertTrue(GraphicsEnvironment.isHeadless())
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-source-actions-").toRealPath()
        try {
            val studio =
                if (dialect == SourceDialect.JAVA) {
                    openJavaWorkspace(scratch)
                } else {
                    interact { seedPreviewStudio(requests, scratch) }
                }
            val root = Path.of(studio.workspace.root)
            val directory = root.resolve("src/main/sarga/example")
            if (dialect == SourceDialect.KOTLIN) {
                Files.writeString(directory.resolve("Review.sarga"), REVIEW_SOURCE)
                Files.writeString(directory.resolve("Peer.sarga"), PEER_SOURCE)
                Files.writeString(directory.resolve("Refactor.sarga"), REFACTOR_SOURCE)
                Files.writeString(directory.resolve("Destination.sarga"), DESTINATION_SOURCE)
                Files.writeString(directory.resolve("Members.sarga"), MEMBERS_SOURCE)
            } else {
                Files.writeString(directory.resolve("GearPreview.sarga"), JAVA_SOURCE)
            }
            val folder = checkNotNull(VfsUtil.findFile(root, true))
            ModuleRootModificationUtil.addContentRoot(module, folder)
            try {
                verify(studio, directory)
            } finally {
                val editors = FileEditorManager.getInstance(project)
                editors.openFiles.filter { it.toNioPath().startsWith(root) }.forEach(editors::closeFile)
                ModuleRootModificationUtil.updateModel(module) { model ->
                    model.contentEntries.firstOrNull { it.file == folder }?.let(model::removeContentEntry)
                }
            }
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    private fun openJavaWorkspace(root: Path): ProjectSnapshot {
        Files.createDirectories(root.resolve("src/main/sarga/example"))
        Files.createDirectories(root.resolve("src/main/kotlin"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"gear-preview\"\n")
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=java\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "java",
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.GearPreview",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
        return interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
    }

    private fun open(path: Path): OpenSource {
        val file = checkNotNull(VfsUtil.findFile(path, true))
        val editors = FileEditorManager.getInstance(project)
        return OpenSource(file, checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file, 0), true)))
    }

    private fun append(
        editor: Editor,
        text: String,
    ) {
        WriteCommandAction.runWriteCommandAction(
            project,
        ) { editor.document.insertString(editor.document.textLength, text) }
    }

    private fun moveCaret(
        editor: Editor,
        symbol: String,
    ) = editor.caretModel.moveToOffset(editor.document.text.indexOf(symbol) + 1)

    private fun selectText(
        editor: Editor,
        snippet: String,
        last: Boolean = false,
    ) {
        val text = editor.document.text
        val start = if (last) text.lastIndexOf(snippet) else text.indexOf(snippet)
        assertTrue(start >= 0)
        editor.caretModel.moveToOffset(start)
        editor.selectionModel.setSelection(start, start + snippet.length)
    }

    private data class OpenSource(
        val file: VirtualFile,
        val editor: Editor,
    )

    private companion object {
        val REVIEW_SOURCE =
            """
            package example
            import java.io.File
            import java.net.URI as Url
            import java.time.Instant
            fun label(input: Url) = "${'$'}input at ${'$'}{Instant.EPOCH}"
            fun reviewShade() = 1
            fun sameFileShades() = reviewShade() + reviewShade()
            """.trimIndent() + "\n"
        const val PEER_SOURCE = "package example\nfun peerShade() = reviewShade()\n"
        const val JAVA_SOURCE = "package example;\nimport java.io.File;\npublic class GearPreview {}\n"
        val REFACTOR_SOURCE =
            """
            package example
            fun heat(): Int {
                return 3 + 4
            }
            private fun movableShade() = 9
            fun angled(): String {
                val radius = "studio"
                return radius
            }
            """.trimIndent() + "\n"
        const val DESTINATION_SOURCE = "package example\nfun destinationAnchor() = 2\n"
        const val MEMBERS_SOURCE =
            "package example\ninterface Lighting { fun shade(): Int }\nclass DefaultLighting : Lighting {\n}\n"
    }
}
