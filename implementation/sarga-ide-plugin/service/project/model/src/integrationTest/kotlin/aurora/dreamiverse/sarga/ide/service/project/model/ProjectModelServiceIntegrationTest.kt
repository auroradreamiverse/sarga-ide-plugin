package aurora.dreamiverse.sarga.ide.service.project.model

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.OperationPhase
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleAdapter
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleConnections
import aurora.dreamiverse.sarga.ide.integration.gradle.GradleResultMapper
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.SargaSdkAdapter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

class ProjectModelServiceIntegrationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `opens a Presentation workspace without Gradle targets and tracks catalogue changes`() {
        val catalogue = presentationCatalogue()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val first = success(project.openPresentation(root.resolve(".").toUri()))
                assertEquals(root.toRealPath().toUri(), first.workspace.root)
                assertEquals(catalogue.toRealPath().toUri(), first.catalogue)
                assertEquals(first, success(project.openPresentation(root.toUri())))
                val sarga = assertInstanceOf(Result.Failure::class.java, project.open(root.toUri()))
                assertEquals("PRESENTATION_ONLY_PROJECT", sarga.diagnostics.single().code)

                Files.writeString(catalogue, "schemaVersion: 2\nlibrary: {id: workshop, title: Workshop review}\nboards: []\n")
                val changed = success(project.openPresentation(root.toUri()))
                assertEquals(first.workspace.id, changed.workspace.id)
                assertEquals(first.workspace.revision + 1, changed.workspace.revision)
                assertNotEquals(first.catalogueDigest, changed.catalogueDigest)
                project.close(changed.workspace)
                assertNotEquals(changed.workspace.id, success(project.openPresentation(root.toUri())).workspace.id)
            }
        }
    }

    @Test
    fun `shares the imported workspace identity without assigning the Sarga dialect to Presentation`() {
        presentationCatalogue()
        settings("java")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val presentation = success(project.openPresentation(root.toUri()))
                val hybrid = success(project.open(root.toUri()))
                assertEquals(SourceDialect.JAVA, hybrid.dialect)
                assertEquals(hybrid.workspace, hybrid.presentation?.workspace)
                assertEquals(presentation.workspace.id, hybrid.workspace.id)
                assertEquals(hybrid.presentation, success(project.openPresentation(root.toUri())))
            }
        }
    }

    @Test
    fun `retains a missing workspace pin for the editor to display`() {
        val lock = Files.createDirectories(root.resolve("gradle")).resolve("presentation.lock.json")
        val digest = "f".repeat(64)
        Files.writeString(lock, """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation",
            "version":"99.1.0","manifestSha256":"$digest"}""")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val discovery = success(project.openPresentation(root.toUri()))
                val installed = checkNotNull(discovery.installation)
                assertEquals("99.1.0", installed.version)
                assertEquals(digest, installed.manifestDigest)
                assertFalse(installed.available)
                assertNull(discovery.catalogue)
            }
        }
    }

    @Test
    fun removingTheCatalogueDisposesItsStandaloneWorkspace() {
        val catalogue = presentationCatalogue()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val opened = success(project.openPresentation(root.toUri()))
                Files.delete(catalogue)
                val missing = assertInstanceOf(Result.Failure::class.java, project.openPresentation(root.toUri()))
                assertEquals("PRESENTATION_PROJECT_UNAVAILABLE", missing.diagnostics.single().code)

                presentationCatalogue()
                val restored = success(project.openPresentation(root.toUri()))
                assertNotEquals(opened.workspace.id, restored.workspace.id)
                assertEquals(opened.catalogueDigest, restored.catalogueDigest)
            }
        }
    }

    @Test
    fun removingTheCatalogueKeepsTheHybridSargaProject() {
        settings("java")
        val catalogue = presentationCatalogue()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val hybrid = success(project.open(root.toUri()))
                assertEquals(catalogue.toRealPath().toUri(), hybrid.presentation?.catalogue)
                Files.delete(catalogue)

                val sarga = success(project.open(root.toUri()))
                assertEquals(hybrid.workspace.id, sarga.workspace.id)
                assertEquals(SourceDialect.JAVA, sarga.dialect)
                assertNull(sarga.presentation)

                presentationCatalogue()
                val restored = success(project.openPresentation(root.toUri()))
                assertEquals(sarga.workspace, restored.workspace)
                assertEquals(hybrid.presentation?.catalogueDigest, restored.catalogueDigest)
            }
        }
    }

    @Test
    fun reportsInvalidCatalogueFilesWithoutOpeningAnotherWorkspace() {
        val catalogue = presentationCatalogue()
        val external = Files.writeString(root.resolve("external-library.yaml"), Files.readString(catalogue))
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val invalidRoot = assertInstanceOf(
                    Result.Failure::class.java,
                    project.openPresentation(root.resolve("missing-project").toUri()),
                )
                assertEquals("project.root", invalidRoot.diagnostics.single().code)
                val original = success(project.openPresentation(root.toUri()))
                Files.delete(catalogue)
                Files.createSymbolicLink(catalogue, external)

                val linked = success(project.openPresentation(root.toUri()))
                assertNull(linked.catalogue)
                assertNull(linked.catalogueDigest)
                assertEquals(original.workspace.id, linked.workspace.id)
                assertTrue(linked.problems.any { it.code == "PRESENTATION_CATALOGUE_INVALID" })

                Files.delete(catalogue)
                Files.writeString(catalogue, "")
                val empty = success(project.openPresentation(root.toUri()))
                assertEquals(linked, empty)
                assertNull(empty.catalogue)

                Files.delete(catalogue)
                Files.createDirectory(catalogue)
                assertEquals(empty, success(project.openPresentation(root.toUri())))
            }
        }
    }

    private fun presentationCatalogue(): Path = Files.writeString(
        Files.createDirectories(root.resolve("src/main/storyboards")).resolve("library.yaml"),
        "schemaVersion: 2\nlibrary: {id: workshop, title: Workshop}\nboards: []\n",
    )

    @Test
    fun `imports a multi-module project and rebinds the project and source targets after a dialect change`() {
        val source = writeProject()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val open = success(project.open(root.toUri()))
                assertEquals(SourceDialect.KOTLIN, open.dialect)
                assertEquals(open, success(project.open(root.resolve(".").toUri())))
                assertTrue(open.targets.isEmpty())
                val unapproved = last(project.refresh(open.workspace, grant(open.workspace).copy(trusted = false)))
                assertInstanceOf(Result.Failure::class.java, unapproved)

                val load = project.refresh(open.workspace, grant(open.workspace))
                val events = load.events().use { it.toList() }
                assertEquals(events.indices.map(Int::toLong), events.map { it.sequence })
                assertTrue(events.all { it.operationId == load.id })
                assertEquals(OperationPhase.COMPLETED, events.last().phase)
                val imported = success(checkNotNull(events.last().terminal))
                assertEquals(setOf(":art", ":game"), imported.targets.map { it.ref.module }.toSet())
                val target = success(project.forSource(imported.workspace, source.toUri())).single().ref
                assertEquals(":art", target.module)
                val unsaved = source.resolveSibling("Review.sarga")
                assertEquals(target, success(project.forSource(imported.workspace, unsaved.toUri())).single().ref)
                assertTrue(success(project.forSource(imported.workspace, source.parent.resolveSibling("sargax/A.sarga").toUri())).isEmpty())
                val selected = success(project.select(target))
                assertTrue("gradle" in selected.capabilities.available)
                assertEquals(target, success(project.current(imported.workspace)).active)

                settings("java")
                val java = success(last(project.refresh(imported.workspace, grant(imported.workspace))))
                assertEquals(SourceDialect.JAVA, java.dialect)
                assertTrue(java.targets.all { it.ref.dialect == SourceDialect.JAVA })
                assertEquals(":art", java.active?.module)
                assertInstanceOf(Result.Failure::class.java, project.select(target))
                assertInstanceOf(Result.Failure::class.java, project.current(imported.workspace))

                settings("mixed")
                val failed = last(project.refresh(java.workspace, grant(java.workspace)))
                assertInstanceOf(Result.Failure::class.java, failed)
                val previous = success(project.current(java.workspace))
                assertEquals(java.targets, previous.targets)
                assertTrue(previous.problems.single().message.contains("sarga.dialect"))

                project.close(open.workspace)
                assertInstanceOf(Result.Failure::class.java, project.current(java.workspace))
                settings("kotlin")
                assertNotEquals(open.workspace.id, success(project.open(root.toUri())).workspace.id)
            }
        }
    }

    @Test
    fun `reports invalid settings during open and accepts the legacy Kotlin default`() {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                assertInstanceOf(Result.Failure::class.java, project.open(root.resolve("missing").toUri()))
                settings("invalid")
                assertInstanceOf(Result.Failure::class.java, project.open(root.toUri()))
                Files.delete(root.resolve("gradle.properties"))
                assertEquals(SourceDialect.KOTLIN, success(project.open(root.toUri())).dialect)
            }
        }
    }

    @Test
    fun reopensTheProjectInItsNewDialectWhenTheSdkHasNoPublishedDeclarations() {
        writeProject()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val previous = success(project.open(root.toUri()))
                val prepared = success(last(project.refresh(previous.workspace, grant(previous.workspace))))
                val realTarget = prepared.targets.first().ref
                assertInstanceOf(Result.Failure::class.java, project.select(realTarget.copy(target = "unknown")))
                for (location in listOf(URI("urn:course:unsaved"), URI("file:relative.sarga"))) {
                    val invalid = project.forSource(prepared.workspace, location) as Result.Failure
                    assertEquals("project.source", invalid.diagnostics.single().code)
                }

                settings("java")
                val updated = success(project.open(root.toUri()))

                assertEquals(SourceDialect.JAVA, updated.dialect)
                assertNotEquals(prepared.workspace.id, updated.workspace.id)
                assertTrue(updated.targets.isEmpty())
                assertInstanceOf(Result.Failure::class.java, project.current(prepared.workspace))
                assertInstanceOf(Result.Failure::class.java, project.select(realTarget))
            }
        }
    }

    @Test
    fun keepsThePresentationCatalogueWhenALegacySargaProjectChangesDialect() {
        writeProject()
        val catalogue = presentationCatalogue()
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val before = success(project.open(root.toUri()))
                val pinned = checkNotNull(before.presentation)
                assertEquals(SourceDialect.KOTLIN, before.dialect)

                settings("java")
                val after = success(project.open(root.toUri()))
                assertEquals(SourceDialect.JAVA, after.dialect)
                assertNotEquals(before.workspace.id, after.workspace.id)
                assertEquals(after.workspace, after.presentation?.workspace)
                assertEquals(pinned.catalogueDigest, after.presentation?.catalogueDigest)
                assertEquals(catalogue.toRealPath().toUri(), after.presentation?.catalogue)
                assertInstanceOf(Result.Failure::class.java, project.current(before.workspace))
            }
        }
    }

    @Test
    fun recognizesSargaSourcesAndBoundsUnrelatedGradlePropertiesInAPresentationWorkspace() {
        presentationCatalogue()
        val properties = root.resolve("gradle.properties")
        val sargaSources = root.resolve("src/main/sarga")
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                for (content in listOf("org.gradle.daemon=false\n", "#" + "x".repeat(65_536) + "\nsarga.dialect=java\n")) {
                    Files.writeString(properties, content)
                    val missing = assertInstanceOf(Result.Failure::class.java, project.open(root.toUri()))
                    assertEquals("PRESENTATION_ONLY_PROJECT", missing.diagnostics.single().code)
                }

                Files.delete(properties)
                Files.createDirectories(sargaSources)
                assertEquals(SourceDialect.KOTLIN, success(project.open(root.toUri())).dialect)
                Files.delete(sargaSources)
                Files.writeString(root.resolve("sarga.project.json"), "{}")
                val published = success(project.open(root.toUri()))
                assertEquals(SourceDialect.KOTLIN, published.dialect)
                assertEquals(published.workspace, published.presentation?.workspace)
            }
        }
    }

    @Test
    fun keepsTheRealGradleTargetAvailableWhenItsSelectedSdkIsMissing() {
        val source = writeProject()
        val mapper = GradleResultMapper(root.resolve("missing-sdk").toString())
        GradleAdapter(GradleConnections(mapper)).use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val project = ProjectModelService(gradle, sdk, sdk)
                val workspace = success(project.open(root.toUri())).workspace
                val approve = grant(workspace)
                listOf(
                    approve.copy(action = ":art:sargaCompile__main"),
                    approve.copy(confirmation = ""),
                    approve.copy(workspace = workspace.copy(revision = workspace.revision + 1)),
                ).forEach { invalid ->
                    val rejection = last(project.refresh(workspace, invalid)) as Result.Failure
                    assertEquals("project.unapproved", rejection.diagnostics.single().code)
                }
                val imported = success(last(project.refresh(workspace, approve)))
                val target = success(project.forSource(imported.workspace, source.toUri())).single().ref
                val selected = success(project.select(target))
                assertEquals(setOf("gradle"), selected.capabilities.available)
                val unavailable = selected.capabilities.unavailable.getValue("sdk")
                assertEquals("sdk.connection", unavailable.code)
                assertTrue(selected.buildActions.isEmpty())
                val unrelated = project.select(target.copy(target = "absent")) as Result.Failure
                assertEquals("project.target", unrelated.diagnostics.single().code)

                for (location in listOf(URI.create("file:relative.sarga"), URI.create("urn:sarga:remote"))) {
                    val failure = project.forSource(imported.workspace, location) as Result.Failure
                    assertEquals("project.source", failure.diagnostics.single().code)
                }
                val stale = project.forSource(workspace, source.toUri()) as Result.Failure
                assertEquals("project.stale", stale.diagnostics.single().code)
                assertEquals(imported.workspace, success(project.current(imported.workspace)).workspace)
                val file = project.open(source.toUri()) as Result.Failure
                assertEquals("project.root", file.diagnostics.single().code)

                settings("java")
                val reopened = success(project.open(root.toUri()))
                assertEquals(SourceDialect.JAVA, reopened.dialect)
                assertNotEquals(imported.workspace.id, reopened.workspace.id)
                project.close(imported.workspace)
                val refresh = project.refresh(imported.workspace, grant(imported.workspace))
                val staleRefresh = last(refresh) as Result.Failure
                assertEquals("project.stale", staleRefresh.diagnostics.single().code)
                assertEquals(reopened, success(project.current(reopened.workspace)))
                assertInstanceOf(Result.Failure::class.java, project.current(imported.workspace))
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun preservesStarterTargetKindsAndPinsNativeBuildActionsToTheSelectedTarget() {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val folder = initializeStarter(sdk)
                val project = ProjectModelService(gradle, sdk, sdk)
                val workspace = success(project.open(folder.toUri())).workspace
                val imported = success(last(project.refresh(workspace, grant(workspace))))
                val byName = imported.targets.associateBy { it.ref.target }
                assertEquals(setOf("main", "smoke"), byName.keys)
                val main = byName.getValue("main")
                val tests = byName.getValue("smoke")
                assertEquals("MODEL", main.kind)
                assertEquals("TEST", tests.kind)
                assertEquals(false, main.resourceOnly)
                assertTrue(main.buildActions.isEmpty())

                val declarations = folder.resolve("sarga.project.json")
                if (Files.notExists(declarations)) {
                    val awaiting = success(project.select(main.ref))
                    val missingDeclarations = awaiting.capabilities.unavailable["native build actions"]
                    assertEquals("sdk.capability-target", missingDeclarations?.code)
                    publishStarterDeclarations(declarations)
                }
                val selected = success(project.select(main.ref))
                val compile =
                    checkNotNull(selected.buildActions.singleOrNull { it.id == "compile" }) {
                        val diagnostics = selected.buildActionDiagnostics + selected.capabilities.unavailable.values
                        "Expected compile action. $diagnostics"
                    }
                assertEquals(success(sdk.actions(main.ref)), selected.buildActions)
                assertEquals(listOf("main"), compile.roles)
                assertEquals("jvm", compile.toolchain)
                assertTrue(compile.platform.isNotBlank())
                assertTrue(selected.buildActionDiagnostics.isEmpty())
                val current = success(project.current(imported.workspace))
                assertEquals(selected, current.targets.single { it.ref == main.ref })
                assertEquals(tests, current.targets.single { it.ref == tests.ref })
                assertFalse(Files.exists(folder.resolve("build/sarga/targets/main/compiled/code.jar")))
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun preservesTheDeclaredUnrealRoleAcrossTargetSelection() {
        GradleAdapter().use { gradle ->
            SargaSdkAdapter().use { sdk ->
                val folder = initializeStarter(sdk)
                val declaration = folder.resolve("sarga.project.json")
                publishStarterDeclarations(declaration, withGameTarget = true)
                val project = ProjectModelService(gradle, sdk, sdk)
                val published = success(project.open(folder.toUri()))
                val initial = published.targets.single { it.ref.target == "main" }
                assertEquals("dedicatedServer", initial.gameTarget?.target?.role)
                assertEquals(published, success(project.open(folder.resolve(".").toUri())))
                assertFalse(Files.exists(folder.resolve(".gradle")))
                success(project.select(initial.ref))

                Files.writeString(declaration, "\n", java.nio.file.StandardOpenOption.APPEND)
                val republished = success(project.open(folder.toUri()))
                assertEquals(published.workspace.revision + 1, republished.workspace.revision)
                assertEquals("main", republished.active?.target)
                assertInstanceOf(Result.Failure::class.java, project.select(initial.ref))
                val imported = success(last(project.refresh(republished.workspace, grant(republished.workspace))))
                val main = imported.targets.single { it.ref.target == "main" }
                val tests = imported.targets.single { it.ref.target == "smoke" }
                val selected = success(project.select(main.ref))
                val game = checkNotNull(selected.gameTarget)
                assertEquals("unreal", game.engine)
                assertEquals("5.8", game.engineBaseline)
                assertEquals(":main", game.target.targetId)
                assertEquals("dedicatedServer", game.target.role)
                assertEquals("unreal-desktop", game.target.toolProfileId)
                assertEquals("1", game.target.toolProfileRevision)
                assertEquals("MODEL", selected.kind)
                assertTrue("gradle" in selected.capabilities.available)
                val current = success(project.current(imported.workspace))
                assertEquals(selected, current.targets.single { it.ref == main.ref })
                assertNull(success(project.select(tests.ref)).gameTarget)
            }
        }
    }

    private fun initializeStarter(sdk: SargaSdkAdapter): Path {
        val executable = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
        val parent = root.toRealPath().toUri()
        val workspace = WorkspaceRef("model-starter", parent, 1)
        val scaffolding = sdk.nativeScaffolding
        val query = ScaffoldStarterQuery(workspace, parent, "project", executable, SourceDialect.KOTLIN)
        val starter = success(scaffolding.starters(query)).single { it.id == "model-test" }
        val request =
            ScaffoldRequest(
                workspace,
                parent,
                "model-starter",
                query.kind,
                executable,
                query.dialect,
                null,
                emptyList(),
                emptySet(),
                emptyList(),
                wrapper = true,
                selectedStarter = starter,
            )
        val plan = success(scaffolding.preview(request))
        val approval = ActionGrant(workspace, "project.create", true, plan.fingerprint, "approved")
        return Path.of(success(scaffolding.apply(plan, approval))).toRealPath()
    }

    private fun writeProject(): Path {
        val wrapper = Files.createDirectories(root.resolve("gradle/wrapper"))
        Files.copy(Path.of("../../../../gradle/wrapper/gradle-wrapper.properties"), wrapper.resolve("gradle-wrapper.properties"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"review\"\ninclude(\":art\", \":game\")\n")
        settings("kotlin")
        for (module in listOf("art", "game")) {
            val directory = Files.createDirectories(root.resolve(module))
            Files.writeString(directory.resolve("build.gradle.kts"), "tasks.register(\"sargaCompile__main\")\n")
            Files.createDirectories(directory.resolve("src/main/sarga"))
        }
        return Files.writeString(root.resolve("art/src/main/sarga/Parts.sarga"), "val parts = listOf(\"band\", \"stone\")\n")
    }

    private fun settings(dialect: String) {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=$dialect\n")
    }

    private fun grant(workspace: WorkspaceRef): ActionGrant =
        ActionGrant(workspace, "gradle.import", true, "", "approved")

    private fun <T> last(operation: Operation<T>): Result<T> =
        operation.events().use { checkNotNull(it.toList().last().terminal) }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}

private fun publishStarterDeclarations(
    file: Path,
    withGameTarget: Boolean = false,
) {
    val game =
        if (withGameTarget) {
            """,
            "gameTarget": {
              "engine": "unreal", "engineBaseline": "5.8", "role": "dedicatedServer",
              "platform": "Mac", "abi": "arm64", "toolProfileId": "unreal-desktop", "toolProfileRevision": "1"
            }"""
        } else {
            ""
        }
    Files.writeString(
        file,
        """
        {
          "schemaVersion": 1,
          "projects": [{"directory": "", "projectPath": ":"}],
          "targets": [
            {"id": ":main", "kind": "MODEL", "providerClass": "example.MainModel"$game},
            {"id": ":smoke", "kind": "TEST", "testMainClass": "example.SmokeKt"}
          ]
        }
        """.trimIndent(),
    )
}
