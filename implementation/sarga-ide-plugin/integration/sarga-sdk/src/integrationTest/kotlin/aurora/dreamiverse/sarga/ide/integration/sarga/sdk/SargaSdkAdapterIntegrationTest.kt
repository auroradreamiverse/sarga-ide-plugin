package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CaptureRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.InspectionQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PresentationReceiptRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestinationQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.StoryboardReceiptOwner
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
class SargaSdkAdapterIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `binds the installed SDK and exposes discovered commands`() {
        val gallery = Files.createDirectory(directory.resolve("gallery"))
        val target = target().let { it.copy(workspace = it.workspace.copy(root = gallery.toUri())) }
        val sessions = SdkBindings()
        SargaSdkAdapter(sessions).use { adapter ->
            val providers = value(adapter.bind(target))
            val capabilities = value(providers.project.capabilities(target))

            assertTrue(capabilities.revision.isNotBlank())
            assertTrue("modules list" in capabilities.available)
            assertTrue("compile" in capabilities.available)
            assertTrue("run pipeline list" in capabilities.available)
            assertTrue(capabilities.available.any { it.startsWith("sarga.") })

            val newer = target.copy(workspace = target.workspace.copy(revision = target.workspace.revision + 1))
            val refreshed = value(adapter.capabilities(newer))
            assertEquals(capabilities.revision, refreshed.revision)
            val moduleRoot = Files.createDirectory(gallery.resolve("render"))
            val module = target.copy(workspace = target.workspace.copy(root = moduleRoot.toUri()))
            assertEquals(capabilities.revision, value(adapter.capabilities(module)).revision)

            val sibling = Files.createDirectory(directory.resolve("other-gallery"))
            val other = target.copy(workspace = target.workspace.copy(root = sibling.toUri()))
            assertEquals(capabilities.revision, value(adapter.capabilities(other)).revision)
            val foreign = providers.project.capabilities(other) as Result.Failure
            assertEquals("sdk.workspace", foreign.diagnostics.single().code)
            val active =
                setOf(
                    target.workspace to target.sdk,
                    newer.workspace to newer.sdk,
                    module.workspace to module.sdk,
                    other.workspace to other.sdk,
                )
            assertEquals(active, sessions.pinnedSdk.keys)
            adapter.close(target.workspace)
            assertEquals(setOf(other.workspace to other.sdk), sessions.pinnedSdk.keys)
            adapter.close()
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
    fun reportsTheMissingEditorProtocolOnTheLegacyInstalledSdk() {
        val target = target().copy(sdk = checkNotNull(System.getenv("SARGA_LEGACY_SDK_EXECUTABLE")))
        SargaSdkAdapter().use { adapter ->
            val providers = value(adapter.bind(target))
            val source = SourceSnapshot(target, directory.resolve("Review.sarga").toUri(), 1L, "val review = true")
            val missing = providers.language.analyse(source) as Result.Failure

            assertEquals("sdk.unsupported", missing.diagnostics.single().code)
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun discoversTheSameInstalledSdkFromItsDirectoryAndDefaultName() {
        SargaSdkAdapter().use { adapter ->
            val installed = target().copy(sdk = System.getenv("SARGA_HOME"))
            val explicit = value(adapter.capabilities(installed))
            val selected = value(adapter.capabilities(installed.copy(sdk = "sarga")))
            assertEquals(explicit, selected)
            assertTrue("modules list" in selected.available)

            val java = value(adapter.capabilities(installed.copy(dialect = SourceDialect.JAVA)))
            val editorFeatures =
                setOf(
                    "source analysis",
                    "source navigation",
                    "source descriptions",
                    "editor edit previews",
                    "contextual completion",
                )
            val common = explicit.available.filterNot { it.startsWith("editor.") || it in editorFeatures }.toSet()
            assertEquals(common + setOf("editor.analyze", "source analysis"), java.available)
            assertTrue("source analysis" !in java.unavailable)
            assertTrue(java.unavailable.keys.containsAll(editorFeatures - "source analysis"))
        }
    }

    @Test
    fun rejectsInvalidSdkSelectionsWithoutPinningAnExecutable() {
        val sessions = SdkBindings()
        val target = target()
        val emptyInstall = Files.createDirectory(directory.resolve("empty-sdk"))
        val javaBin = Path.of(System.getProperty("java.home"), "bin")
        val java = listOf("java", "java.exe").map(javaBin::resolve).first(Files::isExecutable)
        val cases =
            mapOf(
                "sdk/preview" to "Select the installed Sarga executable or SDK directory.",
                emptyInstall.toString() to "No Sarga executable exists",
                directory.resolve("missing-sdk").toString() to "Sarga SDK is not executable",
                java.toString() to "did not identify itself as the Sarga SDK",
            )
        SargaSdkAdapter(sessions).use { adapter ->
            for ((selection, message) in cases) {
                val diagnostic =
                    (
                        adapter.capabilities(
                            target.copy(sdk = selection),
                        ) as Result.Failure
                    ).diagnostics.single()
                assertEquals("sdk.connection", diagnostic.code)
                assertTrue(diagnostic.message.contains(message), diagnostic.message)
            }
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    @EnabledOnOs(OS.MAC)
    fun explainsWhenTheSelectedExecutableExitsWithoutDiagnosticOutput() {
        val executable = Path.of("/usr/bin/false").toRealPath()
        val selected = target().copy(sdk = executable.toString())
        val sessions = SdkBindings()
        SargaSdkAdapter(sessions).use { adapter ->
            val failure = adapter.bind(selected) as Result.Failure
            val diagnostic = failure.diagnostics.single()
            assertEquals("sdk.connection", diagnostic.code)
            assertTrue(diagnostic.message.contains("exited with code 1"))
            assertTrue(diagnostic.message.contains(executable.toString()))
            assertTrue(sessions.pinnedSdk.isEmpty())
        }
    }

    @Test
    fun refusesUnknownRunControlsAndNeverInspectsOrCapturesAnUnownedProcess() {
        val target = target()
        val build =
            ArtefactRef(
                directory.resolve("retained-course.splan").toUri(),
                "sarga-plan-archive",
                "course-build",
                target,
                null,
                null,
            )
        val run = RunRef("previous-course-session", build, "local", "preview", "0")
        val grant =
            ActionGrant(target.workspace, "inspection.capture", true, target.graphFingerprint, "Review Course preview")

        SargaSdkAdapter().use { adapter ->
            val missingSdk = target.copy(sdk = directory.resolve("removed-sdk").toString())
            val unbound = run.copy(build = build.copy(target = null))
            val disconnected = run.copy(build = build.copy(target = missingSdk))
            for ((candidate, expected) in listOf(unbound to "sdk.run-unknown", disconnected to "sdk.connection")) {
                assertEquals("sdk.run-unknown", failureCode(adapter.stop(candidate)))
                assertEquals("sdk.run-unknown", failureCode(adapter.resumeInputs(candidate)))
                assertEquals(
                    expected,
                    failureCode(adapter.inspect(InspectionQuery(candidate, null, null, emptySet(), null))),
                )
                assertEquals(expected, failureCode(adapter.openNative(candidate, "insights", grant)))
                assertCaptureDenied(adapter, candidate, grant, expected)
            }

            assertEquals(
                "sdk.unsupported",
                failureCode(adapter.inspect(InspectionQuery(run, null, null, emptySet(), null))),
            )
            assertEquals("sdk.run-inactive", failureCode(adapter.stop(run)))
            assertEquals("sdk.run-unknown", failureCode(adapter.resumeInputs(run)))
            assertEquals("sdk.unsupported", failureCode(adapter.openNative(run, "insights", grant)))
            assertCaptureDenied(adapter, run, grant, "sdk.unsupported")
            assertTrue(Files.notExists(directory.resolve("build")))
        }
    }

    @Test
    fun requiresAnExactInstalledTargetAndReviewToOpenSavedRuntimeEvidence() {
        val target = target()
        val receipt =
            ArtefactRef(
                directory.resolve("course.utrace").toUri(),
                "sarga-unreal-insights",
                "course-trace",
                target,
                null,
                null,
            )
        val grant =
            ActionGrant(target.workspace, "inspection.open-native", false, receipt.identity, "Review saved trace")
        val missingSdk = target.copy(sdk = directory.resolve("removed-sdk").toString())

        SargaSdkAdapter().use { adapter ->
            assertEquals(
                "sdk.runtime-receipt",
                failureCode(adapter.openSavedInsights(receipt.copy(target = null), grant)),
            )
            assertEquals(
                "sdk.connection",
                failureCode(adapter.openSavedInsights(receipt.copy(target = missingSdk), grant)),
            )
            assertEquals("sdk.unapproved", failureCode(adapter.openSavedInsights(receipt, grant)))
            assertTrue(Files.notExists(directory.resolve("build")))
        }
    }

    @Test
    fun refusesToInferANativeEntryBeforeTheOwningProjectPublishesItsGraph() {
        val target = target()
        val path = Files.writeString(directory.resolve("Course.sarga"), "package example\nclass CoursePlan")
        val authored = SourceSnapshot(target, path.toUri(), 1, Files.readString(path))

        SargaSdkAdapter().use { adapter ->
            assertEquals("sdk.native-source-entry", failureCode(adapter.nativeSourceEntry(authored, null)))
            assertTrue(value(adapter.sourceRunEntries(authored, null)).isEmpty())
            assertTrue(value(adapter.sourcePipelineUses(authored, null, ownsSource = true)).isEmpty())
            assertTrue(Files.notExists(directory.resolve("build")))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_HOME", matches = ".+")
    fun providesTheInstalledGradleRepositoryAndKeepsLocalRunReviewAvailable() {
        val selected = target()
        val installed = Path.of(checkNotNull(System.getenv("SARGA_HOME"))).toRealPath()
        SargaSdkAdapter().use { adapter ->
            val home = checkNotNull(adapter.installedGradleHome())
            assertEquals(installed, home)
            assertTrue(Files.isDirectory(home.resolve("build-support/maven")))

            val local = value(adapter.destinations(selected)).single()
            val request = RunDestinationQuery(selected, legacyOnly = true)
            assertEquals(listOf(local), value(adapter.destinationOptions(request)))
            val unbuilt = value(adapter.resolve(sdkLocalLaunchRequest(selected)))
            assertEquals(local, unbuilt.destination)
            assertEquals("sdk.run-build-required", unbuilt.prerequisites.single().code)
            assertEquals(null, unbuilt.resolvedBuild)
            assertTrue(Files.notExists(directory.resolve("build")))

            val missing = selected.workspace.copy(root = directory.resolve("removed-project").toUri())
            assertEquals("sdk.connection", failureCode(adapter.declaredTargets(missing, selected.dialect)))
        }
    }

    @Test
    fun keepsSdkSelectionDiagnosticsAcrossReviewAndExecutionEntryPoints() {
        val selected = target()
        val missing = selected.copy(sdk = directory.resolve("removed-sdk").toString())
        val path = Files.writeString(directory.resolve("Review.sarga"), "package example\nclass Review")
        val source = SourceSnapshot(missing, path.toUri(), 1L, Files.readString(path))
        val buildGrant = ActionGrant(missing.workspace, "compile", true, missing.graphFingerprint, "Review compile")
        val build = BuildRequest(missing, "main", "main", "jvm", "any", null, "compile", buildGrant)
        val launch = sdkLocalLaunchRequest(selected)
        SargaSdkAdapter().use { adapter ->
            val menu = value(adapter.resolve(launch))
            val missingLaunch = menu.copy(request = launch.copy(target = missing))
            val expected = (adapter.capabilities(missing) as Result.Failure).diagnostics.single()
            val calls =
                mapOf(
                    "source run entry" to adapter.sourceRunEntries(source, null),
                    "native source entry" to adapter.nativeSourceEntry(source, null),
                    "source pipeline links" to adapter.sourcePipelineUses(source, null, ownsSource = true),
                    "build actions" to adapter.actions(missing),
                    "build check" to adapter.check(build),
                    "destination options" to adapter.destinationOptions(RunDestinationQuery(missing)),
                    "destinations" to adapter.destinations(missing),
                    "pipeline source commands" to adapter.pipelineSources(missing.workspace, missing.sdk),
                )
            for ((action, result) in calls) {
                assertEquals(expected, (result as Result.Failure).diagnostics.single(), action)
            }
            val terminalBuild = adapter.build(build).events().use { it.toList().last() }
            val terminalRun =
                adapter
                    .launch(
                        missingLaunch,
                        missingLaunch.request.grant,
                    ).events()
                    .use { it.toList().last() }
            for (event in listOf(terminalBuild, terminalRun)) {
                assertEquals(OperationPhase.FAILED, event.phase)
                assertTrue(event.outputs.isEmpty())
                assertEquals(expected, (event.terminal as Result.Failure).diagnostics.single())
            }
            assertTrue(Files.notExists(directory.resolve("build")))
        }
    }

    @Test
    fun reopensBoardLinkedNativeEvidenceOnlyThroughTheIssuingSdkAndWorkspace() {
        val project = InstalledSdkProject(directory)
        val target = project.initialize()
        val ref =
            PresentationReceiptRef(
                StoryboardReceiptOwner.SDK,
                target.workspace.root,
                "archived-animatic",
                "a".repeat(64),
            )
        val other = Files.createDirectory(directory.resolve("other-gallery"))
        SargaSdkAdapter().use { adapter ->
            val rejected =
                listOf(
                    ref.copy(ownerKind = StoryboardReceiptOwner.PRESENTATION),
                    ref.copy(workspace = other.toUri()),
                )
            for (unowned in rejected) {
                assertEquals(
                    "PRESENTATION_RESPONSE_INVALID",
                    failureCode(adapter.openStoryboardSdkReceipt(target, unowned)),
                )
            }
            val missing = target.copy(sdk = directory.resolve("removed-sdk").toString())
            assertEquals("sdk.connection", failureCode(adapter.openStoryboardSdkReceipt(missing, ref)))

            val undeclared = adapter.openStoryboardSdkReceipt(target, ref) as Result.Failure
            assertEquals("PRESENTATION_RESPONSE_INVALID", undeclared.diagnostics.single().code)
            assertEquals(
                "Select the SDK target that produced the saved output.",
                undeclared.diagnostics.single().message,
            )
            assertTrue(Files.notExists(project.root.resolve("build")))
        }
    }

    @Test
    fun returnsTheSdkStarterAsAReviewWithoutWritingIntoTheRequestedParent() {
        val target = target()
        val request =
            ScaffoldRequest(
                target.workspace,
                directory.toUri(),
                "ReviewLab",
                "project",
                target.sdk,
                target.dialect,
                null,
                emptyList(),
                emptySet(),
                emptyList(),
                wrapper = true,
            )
        SargaSdkAdapter().use { adapter ->
            val files = value(adapter.prepareScaffold(request))
            val paths = files.map { it.relativePath }.toSet()
            assertTrue(paths.contains("settings.gradle.kts"), paths.toString())
            assertTrue(paths.contains("build.gradle.kts"), paths.toString())
            assertTrue(paths.none { it.startsWith("build/") || it.startsWith(".sarga/") }, paths.toString())
            val settings = files.single { it.relativePath == "settings.gradle.kts" }
            assertTrue(
                settings.content
                    .toByteArray()
                    .decodeToString()
                    .contains("rootProject.name = \"sarga-project\""),
            )
            assertTrue(files.single { it.relativePath == "gradlew" }.executable)
            assertTrue(Files.notExists(directory.resolve(request.name)))
            assertEquals("sdk.init", failureCode(adapter.prepareScaffold(request.copy(name = "../outside"))))
            assertEquals(
                "sdk.init",
                failureCode(adapter.prepareScaffold(request.copy(sdk = directory.resolve("removed-sdk").toString()))),
            )
        }
    }

    @Test
    fun refusesNativeSourceAndBuildActionsForAModuleOutsideTheWorkspace() {
        val project = Files.createDirectory(directory.resolve("course"))
        val outside = Files.createDirectory(directory.resolve("other-course"))
        val workspace = target().workspace.copy(root = project.toUri())
        val selected = target().copy(workspace = workspace, module = ":editor", moduleRoot = outside.toUri())
        val source = Files.writeString(outside.resolve("Course.sarga"), "package example\nclass CoursePlan")
        val authored = SourceSnapshot(selected, source.toUri(), 1, Files.readString(source))

        SargaSdkAdapter().use { adapter ->
            val build = (adapter.actions(selected) as Result.Failure).diagnostics.single()
            val launch = (adapter.nativeSourceEntry(authored, null) as Result.Failure).diagnostics.single()
            assertEquals("sdk.build-actions", build.code)
            assertEquals("sdk.native-source-entry", launch.code)
            assertEquals("The Sarga module directory must be inside the open workspace.", build.message)
            assertEquals(build.message, launch.message)
        }
    }

    private fun assertCaptureDenied(
        adapter: SargaSdkAdapter,
        run: RunRef,
        grant: ActionGrant,
        expected: String,
    ) {
        val query = InspectionQuery(run, null, null, emptySet(), null)
        val capture = adapter.capture(CaptureRequest(query, "trace", null, grant))
        val terminal = capture.events().use { it.toList().last() }
        assertEquals(OperationPhase.FAILED, terminal.phase)
        assertTrue(terminal.outputs.isEmpty())
        assertEquals(expected, failureCode(checkNotNull(terminal.terminal)))
    }

    private fun failureCode(result: Result<*>): String = (result as Result.Failure).diagnostics.single().code

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_LEGACY_SDK_EXECUTABLE", matches = ".+")
    fun distinguishesMissingLanguageCommandsFromAnUnavailableSelectedSdk() {
        val project = target().copy(sdk = checkNotNull(System.getenv("SARGA_LEGACY_SDK_EXECUTABLE")))
        val source = SourceSnapshot(project, directory.resolve("Review.sarga").toUri(), 1L, "val review = true")
        val missing = project.copy(sdk = directory.resolve("missing-sdk").toString())
        SargaSdkAdapter().use { adapter ->
            for ((feature, result) in languageCalls(adapter, source)) {
                val diagnostic = (result as Result.Failure).diagnostics.single()
                assertEquals("sdk.unsupported", diagnostic.code)
                assertTrue(diagnostic.message.contains(feature), diagnostic.message)
            }
            for ((_, result) in languageCalls(adapter, source.copy(target = missing))) {
                assertEquals("sdk.connection", (result as Result.Failure).diagnostics.single().code)
            }
        }
    }

    private fun languageCalls(
        adapter: SargaSdkAdapter,
        source: SourceSnapshot,
    ): Map<String, Result<*>> {
        val definition = SourceQuery(source, "definition", 0, null, null, null)
        return mapOf(
            "live source analysis" to adapter.analyse(source),
            "contextual symbol lookup" to adapter.symbols(source, 0),
            "source navigation" to adapter.navigate(definition),
            "source refactoring" to adapter.edit(definition.copy(action = "rename", text = "preview")),
        )
    }

    private fun target(): TargetRef {
        val workspace = WorkspaceRef("review", directory.toUri(), 1L)
        return TargetRef(
            workspace,
            ":",
            "main",
            System.getenv("SARGA_SDK_EXECUTABLE"),
            "review-1",
            SourceDialect.KOTLIN,
        )
    }

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
