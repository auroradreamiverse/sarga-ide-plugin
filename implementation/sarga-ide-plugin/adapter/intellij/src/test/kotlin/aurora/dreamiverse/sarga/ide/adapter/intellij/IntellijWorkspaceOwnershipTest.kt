package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertNotEquals
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

internal class IntellijWorkspaceOwnershipTest : IntellijSdkPlatformTestCase() {
    private val adapter get() = project.service<IntellijAdapter>()

    fun testDeepestPublishedProjectOwnsEachSourceAndAliasUsesTheCanonicalRoot() =
        withRoots { fixture ->
            val alias = Files.createSymbolicLink(fixture.scratch.resolve("alias"), fixture.nested)
            val outside = Files.writeString(fixture.scratch.resolve("notes.txt"), "Other workspace")
            publish(fixture.outerModel)
            publish(fixture.nestedModel)
            val outer = requireFile(fixture.outerFile)
            val nested = requireFile(fixture.nestedFile)
            val linked = requireFile(alias.resolve(fixture.nestedFile.fileName))
            assertEquals(fixture.outerModel.workspace, adapter.projectFor(outer)?.project?.workspace)
            assertEquals(fixture.nestedModel.workspace, adapter.projectFor(nested)?.project?.workspace)
            assertEquals(fixture.nestedModel.workspace, adapter.projectFor(linked)?.project?.workspace)
            assertNull(adapter.projectFor(requireFile(outside)))
            assertNull(adapter.projectFor(LightVirtualFile("UNSAVED.sarga", "package sample")))
            remove(fixture.nestedModel.workspace)
            assertEquals(fixture.outerModel.workspace, adapter.projectFor(nested)?.project?.workspace)
        }

    fun testNestedProjectUsesItsOwnDialectEvenWhenAnotherWorkspaceReopens() =
        withRoots { fixture ->
            publish(fixture.outerModel)
            publish(fixture.nestedModel)
            val editors = FileEditorManager.getInstance(project)
            val outer = requireFile(fixture.outerFile)
            val inner = requireFile(fixture.nestedFile)
            editors.openTextEditor(OpenFileDescriptor(project, outer, 0), true)
            editors.openTextEditor(OpenFileDescriptor(project, inner, 0), true)
            assertEquals(SourceDialect.KOTLIN, adapter.dialect(outer))
            assertEquals(SourceDialect.JAVA, adapter.dialect(inner))
            val refreshed = fixture.outerModel.copy(workspace = fixture.outerModel.workspace.copy(revision = 3))
            publish(refreshed)
            assertEquals(SourceDialect.JAVA, adapter.dialect(inner))
            assertEquals(refreshed.workspace, adapter.projectFor(outer)?.project?.workspace)
            remove(fixture.nestedModel.workspace)
            assertEquals(SourceDialect.KOTLIN, adapter.dialect(inner))
        }

    fun testProjectInventoryPublishesOnlyActualSnapshotChangesAndIgnoresInvalidRootSchemes() =
        withRoots { fixture ->
            val emitted = mutableListOf<URI>()
            val listener = project.messageBus.connect(testRootDisposable)
            listener.subscribe(
                IntellijInventoryListener.TOPIC,
                object : IntellijInventoryListener {
                    override fun projectChanged(root: URI) {
                        if (root == fixture.outerModel.workspace.root) emitted += root
                    }
                },
            )
            try {
                publish(fixture.outerModel)
                publish(fixture.outerModel)
                val updated = fixture.outerModel.copy(dialect = SourceDialect.JAVA)
                publish(updated)
                val invalid = URI("https://course.invalid/root")
                adapter.projectChanged(ProjectChange(invalid, updated, false), fromLanguageServer = true)
                UIUtil.dispatchAllInvocationEvents()
                assertFalse(adapter.snapshots().any { it.workspace.root == invalid })
                remove(fixture.outerModel.workspace)
                assertEquals(List(3) { fixture.outerModel.workspace.root }, emitted)
            } finally {
                listener.disconnect()
            }
        }

