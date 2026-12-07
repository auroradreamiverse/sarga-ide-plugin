package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunSession
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkRunReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.eclipse.lsp4j.CreateFile
import org.eclipse.lsp4j.DeleteFile
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.RenameFile
import org.eclipse.lsp4j.ResourceOperation
import org.eclipse.lsp4j.TextDocumentEdit
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.net.URI
import org.eclipse.lsp4j.Range as LspRange

internal class IntellijLaunchAndEditMatrixTest {
    private val workspace = WorkspaceRef("course", URI("file:///course/"), 9)
    private val target = TargetRef(workspace, ":course", "course", "sarga-main", "course-r9", SourceDialect.KOTLIN)
    private val packaged = destination("desktop-packaged", "macos", "desktop", "arm64", "unreal.game.archive")
    private val archive =
        ArtefactRef(workspace.root.resolve("build/Course"), "unreal.game.archive", "package-9", target, "Course", null)
    private val review =
        SdkRunReview("sdk", "session-9", target.sdk, target.graphFingerprint, "launch-9", "review-9", archive.identity)
    private val client = RunRef("client-run", archive, packaged.id, "client", "54", sdkReview = review)
    private val server = client.copy(id = "server-run", role = "server", processId = "55")
    private val before = RunRef("unmanaged", archive, packaged.id, "client", "56")
    private val request =
        LaunchRequest(
            target,
            archive,
            packaged.id,
            "development",
            ":course-play",
            null,
            listOf("headless"),
            listOf("client", "server"),
            true,
            ActionGrant(workspace, "run", true, archive.identity, "reviewed"),
        )

    @TestFactory
    fun onlyAUniqueManagedRoleInAnAdmittedRunningSessionCanBeAdopted(): List<DynamicTest> {
        val plan = LaunchPlan(request, packaged, archive, emptyList())
        val scenarios =
            listOf(
                Triple("one managed client", listOf(client, server, before), client),
                Triple("two managed clients", listOf(client, client.copy(id = "other", processId = "57")), null),
                Triple("only an unmanaged client", listOf(server, before), null),
                Triple("only a managed server", listOf(server), null),
                Triple("no roles in a partial snapshot", emptyList(), null),
            )
        return scenarios.flatMap { (label, roles, expected) ->
            listOf("ready", "unavailable", "starting", "exited", null).map { readiness ->
                DynamicTest.dynamicTest("$label when readiness is $readiness") {
                    val session =
                        RunSession("game-run", plan, roles, OperationPhase.RUNNING, emptyList(), readiness = readiness)
                    val selected = if (readiness == "ready" || readiness == "unavailable") expected else null
                    assertEquals(selected, session.debuggerRun("client"))
                }
            }
        } +
            OperationPhase.entries.filterNot { it == OperationPhase.RUNNING }.map { phase ->
                DynamicTest.dynamicTest("a ${phase.name.lowercase()} snapshot cannot supply a newly attachable role") {
                    val session =
                        RunSession("game-run", plan, listOf(client, server), phase, emptyList(), readiness = "ready")
                    assertNull(session.debuggerRun("client"))
                    assertNull(session.debuggerRun("server"))
                }
            }
    }

    @TestFactory
    fun packagedDesktopPreferenceKeepsAllOtherSdkDestinationsInOrder(): List<DynamicTest> {
        val local = destination("local-desktop", "jvm", "desktop", "any", "sarga-plan-archive")
        val editor = destination("desktop-editor-play", "macos", "editor", "arm64", "sarga.unreal.project")
        val android = destination("android:sarga-phone", "android", "emulator", "arm64", "unreal.game.archive")
        val windows = destination("pc:kutumba", "windows", "desktop", "x86_64", "unreal.game.archive")
        val original = listOf(local, editor, android, windows)
        val warning = Diagnostic("SIGNING_SOON", "warning", "Desktop signing expires soon.", null, null, null)
        val blocked =
            Diagnostic("DESKTOP_TOOLCHAIN", "error", "Register the requested desktop toolchain.", null, null, null)
        val choices =
            listOf(
                Triple("qualified", packaged, true),
                Triple("warning only", packaged.copy(prerequisites = listOf(warning)), true),
                Triple("error supersedes a warning", packaged.copy(prerequisites = listOf(warning, blocked)), false),
                Triple(
                    "case-insensitive severity",
                    packaged.copy(prerequisites = listOf(blocked.copy(severity = "ERROR"))),
                    false,
                ),
            )
        return choices.flatMap { (description, entry, movesFirst) ->
            listOf(0, 1, original.size).map { index ->
                DynamicTest.dynamicTest("$description desktop supplied at index $index") {
                    val input = original.toMutableList().apply { add(index, entry) }.toList()
                    val expected = if (movesFirst) listOf(entry) + original else input
                    assertEquals(expected, packagedDesktopFirst(input))
                    assertEquals(original, input.filter { it != entry })
                }
            }
        } +
            listOf(
                DynamicTest.dynamicTest("an unavailable desktop entry cannot hide a later qualified entry") {
                    val disabled = packaged.copy(prerequisites = listOf(blocked))
                    assertEquals(
                        listOf(packaged, local, disabled, android),
                        packagedDesktopFirst(listOf(local, disabled, android, packaged)),
                    )
                },
                DynamicTest.dynamicTest("native editor is never inferred as a packaged destination") {
                    assertEquals(original, packagedDesktopFirst(original))
                },
                DynamicTest.dynamicTest("no SDK destinations gives no fallback") {
                    assertEquals(emptyList<RunDestination>(), packagedDesktopFirst(emptyList()))
                },
            )
    }

