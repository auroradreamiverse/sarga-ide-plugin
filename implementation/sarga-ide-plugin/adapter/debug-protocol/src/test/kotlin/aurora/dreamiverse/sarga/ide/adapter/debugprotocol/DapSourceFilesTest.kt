package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BreakpointUpdate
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
}
