package aurora.dreamiverse.sarga.ide.service.creative.assets

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetConversion
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class AssetServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_BLENDER_EXECUTABLE", matches = ".+")
    fun `browses a saved Blender scene and its separately selected texture`() {
        val folder = Files.createDirectory(root.resolve("outputs"))
        val script = """
            import bpy, sys
            from pathlib import Path
            outputs = Path(sys.argv[-1])
            bpy.context.scene.name = "LotusPreview"
            bpy.ops.wm.save_as_mainfile(filepath=str(outputs / "lotus-preview.blend"))
            image = bpy.data.images.new("Enamel", width=16, height=8)
            image.generated_color = (0.25, 0.6, 0.4, 1.0)
            image.file_format = "PNG"
            image.filepath_raw = str(outputs / "lotus-enamel.png")
            image.save()
        """.trimIndent()
        val blender = ProcessBuilder(
            System.getenv("SARGA_BLENDER_EXECUTABLE"),
            "--background", "--factory-startup", "--python-exit-code", "1",
            "--python-expr", script, "--", folder.toString(),
        ).redirectErrorStream(true).redirectOutput(root.resolve("blender.log").toFile()).start()
        try {
            assertTrue(blender.waitFor(45, TimeUnit.SECONDS))
            assertEquals(0, blender.exitValue(), Files.readString(root.resolve("blender.log")))
        } finally {
            if (blender.isAlive) blender.destroyForcibly()
        }

        val target = target()
        SargaSdkAdapter().use { sdk ->
            val service = AssetService(success(sdk.bind(target)).assets)
            val query = AssetQuery(target, "lotus", null, null, null, listOf(folder.toUri()))
            val saved = success(service.search(query)).items.associateBy { it.asset.format }
            val scene = saved.getValue("blend")
            assertEquals("saved-file", scene.metadata["origin"])
            assertTrue(scene.previews.isEmpty())
            assertTrue(scene.dependencies.isEmpty())
            assertTrue(scene.diagnostics.any { it.code == "asset.preview-unavailable" })
            assertEquals(scene, success(service.inspect(scene.asset)))
            val texture = saved.getValue("png")
            assertEquals("16", texture.metadata["width"])
            assertEquals("8", texture.metadata["height"])
            assertEquals(listOf(texture.asset), texture.previews)
            assertFalse(Files.exists(root.resolve("build")))

            val graphUsage = service.search(query.copy(usedBy = texture.asset)) as Result.Failure
            assertEquals("sdk.unsupported", graphUsage.diagnostics.single().code)
            val prohibited = service.openNative(scene.asset, grant(target, "asset.open-native").copy(trusted = false)) as Result.Failure
            assertEquals("asset.unapproved", prohibited.diagnostics.single().code)
            val native = service.openNative(scene.asset, grant(target, "asset.open-native")) as Result.Failure
            assertEquals("sdk.unsupported", native.diagnostics.single().code)
            val conversion = AssetConversion(
                scene.asset, target, "export-model", root.resolve("lotus.glb").toUri(), grant(target, "asset.convert"),
            )
            val result = service.convert(conversion).events().use { it.toList().last().terminal } as Result.Failure
            assertEquals("sdk.unsupported", result.diagnostics.single().code)
            assertFalse(Files.exists(Path.of(conversion.destination)))
        }
    }

    @Test
    fun `reports the missing typed catalogue capability`() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val providers = success(sdk.bind(target))
            assertTrue("typed asset catalogue" in success(providers.project.capabilities(target)).unavailable)
            val service = AssetService(providers.assets)
            val query = AssetQuery(target, null, null, null, null)
            assertEquals("sdk.unsupported", (service.search(query) as Result.Failure).diagnostics.single().code)
        }
    }

    @Test
    fun refusesForeignUsagesAndUnreviewedConversionOrNativeHandoff() {
        val target = target()
        val source = ArtefactRef(root.resolve("material.png").toUri(), "png", "saved-material", target, null, null)
        val wrongTarget = target.copy(workspace = target.workspace.copy(revision = 2L))
        val other = source.copy(target = wrongTarget)
        val query = AssetQuery(target, " ", " ", source, null, graphUsage = " ")
        val approval = grant(target, "asset.convert")
        val conversion =
            AssetConversion(source, target, "image.import", root.resolve("converted.png").toUri(), approval)
        SargaSdkAdapter().use { sdk ->
            val service = AssetService(success(sdk.bind(target)).assets)
            assertEquals("asset.selection", errorCode(service.search(query.copy(usedBy = other))))
            assertEquals("asset.selection", errorCode(service.search(query.copy(usedBy = source.copy(identity = "")))))
            assertEquals("sdk.unsupported", errorCode(service.search(query)))
            assertEquals("asset.selection", errorCode(service.inspect(source.copy(target = null))))
            assertEquals("asset.selection", errorCode(service.inspect(source.copy(format = ""))))
            assertEquals(
                "sdk.unsupported",
                errorCode(service.inspect(source.copy(uri = URI.create("https://example.invalid/material.png")))),
            )

            val invalidApprovals =
                listOf(
                    approval.copy(trusted = false),
                    approval.copy(action = "asset.open-native"),
                    approval.copy(workspace = wrongTarget.workspace),
                    approval.copy(selectionFingerprint = ""),
                    approval.copy(selectionFingerprint = "earlier-project"),
                    approval.copy(confirmation = ""),
                )
            for (invalid in invalidApprovals) {
                val operation = service.convert(conversion.copy(grant = invalid))
                val rejected = operation.events().use { it.toList().single() }
                assertEquals("asset.unapproved", errorCode(checkNotNull(rejected.terminal)))
                assertEquals(Result.Success(Unit), operation.cancel())
            }
            val invalidSelections =
                listOf(
                    conversion.copy(source = other),
                    conversion.copy(source = source.copy(identity = "")),
                    conversion.copy(recipe = ""),
                    conversion.copy(destination = null),
                    conversion.copy(destination = URI.create("converted.png")),
                )
            for (invalid in invalidSelections) {
                val result = service.convert(invalid).events().use { it.toList().single() }
                assertEquals("asset.conversion-selection", errorCode(checkNotNull(result.terminal)))
            }
            val handoff = grant(target, "asset.open-native")
            assertEquals("asset.unapproved", errorCode(service.openNative(source.copy(target = null), handoff)))
            assertEquals("asset.unapproved", errorCode(service.openNative(source.copy(format = ""), handoff)))
            assertEquals("asset.unapproved", errorCode(service.openNative(source, approval)))
            assertEquals("sdk.unsupported", errorCode(service.openNative(source, handoff)))
        }
    }

    private fun errorCode(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun target(): TargetRef = TargetRef(
        WorkspaceRef("assets", root.toUri(), 1), ":", "visuals", System.getenv("SARGA_SDK_EXECUTABLE"), "graph", SourceDialect.KOTLIN,
    )

    private fun grant(target: TargetRef, action: String) =
        ActionGrant(target.workspace, action, true, target.graphFingerprint, "approved")

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
