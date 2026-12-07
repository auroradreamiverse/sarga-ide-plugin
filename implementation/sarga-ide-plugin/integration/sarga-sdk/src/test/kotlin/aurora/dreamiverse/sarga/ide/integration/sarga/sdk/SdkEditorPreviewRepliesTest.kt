package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditorActionSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Path

/** Replays native Material previews only for malformed or unpinned replies the compiler cannot emit. */
@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkEditorPreviewRepliesTest {
    @TempDir
    lateinit var root: Path

    private lateinit var replay: SdkRequestReplay
    private lateinit var primary: SourceSnapshot
    private lateinit var peer: SourceSnapshot

    @BeforeEach
    fun openTheRecordedMaterialOverlays() {
        replay = SdkRequestReplay(root, "main")
        replay.announceSession("recorded-material-editor")
        val project = replay.scope.root
        primary =
            SourceSnapshot(
                replay.target,
                project.resolve("Materials.sarga").toUri(),
                17,
                sdkIdeJson.readTree(fixture("materials-source.json")).sdkText("text"),
            )
        peer =
            SourceSnapshot(
                replay.target,
                project.resolve("MaterialDefaults.sarga").toUri(),
                23,
                fixture("MaterialDefaults.sarga"),
            )
    }

    @AfterEach
    fun closeWorkspaceSession() = replay.close()

    @Test
    fun routesReviewedEditsOnlyThroughTheSelectedSdkIdeEndpoint() {
        val offset = primary.text.indexOf("roughnessFallback")
        val query = SourceQuery(primary, "rename", offset, null, "roughnessDefault", null)
        replay.fail("editor.edits.preview", "STALE_DOCUMENT")
        val legacy =
            SdkConnection(
                Path.of(replay.target.sdk),
                replay.target.workspace,
                "legacy-sdk",
                setOf("compile"),
                emptySet(),
            )
        SdkBindings().use { bindings ->
            val scaffolding = SdkNativeScaffolds(bindings)
            legacy.use {
                val denied = assertInstanceOf<Result.Failure>(SdkProjectProvider(legacy, scaffolding).edit(query))
                assertEquals("sdk.unsupported", denied.diagnostics.single().code)
                assertEquals(0L, replay.requestCount())
            }

            val denied = assertInstanceOf<Result.Failure>(SdkProjectProvider(replay.channel, scaffolding).edit(query))
            assertEquals("STALE_DOCUMENT", denied.diagnostics.single().code)
            assertEquals(1L, replay.requestCount())
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["conflicting primary", "conflicting peer", "different workspace", "different graph"])
    fun rejectsMixedDocumentSnapshotsBeforeAnyEditorRequest(reason: String) {
        val peers =
            when (reason) {
                "conflicting primary" -> {
                    listOf(primary.copy(version = primary.version + 1), peer)
                }

                "conflicting peer" -> {
                    listOf(peer, peer.copy(text = peer.text + "fun changed() = 0.55\n"))
                }

                "different workspace" -> {
                    listOf(
                        peer.copy(target = peer.target.copy(workspace = peer.target.workspace.copy(revision = 2))),
                    )
                }

                else -> {
                    listOf(peer.copy(target = peer.target.copy(graphFingerprint = "another-material-graph")))
                }
            }
        val query = SourceQuery(primary, "format", null, null, null, null, relatedDocuments = peers)

        val edit = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))
        val navigation =
            assertInstanceOf<Result.Failure>(
                SdkEditorNavigation(replay.channel).navigate(query.copy(action = "workspaceSymbols")),
            )
        val analysis = assertInstanceOf<Result.Failure>(SdkEditorAnalysis(replay.channel).analyse(primary, peers))

        assertEquals("sdk.editor-edits", edit.diagnostics.single().code)
        assertEquals("sdk.editor-navigation", navigation.diagnostics.single().code)
        assertEquals("sdk.editor-analysis", analysis.diagnostics.single().code)
        val message = if (reason.startsWith("conflicting")) "one exact snapshot" else "selected Sarga target"
        assertTrue(
            listOf(edit, navigation, analysis).all {
                it.diagnostics
                    .single()
                    .message
                    .contains(message)
            },
        )
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "outside review",
            "wrong file revision",
            "wrong range revision",
            "wrong range URI",
            "wrong range type",
        ],
    )
    fun rejectsTheEntireMoveWhenAReturnedFileOrRangeIsNotPinned(reason: String) {
        val result = reply("move.json")
        val file =
            result.items("files").first { node ->
                node.sdkText("uri") == primary.uri.toASCIIString()
            } as ObjectNode
        val edit = file.items("edits").single() as ObjectNode
        val range = edit.required("range") as ObjectNode
        when (reason) {
            "outside review" -> {
                file.put(
                    "uri",
                    replay.scope.root
                        .resolve("UnreviewedMaterial.sarga")
                        .toUri()
                        .toASCIIString(),
                )
            }

            "wrong file revision" -> {
                file.put("originalRevision", "16")
            }

            "wrong range revision" -> {
                range.put("revision", "18")
            }

            "wrong range URI" -> {
                range.put("uri", peer.uri.toASCIIString())
            }

            "wrong range type" -> {
                edit.put("range", "not a UTF-16 range")
            }
        }
        replay.respond("editor.edits.preview", result)
        val target = Range(peer.text.length, peer.text.length)
        val destination = SourceSpan(peer.uri, peer.version, target)
        val selection = EditorActionSelection(symbolId = fixture("move-symbol.txt").trim(), destination = destination)
        val query =
            SourceQuery(primary, "move", null, span(primary, "roughnessFallback"), null, null, listOf(peer), selection)

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        val payload = replay.payload(0)
        val pin = payload.required("action").required("destination")
        assertEquals(peer.uri.toASCIIString(), sdkIdeText(pin, "uri"))
        assertEquals(peer.version.toString(), sdkIdeText(pin, "revision"))
        assertEquals(
            setOf(primary.version.toString(), peer.version.toString()),
            payload
                .items("documents")
                .map {
                    it.sdkText("revision")
                }.toSet(),
        )
    }

    @ParameterizedTest
    @ValueSource(strings = ["missing destination", "unopened destination", "stale destination", "unpinned destination"])
    fun refusesToMoveADefinitionToAnUnreviewedDestination(reason: String) {
        val point = Range(peer.text.length, peer.text.length)
        val destination =
            when (reason) {
                "missing destination" -> {
                    null
                }

                "unopened destination" -> {
                    SourceSpan(
                        replay.scope.root
                            .resolve("Other.sarga")
                            .toUri(),
                        peer.version,
                        point,
                    )
                }

                "stale destination" -> {
                    SourceSpan(peer.uri, peer.version - 1, point)
                }

                else -> {
                    SourceSpan(peer.uri, null, point)
                }
            }
        val selection = EditorActionSelection(symbolId = fixture("move-symbol.txt").trim(), destination = destination)
        val query =
            SourceQuery(primary, "move", null, span(primary, "roughnessFallback"), null, null, listOf(peer), selection)

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun refusesAnApprovedImportPreviewIfTheReplyChangesOrOmitsItsRevision(changed: Boolean) {
        val importSource =
            primary.copy(
                version = 31,
                text = "package example\nfun readAsset(): UnrealTargetSpec? = null\n",
            )
        val result = reply("imports.json")
        val reviewed = result.sdkText("previewRevision")
        if (changed) result.put("previewRevision", "changed-import-review") else result.remove("previewRevision")
        val query =
            imports(importSource).let {
                it.copy(actionSelection = checkNotNull(it.actionSelection).copy(reviewedPreviewRevision = reviewed))
            }
        replay.respond("editor.edits.preview", result)

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("The SDK returned a different reviewed import preview.", failure.diagnostics.single().message)
        assertEquals(reviewed, replay.payload(0).required("action").sdkText("reviewedPreviewRevision"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["no range", "null range", "foreign range", "stale range"])
    fun validatesTheLocationOfAnImportConflictWithoutLosingAnUnlocatedDiagnostic(reason: String) {
        val authored =
            """
            package example
            import java.nio.file.Path as UnrealTargetSpec
            fun readAsset(): UnrealTargetSpec? = null
            """.trimIndent()
        val conflict = primary.copy(version = 31, text = authored)
        val result = reply("import-conflict.json")
        val diagnostic = result.items("diagnostics").single() as ObjectNode
        val range = diagnostic.required("range") as ObjectNode
        when (reason) {
            "no range" -> diagnostic.remove("range")
            "null range" -> diagnostic.putNull("range")
            "foreign range" -> range.put("uri", peer.uri.toASCIIString())
            "stale range" -> range.put("revision", "30")
        }
        replay.respond("editor.edits.preview", result)

        val preview = SdkEditorEdits(replay.channel).preview(imports(conflict))

        if (reason == "no range" || reason == "null range") {
            val value = assertInstanceOf<EditPlan>(assertInstanceOf<Result.Success<*>>(preview).value)
            assertEquals("EDITOR_IMPORT_CONFLICT", value.diagnostics.single().code)
            assertNull(value.diagnostics.single().authored)
            assertTrue(value.changes.isEmpty())
        } else {
            assertEquals("sdk.editor-edits", assertInstanceOf<Result.Failure>(preview).diagnostics.single().code)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["wrong kind", "stale range", "wrong range URI"])
    fun refusesAnUnrelatedSymbolDescription(reason: String) {
        val call = peer.copy(text = "package example\nfun selectedMaterial(): String = materialPreview()\n")
        val result = reply("hover-call.json")
        val range = result.required("range") as ObjectNode
        when (reason) {
            "wrong kind" -> result.put("kind", "signature")
            "stale range" -> range.put("revision", "22")
            "wrong range URI" -> range.put("uri", primary.uri.toASCIIString())
        }
        replay.respond("editor.describe", result)
        val query = SourceQuery(call, "hover", span(call, "materialPreview").start, null, null, null, listOf(primary))

        val failure = assertInstanceOf<Result.Failure>(SdkEditorNavigation(replay.channel).navigate(query))

        assertEquals("sdk.editor-navigation", failure.diagnostics.single().code)
        assertEquals("hover", replay.payload(0).sdkText("kind"))
    }

    @Test
    fun projectsAnExplicitlyEmptyHoverAsAnEmptyPage() {
        val result = reply("hover-empty.json")
        result.putNull("selected")
        replay.respond("editor.describe", result)
        val query = SourceQuery(primary, "hover", primary.text.indexOf('\n') + 1, null, null, null)
        val preview = SdkEditorNavigation(replay.channel).navigate(query)

        assertTrue((preview as Result.Success).value.items.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(strings = ["unknown editor action", "missing hover cursor", "denied hover", "denied search"])
    fun preservesNavigationUnavailabilityWithoutSubstitutingAnUnrelatedQuery(reason: String) {
        val selected =
            when (reason) {
                "unknown editor action" -> SourceQuery(primary, "unsupportedNavigation", null, null, null, null)
                "missing hover cursor" -> SourceQuery(primary, "hover", null, null, null, null)
                "denied hover" -> SourceQuery(primary, "hover", 0, null, null, null)
                else -> SourceQuery(primary, "workspaceSymbols", null, null, "roughnessFallback", null)
            }
        if (reason == "denied hover") replay.fail("editor.describe", "EDITOR_SOURCE_STALE")
        if (reason == "denied search") replay.fail("editor.navigate", "EDITOR_SOURCE_STALE")

        val result = assertInstanceOf<Result.Failure>(SdkEditorNavigation(replay.channel).navigate(selected))

        val expected =
            when (reason) {
                "unknown editor action" -> "sdk.unsupported"
                "missing hover cursor" -> "sdk.editor-navigation"
                else -> "EDITOR_SOURCE_STALE"
            }
        assertEquals(expected, result.diagnostics.single().code)
        assertEquals(if (reason.startsWith("denied")) 1L else 0L, replay.requestCount())
    }

    @Test
    fun rejectsTheEditBeforeSendingACursorWithinAnEmoji() {
        val inside = primary.text.indexOf("🧪") + 1
        val query = SourceQuery(primary, "format", inside, null, null, null)

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        assertTrue(
            failure.diagnostics
                .single()
                .message
                .contains("UTF-16 surrogate pair"),
        )
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun refusesANativeEditThatWouldSplitAnEmoji() {
        val result = reply("rename.json")
        val range =
            result
                .items("files")
                .single()
                .items("edits")
                .first()
                .required("range") as ObjectNode
        val line = primary.text.lines()[6]
        (range.required("end") as ObjectNode).put("character", line.indexOf("🧪") + 1)
        replay.respond("editor.edits.preview", result)
        val query = SourceQuery(primary, "rename", span(primary, "description").start, null, "materialName", null)

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        assertTrue(
            failure.diagnostics
                .single()
                .message
                .contains("UTF-16 surrogate pair"),
        )
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "missing quick fix selection",
            "blank diagnostic identity",
            "missing extraction name",
            "missing inline scope",
            "duplicate member identities",
            "missing import identities",
            "blank import identity",
            "multiline completion import",
        ],
    )
    fun sendsOnlyAnExactSelectedSourceAction(reason: String) {
        val query = SourceQuery(primary, "quickFix", null, span(primary, "description"), null, null)
        val request =
            when (reason) {
                "missing quick fix selection" -> {
                    query
                }

                "blank diagnostic identity" -> {
                    query.copy(
                        actionSelection = EditorActionSelection(fixId = "selected-fix", diagnosticId = " "),
                    )
                }

                "missing extraction name" -> {
                    query.copy(
                        action = "extract",
                        actionSelection = EditorActionSelection(declarationKind = "variable"),
                    )
                }

                "missing inline scope" -> {
                    query.copy(
                        action = "inline",
                        actionSelection = EditorActionSelection(symbolId = fixture("move-symbol.txt").trim()),
                    )
                }

                "duplicate member identities" -> {
                    query.copy(
                        action = "generateMembers",
                        actionSelection =
                            EditorActionSelection(
                                typeSymbolId = "material-type",
                                memberIds = listOf("label", "label"),
                            ),
                    )
                }

                "missing import identities" -> {
                    query.copy(action = "addImports", actionSelection = EditorActionSelection())
                }

                "blank import identity" -> {
                    query.copy(
                        action = "addImports",
                        actionSelection = EditorActionSelection(exportIds = listOf(" ")),
                    )
                }

                else -> {
                    query.copy(
                        action = "completion.imports",
                        text =
                            """
                            aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec
                            aurora.dreamiverse.sarga.authoring.unreal.core.UnrealProjectApi
                            """.trimIndent(),
                    )
                }
            }

        val failure = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(request))

        assertEquals("sdk.editor-edits", failure.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    @Test
    fun preservesAnImportRejectionFromTheNativeCompletionAction() {
        val export = "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec"
        val query = SourceQuery(primary, "completion.imports", null, null, export, null)
        replay.fail("editor.edits.preview", "EDITOR_IMPORT_CONFLICT")

        val result = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("EDITOR_IMPORT_CONFLICT", result.diagnostics.single().code)
        val action = replay.payload(0).required("action")
        assertEquals("addImport", action.sdkText("kind"))
        assertEquals(export, action.sdkText("replacement"))
    }

    @Test
    fun refusesAnUnregisteredEditActionBeforeSendingTheAuthoredSource() {
        val query = SourceQuery(primary, "vendorEdit", null, null, null, null)

        val result = assertInstanceOf<Result.Failure>(SdkEditorEdits(replay.channel).preview(query))

        assertEquals("sdk.unsupported", result.diagnostics.single().code)
        assertEquals(0L, replay.requestCount())
    }

    private fun imports(source: SourceSnapshot): SourceQuery =
        SourceQuery(
            source,
            "addImports",
            null,
            span(source, "UnrealTargetSpec"),
            null,
            null,
            actionSelection =
                EditorActionSelection(
                    exportIds =
                        listOf("UnrealTargetSpec", "UnrealProjectApi").map {
                            "kotlin::authoring.unreal.core:type:aurora.dreamiverse.sarga.authoring.unreal.core.$it"
                        },
                ),
        )

    private fun span(
        source: SourceSnapshot,
        token: String,
    ): Range {
        val start = source.text.lastIndexOf(token)
        return Range(start, start + token.length)
    }

    private fun reply(name: String): ObjectNode =
        sdkIdeJson.readTree(
            fixture(name)
                .replace(
                    "file:///recorded/material-project/src/main/sarga/example/Materials.sarga",
                    primary.uri.toASCIIString(),
                ).replace(
                    "file:///recorded/material-project/src/main/sarga/example/MaterialDefaults.sarga",
                    peer.uri.toASCIIString(),
                ),
        ) as ObjectNode

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/sdk-editor-replies/$name")).bufferedReader().use { it.readText() }
}
