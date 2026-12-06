package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI

class IntellijRunEntryTest {
    private val file = URI("file:///course/src/main/sarga/Course.sarga")
    private val declaration = "    main(name = \"course-play\")"
    private val source = "plan {\n$declaration\n}"
    private val offset = source.indexOf("course-play")
    private val range = Range(offset, offset + "course-play".length)
    private val pin = IntellijRunSourcePin.from(file, source, range)
    private val build =
        IntellijEntryBuild("unreal-package-course", "editor", "macos", "arm64", "local", "unreal-editor")
    private val entry =
        IntellijRunEntry(
            URI("file:///course/"),
            ":course",
            "course",
            ":course-play",
            IntellijEntryFamily.GAME,
            "editor",
            build,
            pin,
        )

    @Test
    fun `an unchanged source keeps the exact range and inserted lines relocate it`() {
        assertEquals(range, pin.restore(source))
        val prefix = "// Heading\n"
        assertEquals(
            Range(range.start + prefix.length, range.end + prefix.length),
            pin.restore(prefix + source),
        )
        val caret = IntellijRunSourcePin.from(file, source, Range(offset, offset))
        assertEquals(Range(offset + prefix.length, offset + prefix.length), caret.restore(prefix + source))
    }

    @Test
    fun `changed or ambiguous saved source cannot reopen a pinned launch`() {
        assertNull(pin.restore(""))
        assertNull(pin.restore(source.replace("course-play", "course-server")))
        assertNull(pin.restore("plan {\n$declaration\n$declaration\n}"))
        assertThrows(IllegalArgumentException::class.java) {
            IntellijRunSourcePin.from(file, source, Range(0, source.length + 1))
        }
    }

    @Test
    fun `a launch reopens only for its root target role and compatible build`() {
        assertTrue(entry.matches(entry, "editor"))
        assertTrue(entry.matches(entry.copy(build = null), null))
        assertTrue(entry.matches(entry.copy(role = null), "editor"))
        assertTrue(entry.matches(entry.copy(build = build.copy(toolchain = "renewed-profile")), "editor"))
        listOf(
            entry.copy(root = URI("file:///another-course/")),
            entry.copy(module = ":tools"),
            entry.copy(target = "production"),
            entry.copy(entry = ":course-dedicated"),
            entry.copy(family = IntellijEntryFamily.PLAN),
            entry.copy(role = "server"),
            entry.copy(build = build.copy(id = "package-different-course")),
            entry.copy(build = build.copy(variant = "dedicated")),
            entry.copy(build = build.copy(platform = "windows")),
            entry.copy(build = build.copy(architecture = "x64")),
            entry.copy(build = build.copy(profile = "shipping")),
        ).forEach { changed -> assertFalse(entry.matches(changed, "editor"), changed.toString()) }
        assertEquals(":course-play · :course · course · editor · editor", entry.label)
    }

    @Test
    fun `entry families offer exactly their supported launch or debug action`() {
        val expected =
            mapOf(
                IntellijEntryFamily.GAME to ("game.run" to "game.debug"),
                IntellijEntryFamily.PLAN to ("source.build-run-entry" to "source.debug-entry"),
                IntellijEntryFamily.OPERATION to ("source.run-declared-operation" to null),
            )
        for ((family, actions) in expected) {
            val (run, debug) = actions
            assertEquals(family, IntellijEntryFamily.forAction(run))
            assertTrue(family.supports(run, debug = false))
            assertFalse(family.supports(run, debug = true))
            debug?.let {
                assertEquals(family, IntellijEntryFamily.forAction(it))
                assertTrue(family.supports(it, debug = true))
                assertFalse(family.supports(it, debug = false))
            }
        }
        assertNull(IntellijEntryFamily.forAction("pipeline.view"))
    }

    @Test
    fun `saved launch revision changes identify each reason for a new review`() {
        val initial = IntellijEntryRevision("sdk-1", "graph-1", pin.digest, "editor-build", "desktop-packaged")
        assertTrue(initial.changes(initial).isEmpty())
        assertEquals(listOf("Project or SDK"), initial.changes(initial.copy(sdk = "sdk-2")))
        assertEquals(listOf("Project or SDK"), initial.changes(initial.copy(graph = "graph-2")))
        assertEquals(
            listOf("Source", "Build", "Destination"),
            initial.changes(initial.copy(source = null, build = "client-build", destination = "android:sarga-phone")),
        )
    }

    @Test
    fun `saved arguments keep quotes spaces and empty strings without interpreting shell syntax`() {
        val shellVariable = "${'$'}HOME"
        assertEquals(
            listOf("-map", "Beacon Course", "", shellVariable, "\"quote\""),
            parseRunArguments("""["-map","Beacon Course","","$shellVariable","\"quote\""]"""),
        )
        assertEquals(emptyList<String>(), parseRunArguments("[]"))
        listOf(
            "",
            "not-json",
            "{}",
            "null",
            "[true]",
            "[4]",
            "[null]",
            "[[]]",
        ).forEach { assertNull(parseRunArguments(it)) }
    }
}
