package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionItem
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.AssetQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.LaunchArtefact
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkArtefactAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SdkAssetAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.jar.JarFile

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_LOTUSRING_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(SAVED_RECEIPTS_TIMEOUT_SECONDS)
class SdkSavedReceiptsIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun browsesRetainedBuildReceiptsAfterReopeningAndRejectsChangedOutputs() {
        val target = target()
        val receipts = buildLaunchArchive(target)

        SargaSdkAdapter().use { reopened ->
            val inventory = value(reopened.bind(target)).artefacts
            val query = ArtefactQuery(target, null, null, null, limit = 1)
            val first = value(inventory.browse(query))
            val next = checkNotNull(first.next)
            val last = value(inventory.browse(query.copy(cursor = next)))
            assertEquals(first.revision, last.revision)
            assertEquals(
                receipts.map { it.receiptId }.toSet(),
                (first.items + last.items).map { it.ref.receiptId }.toSet(),
            )
            assertEquals("CURSOR_EXPIRED", code(inventory.browse(query.copy(cursor = next, limit = 2))))

            val planned =
                value(
                    inventory.browse(query.copy(format = "sarga-plan-archive", stageId = "package")),
                ).items.single()
            assertEquals("sarga.compilation.installed", planned.metadata["producerId"])
            assertEquals("current", planned.metadata["availability"])
            assertEquals("jvm", planned.metadata["variantId"])
            val plan = value(inventory.open(planned.ref))
            assertTrue(plan.reconstructed)
            assertFalse(plan.dependencyReceiptIds.isEmpty())
            val launch = receipts.single { it.receiptId == plan.ref.receiptId }.launch
            assertEquals(listOf(":band"), launch?.entries)
            assertEquals(launch, plan.ref.launch)

            val jvm = receipts.single { it.format == "jvm-class-archive" }
            verifyProjections(inventory, plan.ref, jvm)

            val destination = verifyLaunchDestinations(reopened, target, plan.ref)
            val asset = inspectAsset(value(reopened.bind(target)).assets, target, plan)

            val file = Path.of(plan.ref.uri)
            Files.writeString(file, "The selected archive has been replaced.")
            val historical = value(inventory.browse(query.copy(format = plan.ref.format))).items.single()
            assertEquals("replaced", historical.metadata["availability"])
            assertEquals(plan.ref.identity, historical.ref.identity)
            assertEquals("artefact.modified", code(inventory.open(historical.ref)))
            assertEquals("sdk.run-review", code(reopened.destinationOptions(destination)))
            val historicalAsset = value(value(reopened.bind(target)).assets.inspect(asset))
            assertEquals("replaced", historicalAsset.metadata["availability"])
            assertTrue(historicalAsset.previews.isEmpty())
            assertTrue(historicalAsset.recipes.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PUBLISHED_ARTEFACT_PROJECT", matches = ".+")
    fun freshSessionReopensOneReceiptForRepeatedRegisteredPublication() {
        val project = Path.of(checkNotNull(System.getenv("SARGA_PUBLISHED_ARTEFACT_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("lotus-registered-receipt", project.toUri(), 1),
                ":",
                "main",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(project.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { sdk ->
            val inventory = value(sdk.bind(target)).artefacts
            val published =
                value(inventory.browse(ArtefactQuery(target, "jvm-class-archive", null, null, producerId = "gradle")))
            val receipt = published.items.single().ref
            val expected = project.resolve("build/sarga/targets/main/compiled/code.jar")
            assertEquals(expected.toUri(), receipt.uri)
            assertEquals(sdkFixtureDigest(expected), receipt.identity)
            val opened = value(inventory.open(receipt))
            assertEquals(receipt, opened.ref)
            assertTrue(opened.representation.orEmpty().contains("LotusLibrary"))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT", matches = ".+")
    fun pagesBothSavedCoursePlansAndRejectsAChangedContinuation() {
        val course = SdkCourseDebugFixture("SARGA_UNREAL_MULTIPLAYER_COURSE_PROJECT")
        val archive = SargaSdkAdapter().use(course::archive)
        SargaSdkAdapter().use { fresh ->
            val inventory = value(fresh.bind(course.target)).artefacts
            val query = ArtefactProjectionQuery(archive, "planDeclarations", limit = 1)
            val first = value(inventory.project(query))
            val page = checkNotNull(first.projection)
            val cursor = checkNotNull(page.nextCursor)
            val continuation = query.copy(cursor = cursor)
            val reconstructed = page.revision.startsWith("archive-index-v1.")
            val secondQuery = if (reconstructed) continuation else continuation.copy(limit = 50)
            val second = value(inventory.project(secondQuery))
            val last = checkNotNull(second.projection)
            assertEquals(archive, first.ref)
            assertEquals(archive, second.ref)
            assertEquals(page.revision, last.revision)
            assertNull(last.nextCursor)
            val rows = page.items + last.items
            val declarations = rows.filter { it.kind == "plan" }
            assertEquals(setOf(":course-client", ":course-server"), declarations.map { it.id }.toSet())

            if (reconstructed) {
                val resized = code(inventory.project(continuation.copy(limit = 2)))
                assertEquals("artefact.projection-cursor", resized)
                verifyArchivedPlanMembers(archive, declarations)
            } else {
                val differentKind = code(inventory.project(continuation.copy(kind = "jvmApi")))
                assertEquals("CURSOR_EXPIRED", differentKind)
                val details = rows.filterNot { it.kind == "plan" }
                assertFalse(details.isEmpty())
                assertTrue(details.all { it.kind in setOf("input", "invocation", "output") })
                val indexCursor = "archive-index-v1.${archive.identity}.1.1"
                val index = value(inventory.project(query.copy(cursor = indexCursor)))
                val retainedPage = checkNotNull(index.projection)
                assertTrue(index.reconstructed)
                assertNull(retainedPage.nextCursor)
                val declaration = retainedPage.items.single()
                assertTrue(declarations.any { it.id == declaration.id })
                verifyArchivedPlanMembers(archive, retainedPage.items)
            }
        }
    }

    private fun verifyProjections(
        inventory: SdkArtefactAccess,
        plan: ArtefactRef,
        jvm: ArtefactRef,
    ) {
        val apiQuery = ArtefactProjectionQuery(jvm, "jvmApi", limit = 1)
        val api = checkNotNull(value(inventory.project(apiQuery)).projection)
        val next =
            checkNotNull(value(inventory.project(apiQuery.copy(cursor = checkNotNull(api.nextCursor)))).projection)
        assertEquals(api.revision, next.revision)
        assertTrue(
            api.items
                .single()
                .id
                .startsWith("artwork.lotus."),
        )
        assertTrue(api.items.single().id != next.items.single().id)

        val declarationQuery = ArtefactProjectionQuery(plan, "planDeclarations", limit = 50)
        val inspected = value(inventory.project(declarationQuery))
        assertEquals(plan, inspected.ref)
        val projection = checkNotNull(inspected.projection)
        val band = projection.items.single { it.kind == "plan" && it.id == ":band" }
        if (projection.revision.startsWith("archive-index-v1.")) {
            assertEquals("reconstructed", band.provenance)
            assertEquals("artwork.lotus.assembly.LotusBandPlan", band.attributes["providerClass"])
            assertTrue(band.relativeLocator.orEmpty().endsWith(".splan"))
        } else {
            assertTrue(projection.items.flatMap { it.authored }.any { Files.isRegularFile(Path.of(it.uri)) })
        }
    }

    private fun verifyLaunchDestinations(
        adapter: SargaSdkAdapter,
        target: TargetRef,
        build: ArtefactRef,
    ): RunDestinationQuery {
        val launch = checkNotNull(build.launch)
        val offered = RunDestinationQuery(target, build, entry = launch.entries.single(), role = launch.roles.single())
        assertEquals("local-desktop", value(adapter.destinationOptions(offered)).single().id)
        assertTrue(value(adapter.destinationOptions(offered.copy(entry = ":cup"))).isEmpty())
        assertTrue(value(adapter.destinationOptions(offered.copy(role = "server"))).isEmpty())
        return offered
    }

    private fun inspectAsset(
        assets: SdkAssetAccess,
        target: TargetRef,
        plan: ArtefactView,
    ): ArtefactRef {
        val assetQuery =
            AssetQuery(
                target,
                Path.of(plan.ref.uri).fileName.toString(),
                plan.ref.format,
                null,
                null,
                operationId = plan.ref.nativeOperationId,
                version = plan.metadata.getValue("formatVersion").toInt(),
                producerId = plan.metadata.getValue("producerId"),
            )
        val item = value(assets.search(assetQuery)).items.single { it.asset.receiptId == plan.ref.receiptId }
        val inspection = value(assets.inspect(item.asset))
        assertEquals(plan.ref.identity, inspection.asset.identity)
        assertEquals(plan.dependencyReceiptIds, inspection.provenance?.dependencies?.map { it.receiptId })
        assertTrue(inspection.provenance?.dependencyCatalogueAvailable == true)
        assertEquals("current", inspection.metadata["availability"])
        assertEquals(
            "ASSET_EDITOR_UNAVAILABLE",
            code(
                assets.openNative(
                    item.asset,
                    ActionGrant(
                        target.workspace,
                        "asset.open-native",
                        true,
                        target.graphFingerprint,
                        "approved",
                    ),
                ),
            ),
        )
        return item.asset
    }

    private fun buildLaunchArchive(target: TargetRef): List<ArtefactRef> =
        SargaSdkAdapter().use { adapter ->
            val action = value(adapter.actions(target)).single { it.id == "plan-archive" }
            val grant = ActionGrant(target.workspace, action.id, true, action.selectionFingerprint, "approved")
            val request =
                BuildRequest(
                    target,
                    action.variant,
                    action.roles.single(),
                    action.platform,
                    action.architecture,
                    action.profile,
                    action.id,
                    grant,
                    action,
                )
            val operation = adapter.build(request)
            val build = value(checkNotNull(operation.events().use { it.toList().last() }.terminal))
            assertLaunch(action, checkNotNull(build.primary?.launch))
            val localQuery = ArtefactQuery(target, null, operation.id, null)
            val localInventory = value(value(adapter.bind(target)).artefacts.browse(localQuery))
            assertEquals(
                build.produced.map { it.receiptId }.toSet(),
                localInventory.items.map { it.ref.receiptId }.toSet(),
            )
            build.produced
        }

    private fun assertLaunch(
        action: BuildAction,
        launch: LaunchArtefact,
    ) {
        assertEquals(action.inputRevision, launch.buildFingerprint)
        assertEquals(action.platform, launch.platform)
        assertEquals(action.architecture, launch.architecture)
        assertEquals(listOf("desktop"), launch.destinationKinds)
    }

    private fun target(): TargetRef {
        val project = copyLotusProject(root, "lotus-saved-artefacts")
        val pin = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(project.resolve("sarga.project.json")))
        return TargetRef(
            WorkspaceRef("lotus-saved", project.toUri(), 1),
            ":",
            "component-band",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            HexFormat.of().formatHex(pin),
            SourceDialect.KOTLIN,
        )
    }

    private fun code(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}

private const val SAVED_RECEIPTS_TIMEOUT_SECONDS = 180L

private fun verifyArchivedPlanMembers(
    archive: ArtefactRef,
    declarations: List<ArtefactProjectionItem>,
) {
    JarFile(Path.of(archive.uri).toFile()).use { jar ->
        for (declaration in declarations) {
            assertEquals("reconstructed", declaration.provenance)
            assertEquals("example.CoursePlan", declaration.attributes["providerClass"])
            val entry = checkNotNull(jar.getJarEntry(checkNotNull(declaration.relativeLocator)))
            val bytes = jar.getInputStream(entry).use { it.readAllBytes() }
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            assertEquals(digest, declaration.digest)
        }
    }
}