    fun testOpenValidProjectRetainsTheNewestSnapshotWhenOlderScaffoldDiscoveryFails() =
        withRoots { fixture ->
            val selected = fixture.outerModel
            val newer = selected.copy(workspace = selected.workspace.copy(revision = 4))
            publish(newer)
            adapter.retainProjectAfterDiscoveryFailure(selected)
            UIUtil.dispatchAllInvocationEvents()
            val found = checkNotNull(adapter.projectFor(requireFile(fixture.outerFile)))
            assertEquals(newer, found.project)
            assertFalse(found.needsImport)
        }

    fun testFailedDiscoveryRestoresTheLastUsableProjectAndMarksItForImport() =
        withRoots { fixture ->
            val selected = fixture.outerModel
            val broken =
                selected.copy(
                    workspace = selected.workspace.copy(revision = 3),
                    problems =
                        listOf(
                            Diagnostic("SCHEMA_INVALID", "ERROR", "Restore the module declaration.", null, null, null),
                        ),
                )
            for (known in listOf(broken, null)) {
                if (known == null) remove(selected.workspace) else publish(known)
                adapter.retainProjectAfterDiscoveryFailure(selected)
                UIUtil.dispatchAllInvocationEvents()
                val found = checkNotNull(adapter.projectFor(requireFile(fixture.outerFile)))
                assertEquals(selected, found.project)
                assertTrue(found.needsImport)
            }
        }

