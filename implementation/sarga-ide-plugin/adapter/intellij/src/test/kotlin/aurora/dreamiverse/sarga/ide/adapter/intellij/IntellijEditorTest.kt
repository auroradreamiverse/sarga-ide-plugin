package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunDestination
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.runners.ProgramRunner
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.highlighter.EditorHighlighterFactory
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.UiInterceptors
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import org.jdom.Element
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import javax.swing.JLabel
import javax.swing.JList

class IntellijEditorTest : BasePlatformTestCase() {
    fun testSargaFileTypeProvidesNativePsiAndRegisteredActions() {
        assertTrue("The IntelliJ platform fixture must run headless.", GraphicsEnvironment.isHeadless())
        val content = "val ringRadius = 7"
        val file = myFixture.configureByText("ring.sarga", content)

        assertSame(SargaFileType, FileTypeManager.getInstance().getFileTypeByExtension("sarga"))
        assertTrue(file is SargaPsiFile)
        assertEquals(content, file.text)
        assertNull(project.service<IntellijAdapter>().projectFor(file.virtualFile))
        System.getProperty("sarga.intellij.zip")?.let(::assertInstalledReleaseArchive)
        val menu = ActionManager.getInstance()
        for (id in listOf(
            "Sarga.NewProject",
            "Sarga.Debug",
            "Sarga.Tests",
            "Sarga.Storyboard",
            "Sarga.Delivery",
            "Sarga.DeliveryStatus",
        )) {
            assertNotNull(id, menu.getAction(id))
        }
    }

    fun testNativeRunConfigurationSavesTheCourseEntryAndRole() {
        val manager = RunManager.getInstance(project)
        val configuration =
            manager
                .createConfiguration("Course Desktop", SargaRunConfigurationType::class.java)
                .configuration as SargaRunConfiguration
        configuration.options.apply {
            module = ":"
            target = "course"
            destination = "local-desktop"
            role = "main"
            buildAction = "plan-archive"
            entry = ":course-play"
        }
        val xml = Element("configuration")
        configuration.writeExternal(xml)
        val reopened =
            manager
                .createConfiguration("Course Desktop", SargaRunConfigurationType::class.java)
                .configuration as SargaRunConfiguration
        reopened.readExternal(xml)
        assertEquals(
            ConfiguredRun(":", "course", "local-desktop", "main", "plan-archive", ":course-play"),
            reopened.options.selection(),
        )
    }

    fun testNativeRunSettingsKeepTheUserDestinationAndTrimEdits() {
        val configuration =
            RunManager
                .getInstance(project)
                .createConfiguration("Course Desktop", SargaRunConfigurationType::class.java)
                .configuration as SargaRunConfiguration
        assertEquals(ConfiguredRun("", "", "", "client", "compile"), configuration.options.selection())
        val editor = configuration.configurationEditor
        try {
            editor.resetFrom(configuration)
            val fields =
                UIUtil
                    .findComponentsOfType(editor.component, JLabel::class.java)
                    .mapNotNull { label ->
                        (label.labelFor as? JBTextField)?.let { field -> label.text.trimEnd(':') to field }
                    }.toMap()
            assertEquals("client", fields.getValue("Runtime role").text)
            assertEquals("compile", fields.getValue("Build action").text)
            val selections =
                mapOf(
                    "Gradle module" to ":course",
                    "Sarga target" to "desktop",
                    "Run destination" to "desktop-packaged",
                    "Runtime role" to "main",
                    "Launch entry" to ":play",
                    "Build action" to "unreal-package-course",
                )
            selections.forEach { (name, value) -> fields.getValue(name).text = " $value " }
            editor.applyTo(configuration)
            assertEquals(
                ConfiguredRun(":course", "desktop", "desktop-packaged", "main", "unreal-package-course", ":play"),
                configuration.options.selection(),
            )
            val runner = ProgramRunner.getRunner(DefaultRunExecutor.EXECUTOR_ID, configuration)
            assertTrue(runner is SargaProgramRunner)
            assertFalse(checkNotNull(runner).canRun("Debug", configuration))
        } finally {
            Disposer.dispose(editor)
        }
    }

