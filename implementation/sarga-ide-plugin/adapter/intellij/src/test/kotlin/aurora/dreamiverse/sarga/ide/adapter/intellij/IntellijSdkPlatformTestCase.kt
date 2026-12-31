package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.integration.sarga.sdk.InstalledSdkInputs
import com.intellij.execution.Executor
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.execution.ui.RunContentManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.ui.UiInterceptors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.future
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JList

internal abstract class IntellijSdkPlatformTestCase : BasePlatformTestCase() {
    private val worker = CoroutineScope(Dispatchers.Default)
    protected val requests get() = project.service<IntellijRequests>()

    override fun tearDown() {
        try {
            UiInterceptors.clear()
            worker.cancel()
        } finally {
            super.tearDown()
        }
    }

    protected fun environmentPath(variable: String): Path {
        val location = System.getenv(variable)
        assumeTrue("Set $variable to run this installed-SDK workflow test.", location != null)
        return Path.of(checkNotNull(location)).toRealPath()
    }

    protected fun imported(
        variable: String,
        name: String,
    ): Pair<ProjectSnapshot, TargetRef> {
        val root = environmentPath(variable)
        val snapshot = importedProject(root, name)
        return snapshot to snapshot.targets.single { it.ref.target == name }.ref
    }

    protected fun importedProject(
        root: Path,
        label: String,
    ): ProjectSnapshot =
        interact {
            val original = requests.read { it.openProject(OpenProject(root.toUri())) }
            val grant = ActionGrant(original.workspace, "gradle.import", true, "", "Review $label import")
            requests.run<ProjectSnapshot>("Import $label", grant, send = SargaWorkflowServer::refreshProject)
        }

    protected fun copyFixtureInputs(
        source: Path,
        destination: Path,
    ) {
        val generated = setOf(".gradle", ".sarga", ".sarga-local", "build")
        Files.list(source).use { entries ->
            entries
                .filter { it.fileName.toString() !in generated }
                .forEach { input -> input.toFile().copyRecursively(destination.resolve(input.fileName).toFile()) }
        }
    }

    protected fun copyCourseFixtureWithPlans(
        source: Path,
        destination: Path,
    ) {
        copyFixtureInputs(source, destination)
        val plans = Path.of("build", "plans")
        val target = Files.createDirectories(destination.resolve(plans))
        listOf("course-descriptor.splan", "course-package-preview.splan").forEach { name ->
            Files.copy(source.resolve(plans).resolve(name), target.resolve(name))
        }
    }

    protected fun captureRunConsoles(present: (RunContentDescriptor) -> Unit) {
        val manager = RunContentManager.getInstance(project)
        // Platform test mode skips opening Run tabs. Capture the real console at the presentation boundary.
        val capture =
            object : RunContentManager by manager {
                override fun showRunContent(
                    executor: Executor,
                    descriptor: RunContentDescriptor,
                ) {
                    Disposer.register(testRootDisposable, descriptor)
                    present(descriptor)
                }
            }
        project.replaceService(RunContentManager::class.java, capture, testRootDisposable)
    }

    protected fun select(
        title: String,
        exit: Int = DialogWrapper.OK_EXIT_CODE,
        selectLabel: (List<String>) -> String,
    ) {
        UiInterceptors.register(
            object : UiInterceptors.UiInterceptor<DialogWrapper>(DialogWrapper::class.java) {
                override fun doIntercept(dialog: DialogWrapper) {
                    assertEquals(title, dialog.title)
                    val list = dialog.preferredFocusedComponent as JList<*>
                    val labels = (0 until list.model.size).map { list.model.getElementAt(it).toString() }
                    val label = selectLabel(labels)
                    list.selectedIndex = labels.indexOf(label).also { assertTrue("$label is offered", it >= 0) }
                    dialog.close(exit)
                }
            },
        )
    }

    protected fun <T> interact(
        timeoutMillis: Long = 90_000,
        action: suspend () -> T,
    ): T =
        PlatformTestUtil.waitForFuture(
            worker.future {
                action()
            },
            timeoutMillis,
        )
}

internal suspend fun seedPreviewStudio(
    requests: IntellijRequests,
    parent: Path,
): ProjectSnapshot {
    val executable = checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))
    val root = Files.createDirectory(parent.resolve("preview-studio")).toRealPath()
    InstalledSdkInputs(
        executable,
    ).copyModelProject(root, Path.of("../../../gradle/wrapper/gradle-wrapper.properties"))
    Files.writeString(
        root.resolve("sarga.project.json"),
        """
        {
          "schemaVersion": 1,
          "projects": [{"projectPath": ":", "directory": ""}],
          "targets": [
            {"id": ":main", "kind": "MODEL", "providerClass": "example.MainModel"},
            {"id": ":smoke", "kind": "TEST", "testMainClass": "example.SmokeKt"}
          ]
        }
        """.trimIndent(),
    )
    return requests.read { it.openProject(OpenProject(root.toUri())) }
}
