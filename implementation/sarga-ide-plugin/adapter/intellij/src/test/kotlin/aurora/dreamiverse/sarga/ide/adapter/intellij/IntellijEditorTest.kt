package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

class IntellijEditorTest : BasePlatformTestCase() {
    fun testSargaFileTypeProvidesNativePsiAndRegisteredActions() {
        val content = "val ringRadius = 7"
        val file = myFixture.configureByText("ring.sarga", content)

        assertSame(SargaFileType, FileTypeManager.getInstance().getFileTypeByExtension("sarga"))
        assertTrue(file is SargaPsiFile)
        assertEquals(content, file.text)
        System.getProperty("sarga.intellij.zip")?.let(::assertInstalledReleaseArchive)
        val menu = ActionManager.getInstance()
        for (id in listOf("Sarga.NewProject", "Sarga.Debug", "Sarga.Tests", "Sarga.Storyboard", "Sarga.Delivery")) {
            assertNotNull(id, menu.getAction(id))
        }
    }

    private fun assertInstalledReleaseArchive(path: String) {
        val installed = checkNotNull(PluginManagerCore.getPlugin(PluginId.getId("aurora.dreamiverse.sarga.ide")))
        ZipFile(Path.of(path).toFile()).use { archive ->
            val relative = "lib/adapter.intellij-${installed.version}.jar"
            val packaged = archive.getEntry("adapter.intellij/$relative")
            val nativeJar = installed.pluginPath.resolve(relative)
            val same =
                archive.getInputStream(packaged).use { expected ->
                    Files.newInputStream(nativeJar).use { actual ->
                        expected.readAllBytes().contentEquals(actual.readAllBytes())
                    }
                }
            assertTrue("IntelliJ must load the JAR installed from the selected release archive", same)
        }
    }

    fun testProjectDialectSelectsThePackagedGrammarForOnlyThatRoot() {
        val folder = Files.createTempDirectory("sarga-intellij-grammar-")
        try {
            val kotlinRoot = Files.createDirectory(folder.resolve("ring"))
            val javaRoot = Files.createDirectory(folder.resolve("ring-studio"))
            val kotlinSource = Files.writeString(kotlinRoot.resolve("build.sarga"), "val radius = 7")
            val javaSource = Files.writeString(javaRoot.resolve("build.sarga"), "int radius = 7;")
            val kotlinFile = checkNotNull(VfsUtil.findFile(kotlinSource, true))
            val javaFile = checkNotNull(VfsUtil.findFile(javaSource, true))
            val adapter = project.service<IntellijAdapter>()
            val kotlin = WorkspaceRef("ring", kotlinRoot.toUri(), 1)
            val java = WorkspaceRef("ring-studio", javaRoot.toUri(), 1)
            adapter.projectChanged(ProjectChange(kotlin.root, ProjectSnapshot(kotlin, SourceDialect.KOTLIN, emptyList(), null, emptyList()), false))
            adapter.projectChanged(ProjectChange(java.root, ProjectSnapshot(java, SourceDialect.JAVA, emptyList(), null, emptyList()), false))
            UIUtil.dispatchAllInvocationEvents()

            assertEquals(SourceDialect.KOTLIN, adapter.dialect(kotlinFile))
            assertEquals(SourceDialect.JAVA, adapter.dialect(javaFile))
            val scheme = EditorColorsManager.getInstance().globalScheme
            val factory = EditorHighlighterFactory.getInstance()
            val kotlinTokens = factory.createEditorHighlighter(kotlinFile, scheme, project)
            val javaTokens = factory.createEditorHighlighter(javaFile, scheme, project)
            kotlinTokens.setText("val radius = 7")
            javaTokens.setText("int radius = 7;")
            assertEquals(3, kotlinTokens.createIterator(0).end)
            assertEquals(3, javaTokens.createIterator(0).end)

            val switched = kotlin.copy(revision = 2)
            adapter.projectChanged(ProjectChange(kotlin.root, ProjectSnapshot(switched, SourceDialect.JAVA, emptyList(), null, emptyList()), false))
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(2L, adapter.projectFor(kotlinFile)?.project?.workspace?.revision)
            assertEquals(SourceDialect.JAVA, adapter.dialect(kotlinFile))
            assertEquals(java, adapter.projectFor(javaFile)?.project?.workspace)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}