    fun testPackagedDesktopIsTheDefaultAndOtherSdkDestinationsRemainSelectable() {
        val capabilities = CapabilitySet(emptySet(), emptyMap(), "course-sdk")
        val local = RunDestination("local", "macos", "local", "21", "arm64", capabilities)
        val desktop = local.copy(id = "desktop-packaged", launchFormats = listOf("sarga.artifact.uri"))
        val tablet = local.copy(id = "android:emulator:sarga-tablet", platform = "android")
        val withoutDesktop = listOf(local, tablet)
        assertEquals(listOf(desktop, local, tablet), packagedDesktopFirst(withoutDesktop + desktop))
        assertSame(withoutDesktop, packagedDesktopFirst(withoutDesktop))
        assertTrue(desktop.usesNativeBuild)
        assertTrue(tablet.usesNativeBuild)
        assertFalse(local.usesNativeBuild)
        assertFalse(local.copy(id = "local-desktop").usesNativeBuild)
    }

    fun testRunDestinationDialogOffersTheDefaultAlternateAndCancellationHeadlessly() {
        val requests = project.service<IntellijRequests>()
        val destinations = listOf("desktop-packaged", "local-desktop", "android:emulator:sarga-tablet")
        val title = "Sarga Run Destination"
        val scope = CoroutineScope(Dispatchers.Default)
        try {
            for ((choice, exit) in listOf(
                0 to DialogWrapper.OK_EXIT_CODE,
                2 to DialogWrapper.OK_EXIT_CODE,
                1 to DialogWrapper.CANCEL_EXIT_CODE,
            )) {
                UiInterceptors.register(
                    object : UiInterceptors.UiInterceptor<DialogWrapper>(DialogWrapper::class.java) {
                        override fun doIntercept(dialog: DialogWrapper) {
                            assertEquals(title, dialog.title)
                            val list = dialog.preferredFocusedComponent as JList<*>
                            assertEquals(destinations, (0 until list.model.size).map(list.model::getElementAt))
                            assertEquals("desktop-packaged", list.selectedValue)
                            list.selectedIndex = choice
                            dialog.close(exit)
                        }
                    },
                )
                val value =
                    PlatformTestUtil.waitForFuture(
                        scope.future { requests.choose(title, destinations) { it } },
                        10_000,
                    )
                assertEquals(destinations[choice].takeIf { exit == DialogWrapper.OK_EXIT_CODE }, value)
            }
        } finally {
            scope.cancel()
            UiInterceptors.clear()
        }
    }

    fun testNativeGameActionsRequireARefreshedProjectContext() {
        val folder = Files.createTempDirectory("sarga-intellij-course-menu-").toRealPath()
        try {
            val source = Files.writeString(folder.resolve("Course.sarga"), "val course = \"Course\"")
            val course = checkNotNull(VfsUtil.findFile(source, true))
            val root = folder.toUri()
            val workspace = WorkspaceRef("course", root, 1)
            val snapshot = ProjectSnapshot(workspace, SourceDialect.KOTLIN, emptyList(), null, emptyList())
            val adapter = project.service<IntellijAdapter>()
            adapter.projectChanged(ProjectChange(root, snapshot, true))
            UIUtil.dispatchAllInvocationEvents()
            val data =
                SimpleDataContext
                    .builder()
                    .add(CommonDataKeys.PROJECT, project)
                    .add(CommonDataKeys.VIRTUAL_FILE, course)
                    .build()
            val menu = ActionManager.getInstance()
            val refresh = checkNotNull(menu.getAction("Sarga.Refresh"))
            val debug = checkNotNull(menu.getAction("Sarga.Debug"))
            val status = checkNotNull(menu.getAction("Sarga.DeliveryStatus"))
            val delivery = checkNotNull(menu.getAction("Sarga.Delivery"))
            val retry = checkNotNull(menu.getAction("Sarga.RetryTest"))
            val nativeActions = listOf(debug, delivery, status, retry)
            for (action in nativeActions) {
                val event = TestActionEvent.createTestEvent(action, data)
                action.update(event)
                assertFalse(event.presentation.isEnabled)
            }
            val reimport = TestActionEvent.createTestEvent(refresh, data)
            refresh.update(reimport)
            assertTrue(reimport.presentation.isEnabled)
            adapter.projectChanged(ProjectChange(root, snapshot.copy(workspace = workspace.copy(revision = 2)), false))
            UIUtil.dispatchAllInvocationEvents()
            for (action in nativeActions) {
                val current = TestActionEvent.createTestEvent(action, data)
                action.update(current)
                assertTrue(current.presentation.isEnabled)
            }
        } finally {
            folder.toFile().deleteRecursively()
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
