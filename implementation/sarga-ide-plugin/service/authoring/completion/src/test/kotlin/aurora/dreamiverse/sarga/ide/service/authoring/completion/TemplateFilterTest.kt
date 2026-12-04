package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CatalogueRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CompletionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class TemplateFilterTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun restrictsJavaConstructorsToANewExpressionAndEditsOnlyTheTypeAndArguments() {
        val java = SourceDialect.JAVA
        val entry =
            entry(
                java,
                "new UnrealMapSpec",
                "new UnrealMapSpec(name)",
                type = "UnrealMapSpec",
                placeholders = listOf(Range(18, 22)),
                module = UNREAL_MODULE,
            )
        for (text in listOf("new Unr", "return new Unr", "return\nnew  Unr")) {
            val context = context(text, entry)
            val suggestion = applicable(entry, context).single()
            assertEquals("UnrealMapSpec(name)", suggestion.insertion)
            assertEquals(listOf(Range(14, 18)), suggestion.placeholders)
            assertEquals(Range(text.length - 3, text.length), suggestion.edit?.span?.range)
        }
        for (text in listOf("renew Unr", "return Unr", "return\nnewer Unr", "Unr")) {
            assertTrue(applicable(entry, context(text, entry)).isEmpty(), text)
        }
        val template = entry.insertion
        val malformed =
            listOf(
                template.copy(insertion = "UnrealMapSpec(name)"),
                template.copy(placeholders = listOf(Range(0, 3))),
            )
        for (invalid in malformed) {
            val changed = entry.copy(insertion = invalid)
            assertTrue(applicable(changed, context("new Unr", changed)).isEmpty())
        }
    }

    @Test
    fun stripsAnAlreadyTypedQualifierAndOnlyItsOwningImport() {
        val owner = "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec.Kind"
        val otherImport = "aurora.dreamiverse.sarga.authoring.unreal.core.UnrealTargetSpec"
        val entry =
            entry(
                SourceDialect.KOTLIN,
                "Kind.EDITOR",
                "Kind.EDITOR",
                owner,
                type = "UnrealTargetSpec.Kind",
                imports = listOf(owner, otherImport),
                module = UNREAL_MODULE,
            )
        val context = context("Kind.  ED", entry).copy(receiver = " $owner ", expectedType = " UnrealTargetSpec.Kind ")
        val result = applicable(entry, context).single()
        assertEquals("EDITOR", result.insertion)
        assertEquals(listOf(otherImport), result.imports)
        assertEquals(
            "ED",
            result.edit
                ?.span
                ?.range
                ?.let { context.source.text.substring(it.start, it.end) },
        )
        assertTrue(applicable(entry, context.copy(receiver = "UnrealMapSpec")).isEmpty())
        assertTrue(applicable(entry, context.copy(expectedType = "UnrealProjectSpec")).isEmpty())

        val unqualified = entry.copy(insertion = entry.insertion.copy(label = "EDITOR", insertion = "EDITOR"))
        assertTrue(applicable(unqualified, context).isEmpty())
        val ownerless = entry.copy(owner = null)
        assertTrue(applicable(ownerless, context).isEmpty())
    }

    @Test
    fun replacesTheEntireBacktickedIdentifierAndPreservesTheCurrentRevision() {
        val entry = entry(SourceDialect.KOTLIN, "pipeline", "pipeline(id, version) { block }")
        val text = "val review = `pipeline`"
        val context = context(text, entry).copy(offset = text.indexOf("line"))
        val match = applicable(entry, context).single()
        assertEquals(Range(text.indexOf('`'), text.length), match.edit?.span?.range)
        assertEquals(context.source.version, match.edit?.span?.revision)

        val partial = "val review = `pi"
        val stillTyping = applicable(entry, context(partial, entry)).single()
        assertEquals(Range(partial.indexOf('`'), partial.length), stillTyping.edit?.span?.range)
        assertTrue(applicable(entry, context("val review = scene", entry)).isEmpty())
    }

    @Test
    fun admitsOnlyExportedEntriesFromTheSelectedDialectAndCompatibleModules() {
        val entry = entry(SourceDialect.KOTLIN, "pipeline", "pipeline(id, version) { block }")
        val context = context("pi", entry)
        assertTrue(applicable(entry, context.copy(accessibleExports = setOf("unexposed"))).isEmpty())
        val javaBundle = catalogue(entry).copy(dialect = SourceDialect.JAVA)
        assertTrue(applicable(entry, context, javaBundle).isEmpty())
        val otherModule = entry.copy(moduleId = UNREAL_MODULE)
        assertTrue(applicable(otherModule, context).isEmpty())
        val unverified = context.copy(moduleFingerprints = mapOf(entry.moduleId to "different"))
        assertTrue(applicable(entry, unverified).isEmpty())
    }

    private fun applicable(
        entry: TemplateEntry,
        context: SemanticContext,
        catalogue: CatalogueRef = catalogue(entry),
    ): List<CompletionItem> = TemplateFilter().applicable(catalogue, mapOf(entry.id to entry), context)

    private fun entry(
        dialect: SourceDialect,
        label: String,
        insertion: String,
        owner: String? = null,
        type: String? = null,
        placeholders: List<Range> = emptyList(),
        imports: List<String> = emptyList(),
        module: String = PIPELINE_MODULE,
    ): TemplateEntry {
        val id = "${dialect.id}:$label"
        val template = CompletionItem(id, label, null, insertion, imports, placeholders, null, null)
        return TemplateEntry(id, module, id, dialect, owner, null, type, template)
    }

    private fun context(
        text: String,
        entry: TemplateEntry,
    ): SemanticContext {
        val workspace = WorkspaceRef("course-render", root.toUri(), 1)
        val target = TargetRef(workspace, ":gameplay", "editor", "sarga", "course-graph", entry.dialect)
        val source = SourceSnapshot(target, root.resolve("Course.sarga").toUri(), 3, text)
        return SemanticContext(
            source,
            text.length,
            null,
            null,
            emptyList(),
            setOf(entry.id),
            mapOf(entry.moduleId to FINGERPRINT),
        )
    }

    private fun catalogue(entry: TemplateEntry): CatalogueRef =
        CatalogueRef(
            root.resolve("catalogue-${entry.dialect.id}.json").toUri(),
            "2",
            FINGERPRINT,
            "1".repeat(40),
            entry.dialect,
            mapOf(entry.moduleId to FINGERPRINT),
        )

    private companion object {
        const val PIPELINE_MODULE = ":orchestration.pipeline"
        const val UNREAL_MODULE = ":authoring.unreal.core"
        val FINGERPRINT = "2".repeat(64)
    }
}
