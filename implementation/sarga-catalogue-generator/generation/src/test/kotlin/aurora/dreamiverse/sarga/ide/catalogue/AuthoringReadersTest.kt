package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class AuthoringReadersTest {
    @Test
    fun `reads nested callable syntax and primary constructor properties with Kotlin PSI`() {
        val declarations = KotlinAuthoringReader().use { reader ->
            reader.read(
                ":example.model",
                Path.of("Frame.kt"),
                """
                package example.model
                data class Frame(val id: String, private val data: Int) {
                    fun label(prefix: String = "") = prefix + id
                    private fun raw() = data
                    companion object {
                        fun empty() = Frame("empty", 0)
                    }
                }
                """.trimIndent(),
            )
        }

        val constructor = declarations.single { it.kind == DeclarationKind.CONSTRUCTOR }
        val id = declarations.single { it.qualifiedName == "example.model.Frame.id" }
        val empty = declarations.single { it.qualifiedName == "example.model.Frame.empty" }
        assertEquals(listOf("id", "data"), constructor.parameters.map(ParameterSyntax::name))
        assertEquals("example.model.Frame", id.receiver)
        assertEquals("Frame.empty", empty.invocation)
        assertFalse(declarations.any { it.qualifiedName.endsWith(".raw") || it.qualifiedName.endsWith(".data") })
    }

    @Test
    fun `rejects invalid Kotlin sources with their input path`() {
        val error = assertThrows<IllegalArgumentException> {
            KotlinAuthoringReader().use { reader -> reader.read(":example", Path.of("Invalid.kt"), "fun broken(") }
        }

        assertTrue(error.message.orEmpty().contains("Invalid.kt"))
    }

    @Test
    fun `reads public Java constructor and static syntax with javac`() {
        val declarations = JavaAuthoringReader.read(
            ":example.model",
            mapOf(
                Path.of("Frame.java") to """
                    package example.model;
                    public class Frame {
                        public Frame(String id) {}
                        public static Frame empty() { return new Frame(""); }
                        public String label(String prefix) { return prefix; }
                        private String hidden() { return ""; }
                    }
                """.trimIndent(),
            ),
        )

        val constructor = declarations.single { it.kind == DeclarationKind.CONSTRUCTOR }
        val factory = declarations.single { it.qualifiedName.endsWith(".empty") }
        val member = declarations.single { it.qualifiedName.endsWith(".label") }
        assertEquals("new Frame", constructor.invocation)
        assertEquals("Frame.empty", factory.invocation)
        assertEquals("example.model.Frame", member.receiver)
        assertFalse(declarations.any { it.qualifiedName.endsWith(".hidden") })
        val entry = TemplateInputs().entries(listOf(constructor)).single()
        assertEquals("new Frame(\${1:id})", entry.insertion.text)
    }
}
