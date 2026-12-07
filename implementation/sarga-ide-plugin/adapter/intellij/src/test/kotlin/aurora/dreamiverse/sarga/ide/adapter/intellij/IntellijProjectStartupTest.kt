package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.platform.lsp.api.LspClientManager
import com.intellij.platform.lsp.api.LspServerState
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijProjectStartupTest : IntellijSdkPlatformTestCase() {
    fun testDiscoversProjectsWithoutOpenEditorsAndRefreshesTheSameClientWhenRootsChange() {
        environmentPath("SARGA_SDK_EXECUTABLE")
        val scratch = Files.createTempDirectory("sarga-intellij-startup-").toRealPath()
        val kotlin = declaredProject(scratch.resolve("scene"), SourceDialect.KOTLIN)
        val java = declaredProject(scratch.resolve("render"), SourceDialect.JAVA)
        val adapter = project.service<IntellijAdapter>()
        val manager = LspClientManager.getInstance(project)
        val provider = IntellijSourceFeatures::class.java

        ModuleRootModificationUtil.addContentRoot(module, kotlin.root)
        try {
            assertEmpty(FileEditorManager.getInstance(project).openFiles.toList())
            interact { SargaProjectStartup().execute(project) }
            val kotlinSnapshot = awaitSnapshot(kotlin.source, SourceDialect.KOTLIN)
            assertEquals(
                "main",
                kotlinSnapshot.targets
                    .single()
                    .ref.target,
            )
            val selected = kotlinSnapshot.targets.single().ref
            assertEquals(selected, interact { requests.read { it.selectTarget(selected) } }.ref)
            val retained = awaitSnapshot(kotlin.source, SourceDialect.KOTLIN, selected)
            val client = manager.getClients(provider).single { it.state == LspServerState.Running }
            assertTrue(kotlin.root.toNioPath().toRealPath() in adapter.descriptor().workspaceRoots)
            assertEquals(kotlin.root.toNioPath().toRealPath(), Path.of(retained.workspace.root))

            ModuleRootModificationUtil.addContentRoot(module, java.root)
            val javaSnapshot = awaitSnapshot(java.source, SourceDialect.JAVA)
            assertEquals(
                "main",
                javaSnapshot.targets
                    .single()
                    .ref.target,
            )
            assertEquals(retained, adapter.projectFor(kotlin.source)?.project)
            assertSame(client, manager.getClients(provider).single { it.state == LspServerState.Running })

            removeRoot(java.root)
            interact {
                withTimeout(20_000) {
                    while (adapter.projectFor(java.source) != null) delay(25)
                }
            }
            adapter.projectChanged(
                ProjectChange(javaSnapshot.workspace.root, javaSnapshot, false),
                fromLanguageServer = true,
            )
            com.intellij.util.ui.UIUtil
                .dispatchAllInvocationEvents()
            assertNull(adapter.projectFor(java.source))
            assertEquals(retained, adapter.projectFor(kotlin.source)?.project)
            assertEmpty(FileEditorManager.getInstance(project).openFiles.toList())
        } finally {
            removeRoot(java.root)
            removeRoot(kotlin.root)
            scratch.toFile().deleteRecursively()
        }
    }

    fun testReinitializedServerSynchronizesExistingRootsWithoutAnEditorOrAnotherRootsEvent() {
        val scratch = Files.createTempDirectory("sarga-intellij-reconnect-").toRealPath()
        val authored = declaredProject(scratch.resolve("scene"), SourceDialect.KOTLIN)
        val adapter = project.service<IntellijAdapter>()
        val manager = LspClientManager.getInstance(project)
        val provider = IntellijSourceFeatures::class.java

        ModuleRootModificationUtil.addContentRoot(module, authored.root)
        try {
            interact { SargaProjectStartup().execute(project) }
            val first = awaitSnapshot(authored.source, SourceDialect.KOTLIN)
            manager.stopClients(provider)
            interact {
                withTimeout(20_000) {
                    while (manager.getClients(provider).any {
                            it.state == LspServerState.Running || it.state == LspServerState.Initializing
                        }
                    ) {
                        delay(25)
                    }
                }
            }

            adapter.projectChanged(ProjectChange(first.workspace.root, null, false))
            UIUtil.dispatchAllInvocationEvents()
            assertNull(adapter.projectFor(authored.source))

            val staleDescriptor = SargaLspClientDescriptor(project, emptySet())
            manager.ensureClientStarted(provider, staleDescriptor)
            val reconnected = awaitSnapshot(authored.source, SourceDialect.KOTLIN)
            val running = manager.getClients(provider).single { it.state == LspServerState.Running }
            assertSame(staleDescriptor, running.descriptor)
            assertEquals(first.workspace.root, reconnected.workspace.root)
            assertEquals(
                "main",
                reconnected.targets
                    .single()
                    .ref.target,
            )
            assertEmpty(FileEditorManager.getInstance(project).openFiles.toList())
        } finally {
            removeRoot(authored.root)
            scratch.toFile().deleteRecursively()
        }
    }

    fun testPackagedCommandsUseTheServersNextToTheAdapterJar() {
        val supportedServers = mapOf(
            "language-server" to "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
            "debug-protocol" to "aurora.dreamiverse.sarga.ide.adapter.debugprotocol.DebugAdapterMain",
        )
        for ((server, mainClass) in supportedServers) {
            val command = sargaServerCommand(server, mainClass, "--stdio")
            val parameters = command.parametersList.list
            assertEquals("-cp", parameters[0])
            assertEquals(mainClass, parameters[2])
            assertEquals("--stdio", parameters[3])
            val libraries = Path.of(parameters[1]).parent
            assertEquals("lib", libraries.fileName.toString())
            assertEquals(server, libraries.parent.fileName.toString())
            assertEquals("servers", libraries.parent.parent.fileName.toString())
            assertTrue(Files.isRegularFile(libraries.resolve("adapter.$server.jar")))
        }
    }

    private fun awaitSnapshot(
        source: VirtualFile,
        dialect: SourceDialect,
        active: TargetRef? = null,
    ): ProjectSnapshot =
        interact {
            val adapter = project.service<IntellijAdapter>()
            withTimeout(30_000) {
                var current = adapter.projectFor(source)?.project
                while (current?.dialect != dialect || (active != null && current.active != active)) {
                    delay(25)
                    current = adapter.projectFor(source)?.project
                }
                checkNotNull(current)
            }
        }

    private fun removeRoot(root: VirtualFile) {
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.firstOrNull { it.file == root }?.let(model::removeContentEntry)
        }
    }

    private fun declaredProject(
        root: Path,
        dialect: SourceDialect,
    ): DeclaredProject {
        val source = Files.createDirectories(root.resolve("src/main/sarga")).resolve("scene.sarga")
        Files.writeString(
            source,
            if (dialect == SourceDialect.KOTLIN) "val frame = 8\n" else "int frame = 8;\n",
        )
        Files.createDirectories(root.resolve("src/main/kotlin"))
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"${root.fileName}\"\n")
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=${dialect.id}\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "${dialect.id}",
              "projects": [{"projectPath":":","directory":""}],
              "targets": [{
                "id": ":main",
                "kind": "MODEL",
                "providerClass": "example.MainModel",
                "sourceRoots": [{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]
              }]
            }
            """.trimIndent(),
        )
        return DeclaredProject(checkNotNull(VfsUtil.findFile(root, true)), checkNotNull(VfsUtil.findFile(source, true)))
    }

    private data class DeclaredProject(
        val root: VirtualFile,
        val source: VirtualFile,
    )
}
