package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionAccess
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactProjectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Opens receipts from a reviewed Course pipeline that generated a map and imported a real Blender mesh. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_ARTEFACT_PROJECT", matches = ".+")
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkUnrealArtefactIntegrationTest {
    @Test
    fun opensTheRetainedProjectMapAndBlenderImportAcrossReceiptPages() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val provider = courseValue(sdk.bind(target)).artefacts
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null, limit = 1)
            val first = courseValue(provider.browse(query))
            val outputs = mutableListOf<ArtefactView>()
            var page = first
            while (true) {
                assertEquals(first.revision, page.revision)
                outputs.addAll(page.items)
                val cursor = page.next ?: break
                page = courseValue(provider.browse(query.copy(cursor = cursor)))
            }
            val stages =
                outputs.filter { it.metadata["pipelineRef"] == ":course-artefacts" }.groupBy { it.metadata["stageId"] }
            val nativeKinds =
                mapOf(
                    "descriptor" to "Unreal project descriptor",
                    "map" to "Unreal map",
                    "blender-import" to "Unreal asset",
                )
            for ((stage, kind) in nativeKinds) {
                val receipt = checkNotNull(stages[stage]).first()
                val opened = courseValue(provider.open(receipt.ref))
                assertEquals(receipt.ref, opened.ref)
                if (opened.metadata["directory"] == "true") {
                    verifyRetainedBundle(provider, opened, stage)
                } else {
                    verifyRetainedFile(provider, opened, stage, kind)
                }
                val unknownDigest = "0".repeat(receipt.ref.identity.length)
                assertTrue(provider.open(receipt.ref.copy(identity = unknownDigest)) is Result.Failure)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_PROJECT_BUNDLE_RECEIPT", matches = ".+")
    fun opensTheInstalledSdkProjectBundleAndListsItsRetainedDescriptor() {
        val target = target()
        val bundleId = checkNotNull(System.getenv("SARGA_UNREAL_PROJECT_BUNDLE_RECEIPT"))
        SargaSdkAdapter().use { sdk ->
            val provider = courseValue(sdk.bind(target)).artefacts
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null, stageId = "descriptor")
            val bundle = courseValue(provider.browse(query)).items.single { it.ref.receiptId == bundleId }
            val opened = courseValue(provider.open(bundle.ref))
            assertEquals(bundle.ref, opened.ref)
            assertEquals("true", opened.metadata["directory"])
            assertEquals("Unreal project bundle", opened.metadata["nativeKind"])
            val members = opened.representation.orEmpty()
            assertTrue(members.lines().any { it.endsWith(".uproject") })
            assertTrue(provider.open(bundle.ref.copy(identity = "0".repeat(64))) is Result.Failure)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_PACKAGE_ARTEFACT_RECEIPT", matches = ".+")
    fun opensTheCookedContainersBuildLogsAndSymbolsFromTheRetainedPackage() {
        val fixture = SdkCourseDebugFixture("SARGA_PACKAGE_ARTEFACT_PROJECT")
        val receipt = checkNotNull(System.getenv("SARGA_PACKAGE_ARTEFACT_RECEIPT"))
        SargaSdkAdapter().use { sdk ->
            val provider = courseValue(sdk.bind(fixture.target)).artefacts
            val query = ArtefactQuery(fixture.target, "sarga.artifact.uri", null, null, stageId = "package")
            val parent = courseValue(provider.browse(query)).items.single { it.ref.receiptId == receipt }.ref
            val artefact = courseValue(provider.open(parent))
            val output = artefact.entries.groupBy { it.format }
            val cooked = output.getValue("unreal-cooked-file")
            val containers =
                cooked
                    .map {
                        Path
                            .of(it.uri)
                            .fileName
                            .toString()
                            .substringAfterLast('.')
                    }.toSet()
            assertTrue(containers.containsAll(listOf("pak", "ucas", "utoc")))
            val pak =
                cooked.first {
                    Path
                        .of(it.uri)
                        .fileName
                        .toString()
                        .endsWith(".pak")
                }
            val reopened = courseValue(provider.open(pak))
            assertEquals(sdkFixtureDigest(Path.of(pak.uri)), reopened.ref.identity)
            assertTrue(reopened.dependencyReceiptIds.contains(receipt))
            val report = output.getValue("unreal-build-log").single { it.uri.path.endsWith("unreal-sdk-report.txt") }
            assertTrue(courseValue(provider.open(report)).representation.orEmpty().isNotBlank())
            val symbols = output.getValue("unreal-symbols").single()
            val notes = courseValue(provider.open(symbols))
            assertTrue(notes.representation.orEmpty().contains("Contents/Resources/DWARF"))
            assertTrue(notes.dependencyReceiptIds.contains(receipt))
            val metadata = ObjectMapper().readTree(checkNotNull(artefact.representation))
            val reportedContainers = metadata.required("cookedFiles").mapNotNull { it.path("container").textValue() }
            assertTrue(reportedContainers.containsAll(listOf("pak", "ioStoreTable", "ioStoreContainer")))
            assertEquals("DEVELOPMENT", metadata.required("packagingChannel").textValue())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_STORYBOARD_PROJECT", matches = ".+")
    fun opensTheReviewedUnrealProjectInTheNativeEditor() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_STORYBOARD_PROJECT"))).toRealPath()
        val target =
            TargetRef(
                WorkspaceRef("arrival-editor-handoff", root.toUri(), 1),
                ":",
                "boards",
                checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
                sdkFixtureDigest(root.resolve("sarga.project.json")),
                SourceDialect.KOTLIN,
            )
        SargaSdkAdapter().use { sdk ->
            val providers = courseValue(sdk.bind(target))
            val query = ArtefactQuery(target, "sarga.artifact.uri", null, null)
            val selected =
                courseValue(providers.artefacts.browse(query))
                    .items
                    .single { Path.of(it.ref.uri).fileName.toString() == "Board.unreal-project" }
            val grant = ActionGrant(target.workspace, "asset.open-native", true, target.graphFingerprint, "approved")
            val declined = providers.assets.openNative(selected.ref, grant.copy(trusted = false)) as Result.Failure
            assertEquals("asset.unapproved", declined.diagnostics.single().code)
            val handoffs = root.resolve(".sarga/editor-handoffs")
            val existing = handoffEditors(handoffs).toSet()
            try {
                val descriptor = Path.of(courseValue(providers.assets.openNative(selected.ref, grant)))
                assertEquals("Board.uproject", descriptor.fileName.toString())
                assertTrue(descriptor.startsWith(handoffs))
                assertTrue(Files.isRegularFile(descriptor))
                val launched = handoffEditors(handoffs).filterNot(existing::contains)
                val editor =
                    launched.single { process ->
                        val arguments = process.info().arguments().orElse(emptyArray())
                        descriptor.toString() in arguments
                    }
                assertTrue(editor.isAlive)
                val reopened = courseValue(providers.artefacts.open(selected.ref))
                assertEquals(selected.ref, reopened.ref)
            } finally {
                handoffEditors(handoffs).filterNot(existing::contains).forEach(::closeHandoffEditor)
            }
        }
    }

    private fun verifyRetainedFile(
        provider: ArtefactProjectionAccess,
        opened: ArtefactView,
        stage: String,
        kind: String,
    ) {
        val path = Path.of(opened.ref.uri)
        assertEquals(kind, opened.metadata["nativeKind"])
        assertEquals(opened.ref.identity, sdkFixtureDigest(path))
        if (stage == "descriptor") {
            assertTrue(opened.representation.orEmpty().contains("PythonScriptPlugin"))
        }
        val inventory = courseValue(provider.project(ArtefactProjectionQuery(opened.ref, "nativeInventory", limit = 1)))
        val entry = checkNotNull(inventory.projection).items.single()
        assertEquals(opened.ref, inventory.ref)
        assertEquals(opened.ref.identity, entry.digest)
        assertEquals(path.fileName.toString(), entry.relativeLocator)
    }

    private fun verifyRetainedBundle(
        provider: ArtefactProjectionAccess,
        opened: ArtefactView,
        stage: String,
    ) {
        val (kind, memberSuffix) =
            when (stage) {
                "descriptor" -> "Unreal project bundle" to ".uproject"
                "blender-import" -> "Unreal content bundle" to ".uasset"
                else -> error("The $stage receipt must identify a native file.")
            }
        assertEquals(kind, opened.metadata["nativeKind"])
        val projection = ArtefactProjectionQuery(opened.ref, "nativeInventory", limit = 100)
        val inventory = courseValue(provider.project(projection))
        assertEquals(opened.ref, inventory.ref)
        val member =
            checkNotNull(inventory.projection).items.single {
                it.relativeLocator.orEmpty().endsWith(memberSuffix)
            }
        val locator = checkNotNull(member.relativeLocator)
        val members = opened.representation.orEmpty()
        assertTrue(members.lineSequence().any { it.replace('\\', '/') == locator })
        val bundle = Path.of(opened.ref.uri)
        val path = bundle.resolve(locator).toRealPath()
        assertTrue(path.startsWith(bundle) && Files.isRegularFile(path))
        assertEquals(member.digest, sdkFixtureDigest(path))
        if (stage == "descriptor") {
            assertTrue(Files.readString(path).contains("PythonScriptPlugin"))
        }
    }

    private fun target(): TargetRef {
        val root = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_ARTEFACT_PROJECT"))).toRealPath()
        return TargetRef(
            WorkspaceRef("course-artefacts", root.toUri(), 1),
            ":",
            "course",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(root.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }

    private fun handoffEditors(directory: Path): List<ProcessHandle> =
        ProcessHandle.allProcesses().use { processes ->
            processes
                .filter { process ->
                    val info = process.info()
                    val executable = info.command().map { Path.of(it).fileName.toString() }.orElse("")
                    executable in setOf("UnrealEditor", "UnrealEditor.exe") &&
                        info.arguments().orElse(emptyArray()).any { argument ->
                            argument.endsWith(".uproject") && Path.of(argument).normalize().startsWith(directory)
                        }
                }.toList()
        }

    private fun closeHandoffEditor(process: ProcessHandle) {
        process.destroy()
        try {
            process.onExit().get(EDITOR_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: TimeoutException) {
            process.destroyForcibly()
            process.onExit().get(EDITOR_EXIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private companion object {
        const val EDITOR_EXIT_TIMEOUT_SECONDS = 30L
    }
}
