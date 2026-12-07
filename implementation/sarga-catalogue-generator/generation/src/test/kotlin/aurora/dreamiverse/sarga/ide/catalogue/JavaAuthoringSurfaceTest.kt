package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.nio.file.Path

class JavaAuthoringSurfaceTest {
    @Test
    fun includesInterfaceMembersAndConstructorsAccordingToJavaOwnership() {
        val surface = read("Preview.java", previewSource)

        val scene =
            surface.single {
                it.qualifiedName == "studio.preview.Preview.Scene" &&
                    it.kind == DeclarationKind.CONSTRUCTOR
            }
        assertEquals("studio.preview.Preview", scene.receiver)
        assertNull(scene.importPath)
        for (type in listOf("Options", "Settings", "Surface.Window")) {
            val nested =
                surface.single {
                    it.qualifiedName == "studio.preview.Preview.$type" && it.kind == DeclarationKind.CONSTRUCTOR
                }
            assertNull(nested.receiver)
            assertEquals("studio.preview.Preview.$type", nested.importPath)
        }
        val record =
            surface.single {
                it.qualifiedName == "studio.preview.Preview.Settings" && it.kind == DeclarationKind.CONSTRUCTOR
            }
        assertEquals(listOf(ParameterSyntax("profile", "String")), record.parameters)
        assertEquals(
            "Surface.TARGET",
            surface.single { it.qualifiedName.endsWith(".Surface.TARGET") }.invocation,
        )
        assertEquals(
            "studio.preview.Preview.Surface",
            surface.single { it.qualifiedName.endsWith(".Surface.open") }.receiver,
        )
        assertEquals(
            "Preview.DEFAULT_PROFILE",
            surface.single { it.qualifiedName.endsWith(".DEFAULT_PROFILE") }.invocation,
        )
        assertEquals(
            "studio.preview.Preview",
            surface.single { it.qualifiedName.endsWith(".currentPlatform") }.receiver,
        )
        assertFalse(surface.any { it.qualifiedName.endsWith(".Internal") || it.qualifiedName.endsWith(".prepare") })
        assertFalse(surface.any { it.qualifiedName.endsWith(".stagingFolder") })
        val restrictedTypes = setOf("Category", "Role", "Toolchain", "Factory", "Surface")
        assertFalse(
            surface.any {
                it.kind == DeclarationKind.CONSTRUCTOR && it.qualifiedName.substringAfterLast('.') in restrictedTypes
            },
        )
    }

    @Test
    fun keepsUnnamedPackageAndVarargSyntaxExecutable() {
        val surface =
            read(
                "Preview.java",
                """
                public class Preview {
                    public static void export(String platform, String... variants) {}
                    public static final String DEFAULT_PLATFORM = "desktop";
                }
                class HiddenPreview {}
                """,
            )
        val preview = surface.single { it.qualifiedName == "Preview" && it.kind == DeclarationKind.CONSTRUCTOR }
        val export = surface.single { it.qualifiedName == "Preview.export" }
        assertNull(preview.importPath)
        assertNull(export.importPath)
        assertEquals("Preview.export", export.invocation)
        assertEquals(listOf(false, true), export.parameters.map(ParameterSyntax::vararg))
        val completion = TemplateInputs().entries(listOf(export)).single()
        assertEquals("Preview.export(${'$'}{1:platform})", completion.insertion.text)
        assertFalse(surface.any { it.qualifiedName == "HiddenPreview" })
    }

    @Test
    fun qualifiesUnnamedPackageMembersWithoutAddingImports() {
        val surface =
            read(
                "Preview.java",
                """
                public class Preview {
                    public static class Options {
                        public static final String DEFAULT = "desktop";
                        static { String setupOnly = DEFAULT.trim(); }
                    }

                    public class Scene {}
                }
                """,
            )
        val options = surface.single { it.qualifiedName == "Preview.Options" && it.kind == DeclarationKind.TYPE }
        val value = surface.single { it.qualifiedName == "Preview.Options.DEFAULT" }
        val constructors =
            TemplateInputs()
                .entries(surface.filter { it.kind == DeclarationKind.CONSTRUCTOR })
                .associateBy { it.declaration.qualifiedName }
        val static = constructors.getValue("Preview.Options")
        val inner = constructors.getValue("Preview.Scene")

        assertEquals("Preview.Options", options.invocation)
        assertEquals("Preview.Options.DEFAULT", value.invocation)
        assertEquals("new Preview.Options()", static.insertion.text)
        assertEquals("new Scene()", inner.insertion.text)
        assertEquals("Preview", inner.declaration.receiver)
        assertTrue(surface.all { it.importPath == null })
        assertFalse(surface.any { it.qualifiedName.endsWith(".setupOnly") })
    }

