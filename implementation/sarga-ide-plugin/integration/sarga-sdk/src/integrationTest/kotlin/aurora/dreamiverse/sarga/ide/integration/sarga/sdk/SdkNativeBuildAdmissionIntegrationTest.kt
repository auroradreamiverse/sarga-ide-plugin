package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND

/** Qualifies a Course package that adopts the real output of its descriptor stage. */
@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
@EnabledIfEnvironmentVariable(named = "SARGA_UNREAL_BUILD_ADMISSION_PROJECT", matches = ".+")
@EnabledOnOs(OS.MAC, architectures = ["aarch64"])
@Timeout(COURSE_DEBUG_TIMEOUT)
class SdkNativeBuildAdmissionIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun discoversBuildActionsBoundToTheInstalledCourseDestination() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val unbound = courseValue(sdk.actions(target)).single { it.id == "unreal-package-course" }
            assertTrue(unbound.prerequisites.isEmpty(), unbound.prerequisites.toString())
            val query = RunDestinationQuery(target, role = unbound.roles.single())
            val options = courseValue(sdk.destinationOptions(query))
            val destination = options.single { it.id == "desktop-packaged" }
            val bound = courseValue(sdk.actions(target, destination.id)).single { it.id == unbound.id }

            assertEquals(unbound.platform, bound.platform)
            assertEquals(unbound.architecture, bound.architecture)
            assertEquals(listOf("sarga.artifact.uri"), destination.launchFormats)
            assertTrue(bound.stages.contains("package"))
            assertTrue(bound.prerequisites.isEmpty(), bound.prerequisites.toString())
            assertTrue(bound.selectionFingerprint != unbound.selectionFingerprint)
            assertTrue(courseValue(sdk.actions(target, "android:emulator:sarga-tablet")).isEmpty())
        }
    }

    @Test
    fun checksTheExactCourseProjectReceiptBeforePackaging() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val actions = courseValue(sdk.actions(target))
            val generate = actions.single { it.id == "unreal-generate-course" }
            val descriptor = generateDescriptor(sdk, target, generate)
            val packageCourse = courseValue(sdk.actions(target)).single { it.id == "unreal-package-course" }
            assertEquals(listOf("project"), checkNotNull(packageCourse.native).inputIds)
            assertTrue(packageCourse.prerequisites.isEmpty(), packageCourse.prerequisites.toString())
            val selected = reviewed(target, packageCourse, mapOf("project" to descriptor))
            assertTrue(courseValue(sdk.check(selected)).isEmpty())

            val wrongWorkspace = target.workspace.copy(revision = target.workspace.revision + 1)
            val invalid =
                listOf(
                    reviewed(target, packageCourse, emptyMap()) to "sdk.build-inputs",
                    reviewed(target, packageCourse, mapOf("content" to descriptor)) to "sdk.build-inputs",
                    reviewed(target, packageCourse, mapOf("project" to descriptor.copy(receiptId = null))) to
                        "sdk.build-input-receipt",
                    reviewed(
                        target,
                        packageCourse,
                        mapOf("project" to descriptor.copy(target = target.copy(workspace = wrongWorkspace))),
                    ) to "sdk.build-input-receipt",
                    reviewed(
                        target,
                        packageCourse.copy(inputRevision = generate.inputRevision),
                        selected.inputReceipts.orEmpty(),
                    ) to
                        "sdk.build-selection-stale",
                    selected.copy(
                        grant = selected.grant.copy(selectionFingerprint = packageCourse.selectionFingerprint),
                    ) to
                        "sdk.unapproved",
                )
            for ((request, diagnostic) in invalid) {
                assertRejected(sdk, request, diagnostic)
            }
            verifyReplacedDescriptor(sdk, selected, descriptor)

            val receipts = courseValue(sdk.bind(target)).artefacts
            val saved = courseValue(receipts.browse(ArtefactQuery(target, null, null, null)))
            assertEquals(setOf(descriptor.receiptId), saved.items.map { it.ref.receiptId }.toSet())
        }
    }

    @Test
    fun rejectsAnInputReceiptForCourseCompilationThatDeclaresNoSlots() {
        val target = target()
        SargaSdkAdapter().use { sdk ->
            val actions = courseValue(sdk.actions(target))
            val descriptor = generateDescriptor(sdk, target, actions.single { it.id == "unreal-generate-course" })
            val compile = courseValue(sdk.actions(target)).single { it.id == "compile" }
            val ordinary = reviewed(target, compile, emptyMap())
            assertTrue(courseValue(sdk.check(ordinary)).isEmpty())
            val extra = reviewed(target, compile, mapOf("project" to descriptor))
            assertRejected(sdk, extra, "sdk.build-inputs")

            val compiled = courseValue(courseTerminal(sdk.build(ordinary)))
            val archive = checkNotNull(compiled.primary)
            assertEquals("jvm-class-archive", archive.format)
            verifySdkRejectsTheWrongStageReceipt(sdk, target, archive)
        }
    }

    private fun verifySdkRejectsTheWrongStageReceipt(
        sdk: SargaSdkAdapter,
        target: TargetRef,
        archive: ArtefactRef,
    ) {
        val action = courseValue(sdk.actions(target)).single { it.id == "unreal-package-course" }
        val request = reviewed(target, action, mapOf("project" to archive))
        val terminal = sdk.build(request).events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        val diagnostic = (terminal.terminal as Result.Failure).diagnostics.single()
        assertEquals("PIPELINE_START", diagnostic.code)
        assertEquals(
            "A saved input does not match the reviewed producer, output contract and graph.",
            diagnostic.message,
        )
        assertTrue(terminal.outputs.isEmpty())
    }

    private fun generateDescriptor(
        sdk: SargaSdkAdapter,
        target: TargetRef,
        action: BuildAction,
    ): ArtefactRef {
        assertEquals(listOf("generate"), action.stages)
        val request = reviewed(target, action, emptyMap())
        assertTrue(courseValue(sdk.check(request)).isEmpty())
        val terminal = sdk.build(request).events().use { it.toList().last() }
        assertEquals(OperationPhase.COMPLETED, terminal.phase)
        val output = courseValue(checkNotNull(terminal.terminal))
        val receipt = checkNotNull(output.primary)
        assertEquals("Course.uproject", Path.of(receipt.uri).fileName.toString())
        assertEquals(receipt.identity, sdkFixtureDigest(Path.of(receipt.uri)))
        return receipt
    }

    private fun verifyReplacedDescriptor(
        sdk: SargaSdkAdapter,
        request: BuildRequest,
        receipt: ArtefactRef,
    ) {
        val descriptor = Path.of(receipt.uri)
        val saved = Files.readAllBytes(descriptor)
        Files.writeString(descriptor, "\n", APPEND)
        try {
            assertRejected(sdk, request, "artefact.modified")
        } finally {
            Files.write(descriptor, saved)
        }
        assertTrue(courseValue(sdk.check(request)).isEmpty())
    }

    private fun assertRejected(
        sdk: SargaSdkAdapter,
        request: BuildRequest,
        diagnostic: String,
    ) {
        val validated = sdk.check(request)
        assertTrue(validated is Result.Failure, validated.toString())
        assertEquals(diagnostic, (validated as Result.Failure).diagnostics.single().code)
        val terminal = sdk.build(request).events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertEquals(diagnostic, (terminal.terminal as Result.Failure).diagnostics.single().code)
        assertTrue(terminal.outputs.isEmpty())
    }

    private fun reviewed(
        target: TargetRef,
        action: BuildAction,
        receipts: Map<String, ArtefactRef>,
    ): BuildRequest {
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
                receipts,
            )
        return request.copy(grant = grant.copy(selectionFingerprint = request.approvalFingerprint))
    }

    private fun target(): TargetRef {
        val authored = Path.of(checkNotNull(System.getenv("SARGA_UNREAL_BUILD_ADMISSION_PROJECT")))
        val project = root.toRealPath()
        val declarations = listOf("sarga.build.json", "sarga.project.json", "sarga.run.json", "course-artefacts.yaml")
        declarations.forEach { file -> Files.copy(authored.resolve(file), project.resolve(file)) }
        Files.createDirectory(project.resolve("build"))
        for (tree in listOf("src", "build/plans")) {
            Files.walk(authored.resolve(tree)).use { entries ->
                entries.forEach { file -> Files.copy(file, project.resolve(authored.relativize(file))) }
            }
        }
        val workspace = WorkspaceRef("course-build-admission", project.toUri(), 1)
        return TargetRef(
            workspace,
            ":",
            "course",
            checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE")),
            sdkFixtureDigest(project.resolve("sarga.project.json")),
            SourceDialect.KOTLIN,
        )
    }
}
