package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSourceMapping
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import org.eclipse.lsp4j.debug.InitializeRequestArguments
import org.eclipse.lsp4j.debug.SetBreakpointsArguments
import org.eclipse.lsp4j.debug.Source
import org.eclipse.lsp4j.debug.SourceBreakpoint
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class DapSourceFilesTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `replaces breakpoints for one source fingerprint and reports unsupported positions`() {
        val source = Files.writeString(root.resolve("Collision.sarga"), "name(\"🎮\")\r\nstep()\r\n").toRealPath()
        val pins = mutableListOf<BreakpointUpdate>()
        val files = DapSourceFiles(root.toUri(), InitializeRequestArguments().apply {
            pathFormat = "uri"
            linesStartAt1 = false
            columnsStartAt1 = false
        })
        val request = SetBreakpointsArguments().apply {
            this.source = Source().apply { path = source.toUri().toString() }
            breakpoints = arrayOf(
                SourceBreakpoint().apply { line = 1; column = 2; hitCondition = "2" },
                SourceBreakpoint().apply { line = 0; column = 7 },
                SourceBreakpoint().apply { line = 1; column = 4; logMessage = "late update" },
            )
        }
        val adapter = DapBreakpoints(files)
        val apply = { update: BreakpointUpdate ->
            pins.add(update)
            update.breakpoints.map { BreakpointBinding(it, "bound", it.location, null) }
        }
        val capabilities = setOf("breakpoints.replace", "breakpoints.hit-count")
        val results = adapter.apply(request, capabilities, apply)
        assertEquals(listOf(true, false, false), results.map { it.isVerified })
        val sent = pins.single()
        val bytes = Files.readAllBytes(source)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        assertEquals(source.toUri(), sent.source)
        assertEquals(hash, sent.sourceFingerprint)
        assertEquals(2, sent.breakpoints.single().hitCount)
        val mapped = files.coordinates(sent.breakpoints.single().location)
        assertEquals(DapPosition(1, 2), mapped?.from)

        request.breakpoints = emptyArray()
        assertTrue(adapter.apply(request, capabilities, apply).isEmpty())
        assertTrue(pins.last().breakpoints.isEmpty())
        assertEquals(2, pins.size)
        assertNull(files.breakpointSource(Source().apply { path = "relative.sarga" }))
        Files.writeString(source, "saved a newer revision")
        assertNull(files.coordinates(sent.breakpoints.single().location))
    }

    @Test
    fun `keeps the authored gutter line when the provider supplies only a native binding`() {
        val source = Files.writeString(root.resolve("Beacon.sarga"), "moveBeacon()")
        val native = Files.writeString(root.resolve("Beacon.cpp"), "void moveBeacon() {}")
        val adapter = DapBreakpoints(DapSourceFiles(root.toUri(), InitializeRequestArguments()))
        val request =
            SetBreakpointsArguments().apply {
                this.source = Source().apply { path = source.toString() }
                lines = intArrayOf(1)
            }
        val point = SourceSpan(native.toUri(), null, Range(0, 0))

        val binding =
            adapter
                .apply(request, setOf("breakpoints.replace")) {
                    listOf(BreakpointBinding(it.breakpoints.single(), "bound", point, null))
                }.single()

        assertTrue(binding.isVerified)
        assertEquals(source.toString(), binding.source.path)
        assertEquals(1, binding.line)
        assertTrue(binding.message.contains("Authored source mapping is unavailable"))
    }

    @Test
    fun `keeps a breakpoint unverified when a save races the SDK binding reply`() {
        val source = Files.writeString(root.resolve("Beacon.sarga"), "moveBeacon()")
        val adapter = DapBreakpoints(DapSourceFiles(root.toUri(), InitializeRequestArguments()))
        val request =
            SetBreakpointsArguments().apply {
                this.source = Source().apply { path = source.toString() }
                lines = intArrayOf(1)
            }
        val binding =
            adapter
                .apply(request, setOf("breakpoints.replace")) {
                    Files.writeString(source, "resetBeacon()")
                    val original = it.breakpoints.single()
                    listOf(BreakpointBinding(original, "bound", original.location, null))
                }.single()

        assertFalse(binding.isVerified)
        assertTrue(binding.message.contains("changed while the SDK was binding"))
    }

    @Test
    fun `rejects a saved source that changed after selecting the reviewed build`() {
        val source = Files.writeString(root.resolve("Beacon.sarga"), "moveBeacon()").toRealPath()
        val files = DapSourceFiles(root.toUri(), InitializeRequestArguments())
        val wireSource = Source().apply { path = source.toString() }
        val pin = checkNotNull(files.breakpointSource(wireSource)?.span(1, null))
        val adapter = DapBreakpoints(files, pin)
        val request =
            SetBreakpointsArguments().apply {
                this.source = wireSource
                lines = intArrayOf(1)
            }
        Files.writeString(source, "resetBeacon()")
        val binding =
            adapter
                .apply(request, setOf("breakpoints.replace")) {
                    error("Changed source must reach a fresh Debug review before binding.")
                }.single()
        assertFalse(binding.isVerified)
        assertTrue(binding.message.contains("changed after Debug review"))
    }

    @Test
    fun `keeps an edited source unverified until the saved build can be checked`() {
        val source = Files.writeString(root.resolve("Play.sarga"), "run()")
        val adapter = DapBreakpoints(DapSourceFiles(root.toUri(), InitializeRequestArguments()))
        val request = SetBreakpointsArguments().apply {
            this.source = Source().apply { path = source.toString() }
            breakpoints = arrayOf(SourceBreakpoint().apply { line = 1 })
            sourceModified = true
        }
        val result = adapter.apply(request, setOf("breakpoints.replace")) {
            error("An edited source must not update native breakpoint bindings.")
        }.single()
        assertFalse(result.isVerified)
        assertTrue(result.message.contains("Save the source"))
    }

    @Test
    fun rejectsForeignAndUnsavedSourcesBeforeNativeBreakpointReplacement() {
        val project = Files.createDirectory(root.resolve("course"))
        val foreign = Files.writeString(root.resolve("OtherCourse.sarga"), "startPractice()")
        val link = Files.createSymbolicLink(project.resolve("LinkedCourse.sarga"), foreign)
        val authored = Files.writeString(project.resolve("PracticeCourse.sarga"), "startPractice()")
        val directory = Files.createDirectory(project.resolve("src"))
        val files = DapSourceFiles(project.toUri(), InitializeRequestArguments())
        val adapter = DapBreakpoints(files)
        val request =
            SetBreakpointsArguments().apply {
                source = Source()
                lines = intArrayOf(1)
            }
        for (path in listOf(link, directory, project.resolve("deleted.sarga"), Path.of("PracticeCourse.sarga"))) {
            request.source.path = path.toString()
            val breakpoint =
                adapter
                    .apply(request, setOf("breakpoints.replace")) {
                        error("Only an existing saved file in the project may replace breakpoints.")
                    }.single()
            assertFalse(breakpoint.isVerified)
            assertTrue(breakpoint.message.contains("saved source file"))
        }
        request.source.path = authored.toString()
        val unsupported =
            adapter
                .apply(request, emptySet()) {
                    error("The SDK did not advertise breakpoint replacement.")
                }.single()
        assertFalse(unsupported.isVerified)
        assertTrue(unsupported.message.contains("cannot replace"))
        request.lines = null
        assertTrue(adapter.apply(request, emptySet()) { error("There are no breakpoints.") }.isEmpty())
    }

    @Test
    fun mapsOnlyPositionsThatBelongToTheSavedSourceBytes() {
        val text = "shot(\"🎮\")\rpreview()\r\n"
        val file = Files.writeString(root.resolve("Preview.sarga"), text)
        val files = DapSourceFiles(root.toUri(), InitializeRequestArguments())
        val saved = checkNotNull(files.breakpointSource(Source().apply { path = file.toString() }))
        assertEquals(0, saved.span(1, null)?.range?.start)
        assertEquals(text.indexOf("preview"), saved.span(2, 1)?.range?.start)
        assertEquals(DapPosition(3, 1), saved.position(text.length))
        assertNull(saved.span(0, 1))
        assertNull(saved.span(1, 0))
        assertNull(saved.span(4, 1))
        assertNull(saved.span(1, 30))
        assertNull(saved.position(text.indexOf('\n')))
        assertNull(saved.position(-1))

        val seen = SourceSpan(file.toUri(), null, Range(0, 4), saved.fingerprint)
        assertEquals(file.toRealPath().toString(), files.coordinates(seen)?.source?.path)
        assertNull(files.coordinates(seen.copy(uri = URI.create("untitled:Preview.sarga"))))
        assertNull(files.coordinates(seen.copy(uri = root.toUri())))
        val emoji = text.indexOf("🎮")
        val split = emoji + 1
        assertNull(files.coordinates(seen.copy(range = Range(split, split))))
        assertNull(files.coordinates(seen.copy(range = Range(0, text.length + 1))))

        val trailingReturn = Files.writeString(root.resolve("Course Preview.sarga"), "startPractice()\r")
        val uriEditor = DapSourceFiles(root.toUri(), InitializeRequestArguments().apply { pathFormat = "uri" })
        val selected =
            checkNotNull(uriEditor.breakpointSource(Source().apply { path = trailingReturn.toUri().toString() }))
        assertEquals(DapPosition(2, 1), selected.position("startPractice()\r".length))
        val span = checkNotNull(selected.span(1, 1)).copy(contentDigest = null)
        assertEquals(trailingReturn.toRealPath().toUri().toString(), uriEditor.coordinates(span)?.source?.path)
    }

    @Test
    fun reportsTheProviderBindingOnlyWhenItsSavedSourceCanBeResolved() {
        val text = "beginPractice()\nresolveContact()\nreviewLanding()\nsaveReplay()\n"
        val file = Files.writeString(root.resolve("PracticeCourse.sarga"), text)
        val native = Files.writeString(root.resolve("GeneratedCourse.cpp"), "void OnContact();\n")
        val adapter = DapBreakpoints(DapSourceFiles(root.toUri(), InitializeRequestArguments()))
        val request = courseBreakpoints(file)
        // This provider reply is exercised here because the available Blender debugger is observe-only.
        val capabilities = setOf("breakpoints.replace", "breakpoints.hit-count", "breakpoints.log")
        val response =
            adapter.apply(request, capabilities) { sent ->
                val (contact, landing, replay) = sent.breakpoints
                assertEquals("Contact at {contactDepth}", contact.logMessage)
                val authoredEnd = text.indexOf('(', contact.location.range.start)
                val authored = contact.location.copy(range = Range(contact.location.range.start, authoredEnd))
                val generated = SourceSpan(native.toUri(), null, Range(5, 14))
                val mapping = DebugSourceMapping("reviewed-course-build", generated, authored)
                val pending =
                    Diagnostic("breakpoint.waiting", "info", "Replay input is still loading.", null, null, null)
                listOf(
                    BreakpointBinding(contact, "bound", generated, null, mapping = mapping),
                    BreakpointBinding(
                        landing,
                        "bound",
                        null,
                        null,
                        authored = landing.location.copy(contentDigest = "older"),
                    ),
                    BreakpointBinding(replay, "pending", null, pending),
                )
            }
        assertEquals(listOf(false, false, false, true, false, false), response.map { it.isVerified })
        assertTrue(response[0].message.contains("positive integer"))
        assertTrue(response[1].message.contains("Conditional breakpoints are unavailable"))
        assertTrue(response[2].message.contains("typed SDK binding"))
        val bound = response[3]
        assertEquals(file.toRealPath().toString(), bound.source?.path)
        assertEquals(2, bound.line)
        assertEquals(2, bound.column)
        assertEquals(2, bound.endLine)
        assertEquals(15, bound.endColumn)
        assertEquals("The SDK binding has no current source mapping.", response[4].message)
        assertEquals("Replay input is still loading.", response[5].message)
    }

    @Test
    fun keepsTheEmptyFirstLineAndRejectsMappingsToMissingFiles() {
        val source = Files.writeString(root.resolve("Course.sarga"), "\nstartPractice()\n")
        val files = DapSourceFiles(root.toUri(), InitializeRequestArguments())
        val saved = checkNotNull(files.breakpointSource(Source().apply { path = source.toString() }))
        assertEquals(DapPosition(1, 1), saved.position(0))
        assertNull(saved.span(1, 2))
        assertEquals(1, saved.span(2, 1)?.range?.start)
        val missing = root.resolve("RemovedCourse.cpp").toUri()
        assertNull(files.coordinates(SourceSpan(missing, null, Range(0, 0))))
    }

    @Test
    fun requiresCoordinatesEvenWhenANativeBindingSaysItIsBound() {
        val source = Files.writeString(root.resolve("Course.sarga"), "startPractice()\nreviewLanding()\n")
        val request =
            SetBreakpointsArguments().apply {
                this.source = Source().apply { path = source.toString() }
                lines = intArrayOf(1, 2)
            }
        val adapter = DapBreakpoints(DapSourceFiles(root.toUri(), InitializeRequestArguments()))
        val verified =
            adapter.apply(request, setOf("breakpoints.replace")) { update ->
                val (first, second) = update.breakpoints
                val note = Diagnostic("breakpoint.lowered", "info", "Bound at the generated call.", null, null, null)
                listOf(
                    BreakpointBinding(first, "bound", null, null),
                    BreakpointBinding(second, "bound", second.location, note),
                )
            }
        assertFalse(verified[0].isVerified)
        assertTrue(verified[1].isVerified)
        assertEquals("Bound at the generated call.", verified[1].message)
        assertEquals(2, verified[1].line)
    }
}

private fun courseBreakpoints(file: Path): SetBreakpointsArguments =
    SetBreakpointsArguments().apply {
        source = Source().apply { path = file.toString() }
        breakpoints =
            arrayOf(
                SourceBreakpoint().apply {
                    line = 1
                    hitCondition = "0"
                },
                SourceBreakpoint().apply {
                    line = 1
                    condition = "contactDepth > 0.1"
                },
                SourceBreakpoint().apply {
                    line = 1
                    mode = "thread-restricted"
                },
                SourceBreakpoint().apply {
                    line = 2
                    column = 2
                    logMessage = "Contact at {contactDepth}"
                },
                SourceBreakpoint().apply {
                    line = 3
                    column = 1
                },
                SourceBreakpoint().apply {
                    line = 4
                    column = 1
                },
            )
    }
