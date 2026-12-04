package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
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
        for (path in listOf(link, directory, project.resolve("deleted.sarga"))) {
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
    }
}
