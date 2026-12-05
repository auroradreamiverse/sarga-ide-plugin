package aurora.dreamiverse.sarga.ide.service.authoring.completion

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SemanticContext
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class BundledCatalogueIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `completes the rendering workflow pipeline and resolves a versioned edit and exact import`() {
        val source = source("val workflow = pipeline", SourceDialect.KOTLIN)
        val offset = source.text.indexOf("line")
        val context = SemanticContext(source, offset, null, "PipelineDocument", emptyList(), setOf(pipeline),
            mapOf(module to fingerprint))
        val response = success(service.complete(context))
        val edit = success(service.resolve(context, pipeline))
        assertTrue(response.diagnostics.isEmpty())
        assertEquals(listOf(edit), response.items)
        assertEquals("pipeline(id, version) { block }", edit.insertion)
        assertEquals(listOf("id", "version", "block"), edit.placeholders.map { edit.insertion.substring(it.start, it.end) })
        assertEquals(listOf("$authoring.pipeline"), edit.imports)
        assertEquals(Range(source.text.indexOf("pipeline"), source.text.length), edit.edit?.span?.range)
        assertEquals(source.version, edit.edit?.span?.revision)
        val updated = context.copy(source = source.copy(version = 3, text = "val workflow = compose"), offset = 22)
        assertInstanceOf(Result.Failure::class.java, service.resolve(updated, pipeline))
    }

    @Test
    fun `offers both step overloads only for matching exports receiver and target fingerprint`() {
        val source = source("val review = pipeline(\"review\", 1) {\n    ste\n}", SourceDialect.KOTLIN)
        val context = SemanticContext(source, source.text.indexOf("ste") + 3, receiver, "PipelineDeclaredStep",
            emptyList(), setOf(stepRef, stepValue, pipeline), mapOf(module to fingerprint))
        val matches = success(service.complete(context)).items
        assertEquals(setOf(stepRef, stepValue), matches.map { it.id }.toSet())
        assertEquals(setOf("step(value)", "step(id, uses)"), matches.map { it.insertion }.toSet())
        assertTrue(matches.all { it.imports.isEmpty() })
        assertTrue(success(service.complete(context.copy(receiver = "SomeOtherBuilder"))).items.isEmpty())
        assertTrue(success(service.complete(context.copy(expectedType = "OtherType"))).items.isEmpty())
        assertTrue(success(service.complete(context.copy(accessibleExports = emptySet()))).items.isEmpty())
        val incompatible = success(service.complete(context.copy(moduleFingerprints = mapOf(module to "different"))))
        assertTrue(incompatible.items.isEmpty())
        assertEquals("catalogue.incompatible", incompatible.diagnostics.single().code)
    }

    @Test
    fun `keeps Java suggestions independent of the Kotlin entries`() {
        val source = source("authoring.wor", SourceDialect.JAVA)
        val javaCatalogue = success(service.bundledCatalogues().getValue(SourceDialect.JAVA))
        val fingerprints = mapOf(JAVA_MODULE to javaCatalogue.moduleFingerprints.getValue(JAVA_MODULE))
        val context =
            SemanticContext(
                source,
                source.text.length,
                JAVA_AUTHORING,
                "UnrealWorldApi",
                emptyList(),
                setOf(pipeline, JAVA_WORLDS),
                fingerprints,
            )
        val response = success(service.complete(context))
        val item = response.items.single()
        assertTrue(response.diagnostics.isEmpty())
        assertEquals(JAVA_WORLDS, item.id)
        assertEquals("worlds()", item.insertion)
        assertEquals(Range(source.text.indexOf("wor"), source.text.length), item.edit?.span?.range)
        assertEquals(item, success(service.resolve(context, JAVA_WORLDS)))
        assertInstanceOf(Result.Failure::class.java, service.resolve(context, pipeline))

        val kotlin = context.copy(source = source.copy(target = source.target.copy(dialect = SourceDialect.KOTLIN)))
        assertTrue(success(service.complete(kotlin)).items.isEmpty())
    }

    @Test
    fun offersUnrealTemplatesForCompatibleModuleExportsAndTheExactReceivers() {
        val bundled = success(service.bundledCatalogues().getValue(SourceDialect.KOTLIN))
        val fingerprints = mapOf(UNREAL_MODULE to bundled.moduleFingerprints.getValue(UNREAL_MODULE))
        val world =
            unrealContext(
                "fun plan(world: UnrealWorldApi) = world.create",
                "$UNREAL.UnrealWorldApi",
                "UnrealAssetRef",
                fingerprints,
            )
        val project =
            unrealContext(
                "fun define(api: UnrealProjectApi) = api.proj",
                "$UNREAL.UnrealProjectApi",
                "UnrealProjectRef",
                fingerprints,
            )
        val map = success(service.complete(world)).items.single()
        assertEquals(WORLD_EXPORT, map.id)
        assertEquals("createMap(spec, source)", map.insertion)
        assertEquals(listOf("spec", "source"), map.placeholders.map { map.insertion.substring(it.start, it.end) })
        assertEquals(world.source.version, map.edit?.span?.revision)
        val declaration = success(service.complete(project)).items.single()
        assertEquals(PROJECT_EXPORT, declaration.id)
        assertEquals("project(spec, source)", declaration.insertion)
        assertEquals(declaration, success(service.resolve(project, PROJECT_EXPORT)))

        val wrongReceiver = world.copy(receiver = project.receiver)
        assertTrue(success(service.complete(wrongReceiver)).items.isEmpty())
        assertTrue(success(service.complete(world.copy(accessibleExports = setOf(PROJECT_EXPORT)))).items.isEmpty())
        assertTrue(success(service.complete(world.copy(moduleFingerprints = emptyMap()))).items.isEmpty())
        val changedApi = world.copy(moduleFingerprints = mapOf(UNREAL_MODULE to "0".repeat(64)))
        val incompatible = success(service.complete(changedApi))
        assertTrue(incompatible.items.isEmpty())
        assertEquals("catalogue.incompatible", incompatible.diagnostics.single().code)
    }

    @Test
    fun usesTheSdkPublicTypeIdentityAndCanonicalResultType() {
        val bundled = success(service.bundledCatalogues().getValue(SourceDialect.KOTLIN))
        val fingerprints = mapOf(UNREAL_MODULE to bundled.moduleFingerprints.getValue(UNREAL_MODULE))
        val targetType = "kotlin:$UNREAL_MODULE:type:$UNREAL.UnrealTargetSpec"
        val source = source("val target: UnrealTargetSp", SourceDialect.KOTLIN)
        val type = SemanticContext(source, source.text.length, null, null, emptyList(), setOf(targetType), fingerprints)
        val resolved = success(service.complete(type)).items.single()
        assertEquals("UnrealTargetSpec", resolved.insertion)
        assertEquals(listOf("$UNREAL.UnrealTargetSpec"), resolved.imports)
        assertEquals(resolved, success(service.resolve(type, resolved.id)))

        val world =
            unrealContext(
                "fun plan(world: UnrealWorldApi) = world.create",
                "$UNREAL.UnrealWorldApi",
                "$UNREAL.UnrealAssetRef",
                fingerprints,
            )
        assertTrue(success(service.complete(world)).items.isEmpty())
        val typed = world.copy(catalogueResultTypes = mapOf(WORLD_EXPORT to "$UNREAL.UnrealAssetRef"))
        assertEquals(WORLD_EXPORT, success(service.complete(typed)).items.single().id)
    }

    @Test
    fun returnsTheModuleFingerprintsAndAvailabilityForTheProjectDialect() {
        val bundles = service.bundledCatalogues()
        val kotlin = success(bundles.getValue(SourceDialect.KOTLIN))
        val java = success(bundles.getValue(SourceDialect.JAVA))
        assertEquals(kotlin.moduleFingerprints, service.catalogueModules(SourceDialect.KOTLIN))
        assertTrue(service.catalogueModules(SourceDialect.KOTLIN).containsKey(UNREAL_MODULE))
        assertEquals(java.moduleFingerprints, service.catalogueModules(SourceDialect.JAVA))

        val file = source("class Course { void declare() { world.createMap", SourceDialect.JAVA)
        val context = SemanticContext(file, file.text.length, null, null, emptyList(), emptySet(), emptyMap())
        val result = success(service.complete(context))
        assertTrue(result.items.isEmpty())
        assertEquals(
            java.moduleFingerprints.isEmpty(),
            result.diagnostics.any { it.code == "catalogue.authoring-unavailable" },
        )
    }

    private fun unrealContext(
        text: String,
        receiver: String,
        returns: String,
        fingerprints: Map<String, String>,
    ): SemanticContext {
        val authored = source(text, SourceDialect.KOTLIN)
        return SemanticContext(
            authored,
            authored.text.length,
            receiver,
            returns,
            emptyList(),
            setOf(WORLD_EXPORT, PROJECT_EXPORT),
            fingerprints,
        )
    }

    private fun source(text: String, dialect: SourceDialect): SourceSnapshot {
        val workspace = WorkspaceRef("render-workflows", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "main", "sarga", "rendering-graph", dialect)
        return SourceSnapshot(target, root.resolve("Workflow.sarga").toUri(), 2, text)
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }

    companion object {
        private val service = CompletionService()
        private const val JAVA_MODULE = ":authoring.unreal.java"
        private const val JAVA_AUTHORING = "aurora.dreamiverse.sarga.authoring.unreal.java.UnrealJavaAuthoring"
        private const val JAVA_WORLDS = "java:$JAVA_MODULE:function:$JAVA_AUTHORING.worlds:$JAVA_AUTHORING()"
        private const val UNREAL_MODULE = ":authoring.unreal.core"
        private const val UNREAL = "aurora.dreamiverse.sarga.authoring.unreal.core"
        private const val WORLD_EXPORT =
            "kotlin:$UNREAL_MODULE:function:$UNREAL.UnrealWorldApi.createMap:" +
                "$UNREAL.UnrealWorldApi(UnrealMapSpec,SourceLocation,List<UnrealPlanned>)"
        private const val PROJECT_EXPORT =
            "kotlin:$UNREAL_MODULE:function:$UNREAL.UnrealProjectApi.project:" +
                "$UNREAL.UnrealProjectApi(UnrealProjectSpec,SourceLocation)"
        private const val module = ":orchestration.pipeline"
        private const val authoring = "aurora.dreamiverse.sarga.orchestration.pipeline.source.authoring"
        private const val receiver = "$authoring.PipelineDocumentBuilder"
        private const val pipeline = "kotlin:$module:function:$authoring.pipeline:(String,Int,PipelineDocumentBuilder.()->Unit)"
        private const val stepValue = "kotlin:$module:function:$receiver.step:$receiver(PipelineStep)"
        private const val stepRef = "kotlin:$module:function:$receiver.step:$receiver(" +
            "String,PipelineStepRef,PipelineDeclaredWorkspace?,PipelineComponentSourceRef?,ConfigurationFileRequest?," +
            "LargeSequence<PipelineDeclaredStep>,LargeSequence<PipelineNamedBinding>,PipelineDeclarationValue?)"
    }

    private val fingerprint: String
        get() = success(service.bundledCatalogues().getValue(SourceDialect.KOTLIN)).moduleFingerprints.getValue(module)
}