    @Test
    fun exposesRecordConstructorsAndAccessorsWithUnresolvedImports() {
        val surface =
            read(
                "Preview.java",
                """
                package studio.preview;
                import java.util.List;
                import studio.engine.Profile;

                public record Preview(Profile profile, List<String> tags, String... variants) {
                    public Preview(String platform) { this(null, List.of(platform), new String[0]); }
                    public Profile profile() { return profile; }
                    public record Marker() {}
                    private record Internal(int token) {}
                }
                """,
            )
        val constructorSyntax =
            surface.filter {
                it.qualifiedName == "studio.preview.Preview" && it.kind == DeclarationKind.CONSTRUCTOR
            }
        val canonical = constructorSyntax.single { it.parameters.size == 3 }
        val naming = constructorSyntax.single { it.parameters.size == 1 }
        assertEquals(
            listOf(
                ParameterSyntax("profile", "Profile"),
                ParameterSyntax("tags", "List<String>"),
                ParameterSyntax("variants", "String[]", vararg = true),
            ),
            canonical.parameters,
        )
        assertEquals(listOf(ParameterSyntax("platform", "String")), naming.parameters)
        assertEquals("new Preview", canonical.invocation)
        assertNull(canonical.receiver)
        val completion = TemplateInputs().entries(listOf(canonical)).single()
        assertEquals(listOf("studio.preview.Preview"), completion.insertion.imports)
        val accessors = surface.filter { it.receiver == "studio.preview.Preview" }
        assertEquals(setOf("profile", "tags", "variants"), accessors.map(PublicDeclaration::invocation).toSet())
        assertEquals("Profile", accessors.single { it.invocation == "profile" }.returnType)
        assertEquals("String[]", accessors.single { it.invocation == "variants" }.returnType)
        val marker = surface.single { it.qualifiedName.endsWith(".Marker") && it.kind == DeclarationKind.CONSTRUCTOR }
        assertEquals("new Marker", marker.invocation)
        assertEquals(emptyList<ParameterSyntax>(), marker.parameters)
        assertFalse(surface.any { ".Internal" in it.qualifiedName })
    }

    @Test
    fun readsRecordSurfaceWithoutResolvingImportedImplementationTypes() {
        val surface =
            read(
                "Preview.java",
                """
                package studio.preview;
                import studio.engine.NativeProfile;
                import studio.engine.NativeTool;

                public record Preview(NativeProfile profile) {
                    public static final String DEFAULT = "editor";
                    public Preview { NativeTool.validate(profile); }

                    public String target(String mode) {
                        return switch (mode) {
                            case "editor" -> NativeTool.editor(profile);
                            default -> NativeTool.packaged(profile);
                        };
                    }
                }
                """,
            )
        val constructor = surface.single { it.kind == DeclarationKind.CONSTRUCTOR }
        assertEquals(listOf(ParameterSyntax("profile", "NativeProfile")), constructor.parameters)
        val accessor = surface.single { it.invocation == "profile" }
        assertEquals("studio.preview.Preview", accessor.receiver)
        assertEquals("NativeProfile", accessor.returnType)
        val target = surface.single { it.invocation == "target" }
        assertEquals(listOf(ParameterSyntax("mode", "String")), target.parameters)
        assertEquals("String", target.returnType)
        val default = surface.single { it.invocation == "Preview.DEFAULT" }
        assertEquals(DeclarationKind.VALUE, default.kind)
    }

    @Test
    fun reportsAllJavaSyntaxErrorsWithTheirSourceLocations() {
        val source =
            """
            public class BrokenPreview {
                public void first() { int one = ; }
                public void second() { int two = ; }
            }
            """
        val error =
            assertThrows<IllegalArgumentException> { read("BrokenPreview.java", source) }
        assertTrue(error.message.orEmpty().contains("Cannot read Sarga Java declarations"))
        assertTrue(error.message.orEmpty().contains("BrokenPreview.java:2"))
        assertTrue(error.message.orEmpty().contains("BrokenPreview.java:3"))
    }

    private val previewSource =
        """
        package studio.preview;
        public final class Preview {
            public static final String DEFAULT_PROFILE = "editor";
            public String currentPlatform;
            protected String stagingFolder;

            public class Scene {
                public String name() { return "preview"; }
            }

            public static class Options {}

            public record Settings(String profile) {
                public Settings(String profile) { this.profile = profile; }
            }

            private class Internal {}

            public interface Surface {
                String TARGET = "desktop";
                class Window {}
                void open();
                private void prepare() {}
            }

            public @interface Category { String name(); }
            public enum Role { CLIENT, SERVER }
            public abstract class Toolchain {}
            public static class Factory { private Factory() {} }
        }
        """

    private fun read(
        file: String,
        source: String,
    ): List<PublicDeclaration> =
        JavaAuthoringReader.read(":studio.preview", mapOf(Path.of(file) to source.trimIndent()))
}