    fun testRemovingAContentRootDropsItsSnapshotAndItsLateServerNotifications() =
        withRoots { fixture ->
            val nested = requireFile(fixture.nested)
            adapter.observeProjectRoots()
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.addContentRoot(module, nested)
            UIUtil.dispatchAllInvocationEvents()
            assertTrue(adapter.descriptor().workspaceRoots.contains(fixture.nested))
            adapter.projectChanged(
                ProjectChange(fixture.nestedModel.workspace.root, fixture.nestedModel, false),
                fromLanguageServer = true,
            )
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(fixture.nestedModel, adapter.projectFor(requireFile(fixture.nestedFile))?.project)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.firstOrNull { it.file == nested }?.let(model::removeContentEntry)
            }
            UIUtil.dispatchAllInvocationEvents()
            assertFalse(adapter.descriptor().workspaceRoots.contains(fixture.nested))
            assertNull(adapter.projectFor(requireFile(fixture.nestedFile)))
            adapter.projectChanged(
                ProjectChange(fixture.nestedModel.workspace.root, fixture.nestedModel, false),
                fromLanguageServer = true,
            )
            UIUtil.dispatchAllInvocationEvents()
            assertNull(adapter.projectFor(requireFile(fixture.nestedFile)))
        }

    fun testRemovingAStandalonePresentationRootNotifiesTheProjectInventory() =
        withRoots { fixture ->
            val nested = requireFile(fixture.nested)
            val catalogue =
                Files
                    .createDirectories(
                        fixture.nested.resolve("src/main/storyboards"),
                    ).resolve("library.yaml")
            Files.writeString(catalogue, "schemaVersion: 2\nlibrary: {id: courtyard, title: Courtyard}\nboards: []\n")
            val file = requireFile(catalogue)
            val events = mutableListOf<URI>()
            project.messageBus.connect(testRootDisposable).subscribe(
                IntellijInventoryListener.TOPIC,
                object : IntellijInventoryListener {
                    override fun projectChanged(root: URI) {
                        events.add(root)
                    }
                },
            )
            adapter.observeProjectRoots()
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.addContentRoot(module, nested)
            awaitDiscovery { adapter.projectFor(file)?.presentation?.catalogue == catalogue.toUri() }
            val snapshot = checkNotNull(adapter.projectFor(file)?.presentation)
            val before = events.count { it == snapshot.workspace.root }

            dropContentRoot(nested)
            awaitDiscovery { adapter.projectFor(file) == null }
            UIUtil.dispatchAllInvocationEvents()

            assertEquals(before + 1, events.count { it == snapshot.workspace.root })
        }

    fun testRemovingANestedContentRootKeepsThePublishedProjectUnderItsEnclosingRoot() =
        withRoots { fixture ->
            val outer = requireFile(Path.of(fixture.outerModel.workspace.root))
            val nested = requireFile(fixture.nested)
            val file = requireFile(fixture.nestedFile)
            adapter.observeProjectRoots()
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.addContentRoot(module, outer)
            try {
                ModuleRootModificationUtil.addContentRoot(module, nested)
                UIUtil.dispatchAllInvocationEvents()
                publish(fixture.outerModel)
                publish(fixture.nestedModel)
                dropContentRoot(nested)
                UIUtil.dispatchAllInvocationEvents()
                assertFalse(adapter.descriptor().workspaceRoots.contains(fixture.nested))
                assertTrue(adapter.descriptor().workspaceRoots.contains(outer.toNioPath()))
                assertEquals(fixture.nestedModel, adapter.projectFor(file)?.project)
                val refreshed = fixture.nestedModel.copy(workspace = fixture.nestedModel.workspace.copy(revision = 3))
                adapter.projectChanged(
                    ProjectChange(refreshed.workspace.root, refreshed, false),
                    fromLanguageServer = true,
                )
                UIUtil.dispatchAllInvocationEvents()
                assertEquals(refreshed, adapter.projectFor(file)?.project)
                assertEquals(SourceDialect.JAVA, adapter.dialect(file))
            } finally {
                dropContentRoot(outer)
            }
        }

    fun testRepeatedProjectRootObservationPublishesOneRemovalAndRejectsLateDiscoveryRecovery() =
        withRoots { fixture ->
            val nested = requireFile(fixture.nested)
            val file = requireFile(fixture.nestedFile)
            publishDeclarations(fixture.nested, SourceDialect.JAVA)
            adapter.observeProjectRoots()
            adapter.observeProjectRoots()
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.addContentRoot(module, nested)
            awaitDiscovery { adapter.dialect(file) == SourceDialect.JAVA }
            val snapshot = checkNotNull(adapter.projectFor(file)?.project)
            val events = mutableListOf<URI>()
            project.messageBus.connect(testRootDisposable).subscribe(
                IntellijInventoryListener.TOPIC,
                object : IntellijInventoryListener {
                    override fun projectChanged(root: URI) {
                        if (root == snapshot.workspace.root) events += root
                    }
                },
            )

            dropContentRoot(nested)
            awaitDiscovery { adapter.projectFor(file) == null }
            adapter.retainProjectAfterDiscoveryFailure(snapshot)
            UIUtil.dispatchAllInvocationEvents()

            assertEquals(listOf(snapshot.workspace.root), events)
            assertNull(adapter.projectFor(file))
        }

    fun testReaddingAnIntelliJContentRootAllowsOnlyTheNewPublishedSargaWorkspaceToOwnIt() =
        withRoots { fixture ->
            val folder = requireFile(fixture.nested)
            val source = requireFile(fixture.nestedFile)
            publishDeclarations(fixture.nested, SourceDialect.JAVA)
            adapter.observeProjectRoots()
            UIUtil.dispatchAllInvocationEvents()
            ModuleRootModificationUtil.addContentRoot(module, folder)
            awaitDiscovery { adapter.dialect(source) == SourceDialect.JAVA }
            val previous = checkNotNull(adapter.projectFor(source)?.project)

            dropContentRoot(folder)
            awaitDiscovery { adapter.projectFor(source) == null }
            adapter.projectChanged(ProjectChange(previous.workspace.root, previous, false), fromLanguageServer = true)
            UIUtil.dispatchAllInvocationEvents()
            assertNull(adapter.projectFor(source))

            publishDeclarations(fixture.nested, SourceDialect.KOTLIN)
            ModuleRootModificationUtil.addContentRoot(module, folder)
            awaitDiscovery { adapter.dialect(source) == SourceDialect.KOTLIN }

            val current = checkNotNull(adapter.projectFor(source)?.project)
            assertEquals(previous.workspace.root, current.workspace.root)
            assertNotEquals(previous.workspace.id, current.workspace.id)
        }

    fun testDisposedAdapterDropsItsOwnerMapAndDoesNotReuseItsSelectedProject() =
        withRoots { fixture ->
            val isolated = IntellijAdapter(project)
            val workspace = fixture.nestedModel.workspace
            isolated.projectChanged(ProjectChange(workspace.root, fixture.nestedModel, false))
            UIUtil.dispatchAllInvocationEvents()
            val source = requireFile(fixture.nestedFile)
            assertEquals(workspace, isolated.projectFor(source)?.project?.workspace)
            isolated.dispose()
            assertNull(isolated.projectFor(source))
            assertEmpty(isolated.snapshots())
        }

    fun testLanguageClientAdvertisesExplicitFolderNamesIncludingAnUnnamedFilesystemRoot() =
        withRoots { fixture ->
            val uncategorized = checkNotNull(fixture.scratch.root)
            val folders =
                SargaLspClientDescriptor(
                    project,
                    linkedSetOf(uncategorized, fixture.nested),
                ).createInitializeParams().workspaceFolders
            assertEquals(
                listOf(uncategorized.toUri().toString(), fixture.nested.toUri().toString()),
                folders.map { it.uri },
            )
            assertEquals(listOf(uncategorized.toString(), fixture.nested.fileName.toString()), folders.map { it.name })
        }

    private fun awaitDiscovery(ready: () -> Boolean) {
        interact(20_000) {
            withTimeout(15_000) {
                while (!ready()) delay(25)
            }
        }
    }

    private fun publishDeclarations(
        root: Path,
        dialect: SourceDialect,
    ) {
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=${dialect.id}\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion": 1,
              "dialect": "${dialect.id}",
              "projects": [{"projectPath":":","directory":""}],
              "targets": []
            }
            """.trimIndent(),
        )
    }

    private fun dropContentRoot(file: VirtualFile) {
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.firstOrNull { it.file == file }?.let(model::removeContentEntry)
        }
    }

    private fun publish(model: ProjectSnapshot) {
        adapter.projectChanged(ProjectChange(model.workspace.root, model, false))
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun remove(workspace: WorkspaceRef) {
        adapter.projectChanged(ProjectChange(workspace.root, null, false))
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun requireFile(path: Path): VirtualFile = checkNotNull(VfsUtil.findFile(path, true))

    private fun withRoots(check: (WorkspaceFixture) -> Unit) {
        val scratch = Files.createTempDirectory("sarga-workspace-roots-").toRealPath()
        val fixture = WorkspaceFixture(scratch)
        try {
            check(fixture)
        } finally {
            val manager = FileEditorManager.getInstance(project)
            manager.openFiles.filter { Path.of(it.path).startsWith(scratch) }.forEach(manager::closeFile)
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.contentEntries.filter { it.file?.path == fixture.nested.toString() }.forEach(
                    model::removeContentEntry,
                )
            }
            remove(fixture.nestedModel.workspace)
            remove(fixture.outerModel.workspace)
            scratch.toFile().deleteRecursively()
        }
    }

    private class WorkspaceFixture(
        val scratch: Path,
    ) {
        private val main = Files.createDirectory(scratch.resolve("course"))
        val nested = Files.createDirectory(main.resolve("standalone"))
        val outerFile = Files.writeString(main.resolve("Course.sarga"), "package course\n")
        val nestedFile = Files.writeString(nested.resolve("Standalone.sarga"), "package standalone;\n")
        val outerModel =
            ProjectSnapshot(
                WorkspaceRef("course", main.toUri(), 1),
                SourceDialect.KOTLIN,
                emptyList(),
                null,
                emptyList(),
            )
        val nestedModel =
            ProjectSnapshot(
                WorkspaceRef("standalone", nested.toUri(), 2),
                SourceDialect.JAVA,
                emptyList(),
                null,
                emptyList(),
            )
    }
}
