package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RetainedAssetContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun keepsTheOriginalBeaconReceiptAndDestinationWhenReviewingReimport() {
        // Course's verified reimport advertised the original Beacon content as a separate slot.
        val prior =
            AssetInputReceipt(
                "dabcf84e-4dab-4cfe-8c0b-a737a9a60f2d.stage.1",
                "278d680bace5320ea63e4c8a598bd298bb1ec596bac03ffa08301bf45b6ea3b8",
            )
        val import = recipe(null)
        val reimport = recipe(prior)
        val choices = wire.fromJson(wire.toJson(arrayOf(import, reimport)), Array<AssetRecipe>::class.java)
        val original = choices.single { it.action == "import" }
        val reviewed = choices.single { it.action == "reimport" }
        val initialSelection = checkNotNull(original.native)
        val reimportSelection = checkNotNull(reviewed.native)
        assertEquals(":course-artefacts/blender-reimport", reviewed.id)
        assertNotEquals(original.revision, reviewed.revision)
        assertEquals("unreal-editor", reviewed.profile)
        assertEquals("local-project", reviewed.destination)
        assertEquals(initialSelection.source, reimportSelection.source)
        assertEquals(initialSelection.project, reimportSelection.project)
        assertNull(initialSelection.prior)
        assertEquals(prior, reimportSelection.prior)
        assertEquals("/Game/Props/Beacon/StaticMeshes/Beacon", reimportSelection.packagePath)
        assertEquals(reimportSelection.packagePath, reviewed.settings["destinationPackage"])
        assertEquals("true", reviewed.settings["replaceExisting"])
        assertEquals("unreal.import.v1", reimportSelection.settingsSchema)
        assertEquals(listOf("plan", "project", "asset"), original.inputs.map { it.id })
        assertEquals(
            "blender-import",
            reviewed.inputs
                .single { it.id == "prior" }
                .producer
                ?.identity,
        )
        assertEquals("content", reviewed.outputs.single().id)
        assertTrue(reviewed.prerequisites.isEmpty())
    }

    @Test
    fun preservesTheCursorAndReconstructedApiOfTheLotusBuild() {
        // The SDK projected this API from the saved Lotus JVM archive.
        val revision = "4015e8a0e3a0c74c6b9ab2c8fdfd35cf0f62f97f75d248b7e9632a5d17f04bb8"
        val library =
            ArtefactProjectionItem(
                "artwork.lotus.LotusLibrary",
                "jvmApi",
                "reconstructed",
                emptyList(),
                attributes =
                    mapOf(
                        "superclass" to "java.lang.Object",
                        "interfaces" to "aurora.dreamiverse.sarga.libraries.core.registry.CreativeExtension",
                    ),
                members =
                    listOf(
                        "<init>()V",
                        "register(Laurora/dreamiverse/sarga/libraries/core/registry/RegistryBuilder;)V",
                    ),
            )
        val page = ArtefactProjection("jvmApi", 1, revision, listOf(library), "$revision.1")
        val restored = wire.fromJson(wire.toJson(page), ArtefactProjection::class.java)
        val ref =
            ArtefactRef(
                root.resolve("classes.jar").toUri(),
                "jvm-class-archive",
                "cf4e0faa52cafefa752e834f4a0249b46d115888cdf19d6e1bc68597c2cccc8f",
                target = null,
                producer = "sarga.compilation.installed",
                source = null,
                receiptId = "eeb85960-6bbe-422c-a9ce-dddc2083e9c7.compile",
            )
        val next = ArtefactProjectionQuery(ref, restored.kind, restored.version, restored.nextCursor, limit = 1)
        assertEquals(page.revision, restored.revision)
        assertEquals("$revision.1", next.cursor)
        assertEquals("jvmApi", next.kind)
        assertEquals(1, next.version)
        assertEquals(1, next.limit)
        assertEquals(ref, next.ref)
        val restoredLibrary = restored.items.single()
        assertEquals(library.id, restoredLibrary.id)
        assertEquals(next.kind, restoredLibrary.kind)
        assertEquals("reconstructed", restoredLibrary.provenance)
        assertTrue(restoredLibrary.authored.isEmpty())
        assertNull(restoredLibrary.relativeLocator)
        assertNull(restoredLibrary.digest)
        assertNull(restoredLibrary.relatedReceiptId)
        assertEquals(library.members, restoredLibrary.members)
        assertEquals("java.lang.Object", restoredLibrary.attributes["superclass"])
    }

    @Test
    fun keepsCookedContentAndSymbolsBoundToTheNativePackageReport() {
        // Sarga's recorded Course Mac package separates cooked files and owned debug symbols.
        val staged = root.resolve("Staged/Mac/Course.app")
        val content = staged.resolve("Contents/UE/Course/Content/Paks")
        val report =
            NativeBuildReport(
                "ed362b5d0d091c59645d2e58dc739f7c7ea49f75afbef9928132577cd120a4e7",
                "DEVELOPMENT",
                root.resolve("Staged").toUri(),
                listOf(
                    NativeCookedFile(content.resolve("Course-Mac.pak").toUri(), "pak", null),
                    NativeCookedFile(content.resolve("Course-Mac.ucas").toUri(), "ioStoreContainer", null),
                    NativeCookedFile(content.resolve("Course-Mac.utoc").toUri(), "ioStoreTable", null),
                ),
                listOf(root.resolve("native/Binaries/Mac/Course.dSYM").toUri()),
                emptyList(),
                null,
            )
        val restored = wire.fromJson(wire.toJson(report), NativeBuildReport::class.java)
        assertEquals(report.buildDigest, restored.buildDigest)
        assertEquals("DEVELOPMENT", restored.packagingChannel)
        assertEquals(root.resolve("Staged"), Path.of(checkNotNull(restored.outputRoot)))
        val ownedContent = restored.files.associate { it.container to Path.of(it.uri).fileName.toString() }
        assertEquals("Course-Mac.pak", ownedContent["pak"])
        assertEquals("Course-Mac.ucas", ownedContent["ioStoreContainer"])
        assertEquals("Course-Mac.utoc", ownedContent["ioStoreTable"])
        assertTrue(restored.files.all { it.chunkId == null && Path.of(it.uri).startsWith(content) })
        assertEquals("Course.dSYM", Path.of(restored.symbols.single()).fileName.toString())
        assertTrue(restored.appleApplications.isEmpty())
        assertNull(restored.consoleFamily)
    }

    @Test
    fun keepsTheBeaconOutputLinkedToItsProducerAndOriginalInputReceipts() {
        val workspace = WorkspaceRef("Course", root.toUri(), 1)
        val target =
            TargetRef(
                workspace,
                ":",
                "course",
                "sarga",
                "13e64c5c7eb82cfdcb0666b750923a0f9f8b4e8afb6246edd08139952170f58b",
                SourceDialect.KOTLIN,
            )
        val receipt =
            ArtefactRef(
                root.resolve("Beacon.unreal-content").toUri(),
                "sarga.artifact.uri",
                "af5ea0dee8c2f16cc35a1cbee5822e80a81e8619a7babe9ef666b62ce3d5f773",
                target,
                "30588a18-514c-4144-bf69-549be45e06c5",
                null,
                receiptId = "30588a18-514c-4144-bf69-549be45e06c5.stage.1",
            )
        val originalInputs =
            listOf("5d08487d-8c8f-4334-89d4-edd8c30673ba.stage.1", "b1d70f2c-3bfb-4f2b-9720-80043ad6794b.stage.1")
        val retained = PipelineReceiptLineage("blender-import", "content", receipt, originalInputs)
        val producer =
            SourcePipelineUse(
                ":course-artefacts",
                target,
                PipelineSourceRelation.PRODUCER,
                "e7d888eae0f4fba3f6e6a67137aeb47bb556fd9a6f6748e4f77f5c0c1fdd1ca1",
                retained.stageId,
                retained.receipt,
            )
        val link = wire.fromJson(wire.toJson(producer), SourcePipelineUse::class.java)
        val lineage = wire.fromJson(wire.toJson(retained), PipelineReceiptLineage::class.java)
        assertEquals(":course-artefacts", link.pipelineId)
        assertEquals(PipelineSourceRelation.PRODUCER, link.relation)
        assertEquals(link.target, link.receipt?.target)
        assertEquals(producer.graphRevision, link.graphRevision)
        assertNotEquals(link.target.graphFingerprint, link.graphRevision)
        assertEquals(lineage.stageId, link.stageId)
        assertEquals(lineage.receipt.receiptId, link.receipt?.receiptId)
        assertEquals(lineage.receipt.identity, link.receipt?.identity)
        assertEquals("content", lineage.outputId)
        assertEquals(originalInputs, lineage.dependencyReceiptIds)
    }

    private fun recipe(prior: AssetInputReceipt?): AssetRecipe {
        val action = if (prior == null) "import" else "reimport"
        val packagePath = if (prior == null) "/Game/Props/Beacon" else "/Game/Props/Beacon/StaticMeshes/Beacon"
        val revision =
            if (prior == null) {
                "1f9cae2dae6e39dcfcc761903edc26e59bf8fbea315c1cb5512a946b7a9347f3"
            } else {
                "9bdf7eeb8611e39272d9fbc7e842d25766adbd060786d42114be1141468742ae"
            }
        val bindings =
            buildList {
                add(slot("plan", "value", PipelineProducer("literal", "blender-$action/plan", null)))
                add(slot("project", "file", PipelineProducer("stage", "descriptor", "project")))
                add(slot("asset", "file", PipelineProducer("stage", "source", "asset")))
                if (prior != null) add(slot("prior", "file", PipelineProducer("stage", "blender-import", "content")))
            }
        val source =
            AssetInputReceipt(
                "7b2990f9-c27e-4f97-afab-023dc0cc2b47.stage.1",
                "e34782d429881ce510579f1281da81dd3ca3d18bc7bc33219bbecdef07f05df2",
            )
        val project =
            AssetInputReceipt(
                "0b6c71b4-7301-4072-8948-53fcded5ac92.stage.1",
                "41d7df7f8dbb9783cf5b18025bb1796901f8e0bef68d0b532d9face530a774cd",
            )
        return AssetRecipe(
            ":course-artefacts/blender-$action",
            revision,
            action,
            "unreal-editor",
            "local-project",
            bindings,
            listOf(slot("content", "file", null)),
            mapOf(
                "destinationPackage" to packagePath,
                "assetClass" to "StaticMesh",
                "replaceExisting" to (prior != null).toString(),
            ),
            emptyList(),
            NativeAssetRecipe(source, project, prior, packagePath, "unreal.import.v1"),
        )
    }

    private fun slot(
        id: String,
        shape: String,
        producer: PipelineProducer?,
    ): PipelineSlot = PipelineSlot(id, "sarga.artifact.uri", 1, shape, producer)
}