    @TestFactory
    fun savedSourcePinRequiresTheSameTextAtTheSameColumn(): List<DynamicTest> {
        val source = workspace.root.resolve("src/main/sarga/Course.sarga")
        val line = "    entry(\"course-play\")"
        val initial = "val scene = course\n$line\n"
        val start = initial.indexOf("course-play")
        val pin = IntellijRunSourcePin.from(source, initial, Range(start, start + "course-play".length))
        val unchanged = pin.range
        val prefix = "// New scene tree\n"
        val cases =
            listOf(
                Triple("unchanged", initial, unchanged),
                Triple(
                    "revisions before the selection move the whole range",
                    prefix + initial,
                    Range(unchanged.start + prefix.length, unchanged.end + prefix.length),
                ),
                Triple(
                    "deleting the preceding declaration moves the selection back",
                    "$line\n",
                    Range(
                        line.indexOf("course-play"),
                        line.indexOf("course-play") + "course-play".length,
                    ),
                ),
                Triple(
                    "editing an unrelated line after the selection keeps the original range",
                    "$initial\nval menu = options",
                    unchanged,
                ),
                Triple("a matching declaration repeated twice is ambiguous", "$initial$line\n", null),
                Triple(
                    "same name with a different surrounding statement is stale",
                    initial.replace("entry(", "play("),
                    null,
                ),
                Triple("adding indentation to the exact line requires review", initial.replace(line, "  $line"), null),
                Triple(
                    "same column with a different native entry is stale",
                    initial.replace("course-play", "course-menu"),
                    null,
                ),
                Triple(
                    "whitespace within the reviewed range is stale",
                    initial.replace("course-play", "course play"),
                    null,
                ),
                Triple("entire authored selection removed", "val scene = course\n", null),
            )
        return cases.map { (name, text, expected) ->
            DynamicTest.dynamicTest(name) { assertEquals(expected, pin.restore(text)) }
        }
    }

    @TestFactory
    fun persistedArgumentArrayRoundTripsShellMetacharactersWithoutInterpretingThem(): List<DynamicTest> {
        val args =
            listOf(
                emptyList(),
                listOf(""),
                listOf(" leading", "trailing ", " "),
                listOf("two words", "a\tb", "line\nbreak"),
                listOf("an escaped \"quote\"", "a\\windows\\path"),
                listOf("--map=Beacon Course", "--log=/tmp/beacon.log"),
                listOf("कमरा", "房間", "🚪"),
                listOf("a;b", "a&b", "a|b", "a>b", "a<b"),
                listOf("42", "false", "null"),
            )
        val malformed =
            listOf(
                "null",
                "true",
                "42",
                "\"--map=Arrival\"",
                "{}",
                "[null]",
                "[true]",
                "[42]",
                "[{}]",
                "[[]]",
                "[\"--map\", 42]",
                "[\"--map\", null]",
                "[\"--map\"",
                "[\"map\"]{}",
            )
        return args.map { values ->
            DynamicTest.dynamicTest("JSON arguments ${wireJson.toJson(values)}") {
                assertEquals(values, parseRunArguments(wireJson.toJson(values)))
            }
        } +
            malformed.map { text ->
                DynamicTest.dynamicTest("reject non-string input $text") { assertNull(parseRunArguments(text)) }
            }
    }

    @TestFactory
    fun nativeLspCannotCombineUnreviewableResourceChangesWithVersionedEdits(): List<DynamicTest> {
        val uri = workspace.root.resolve("boards/Arrival.sarga").toString()
        val second = workspace.root.resolve("boards/ArrivalV2.sarga").toString()
        val text =
            TextDocumentEdit(
                VersionedTextDocumentIdentifier(uri, 9),
                listOf(TextEdit(LspRange(Position(1, 0), Position(1, 5)), "entry")),
            )
        return listOf(CreateFile(second), RenameFile(uri, second), DeleteFile(uri)).flatMap { resource ->
            listOf(false, true).map { leading ->
                DynamicTest.dynamicTest("${resource.kind} ${if (leading) "before" else "after"} a versioned edit") {
                    val changes: List<Either<TextDocumentEdit, ResourceOperation>> =
                        if (leading) {
                            listOf(Either.forRight(resource), Either.forLeft(text))
                        } else {
                            listOf(Either.forLeft(text), Either.forRight(resource))
                        }
                    val problem =
                        assertThrows(IllegalStateException::class.java) {
                            IntellijVersionedEdit.fromNative(WorkspaceEdit(changes))
                        }
                    assertEquals("Sarga returned a change outside the reviewable documents.", problem.message)
                }
            }
        }
    }

    private fun destination(
        id: String,
        platform: String,
        kind: String,
        abi: String,
        format: String,
    ) = RunDestination(
        id,
        platform,
        kind,
        "1",
        abi,
        CapabilitySet(emptySet(), emptyMap(), "registered"),
        launchFormats = listOf(format),
    )
}
