package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class SargaWorkflowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val action = ActionManager.getInstance().getId(this)
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val requests = project.service<IntellijRequests>()
        requests.action {
            val run by lazy { project.service<IntellijRunDebugViews>() }
            val creative by lazy { project.service<IntellijCreativeViews>() }
            when (action) {
                "Sarga.Refresh" -> refresh(project, file, requests)
                "Sarga.Documentation" -> documentation(project, file, requests)
                "Sarga.Example" -> run.example(file)
                "Sarga.Build" -> run.build(file)
                "Sarga.BuildAndRun" -> run.buildAndRun(file, false)
                "Sarga.LaunchSaved" -> run.launchSaved(file)
                "Sarga.Debug" -> run.buildAndRun(file, true)
                "Sarga.Attach" -> run.attach()
                "Sarga.Stop" -> run.stop()
                "Sarga.Rerun" -> run.rerun()
                "Sarga.InspectRuntime" -> run.inspect(false)
                "Sarga.CaptureRuntime" -> run.inspect(true)
                "Sarga.Tests" -> project.service<IntellijTesting>().run(file)
                "Sarga.Artefact" -> creative.artefact(file)
                "Sarga.Pipeline" -> creative.pipeline(file, false)
                "Sarga.RunPipeline" -> creative.pipeline(file, true)
                "Sarga.Asset" -> creative.asset(file, false)
                "Sarga.ConvertAsset" -> creative.asset(file, true)
                "Sarga.Storyboard" -> creative.storyboard(file, false)
                "Sarga.RunStoryboard" -> creative.storyboard(file, true)
                "Sarga.Media" -> creative.media(file, false)
                "Sarga.Render" -> creative.media(file, true)
                "Sarga.OpenNative" -> creative.openNative(file)
                "Sarga.Delivery" -> creative.delivery(file)
            }
        }
    }

    private suspend fun refresh(project: Project, file: VirtualFile?, requests: IntellijRequests) {
        val context = project.service<IntellijProjectActions>().currentProject(file)
        val target = context.active ?: context.targets.firstOrNull()?.ref
        val grant = requests.review(context.workspace, "gradle.import", target?.graphFingerprint ?: "",
            "Evaluate the Gradle graph for ${context.workspace.root}?") ?: return
        val result = requests.run<ProjectSnapshot>("Refresh Sarga Project", grant, send = SargaWorkflowServer::refreshProject)
        project.service<IntellijAdapter>().projectChanged(ProjectChange(result.workspace.root, result, false))
    }

    private suspend fun documentation(project: Project, file: VirtualFile?, requests: IntellijRequests) {
        requests.requireTrust()
        val target = project.service<IntellijProjectActions>().activeTarget(file) ?: return
        val view = requests.run<DocumentationView>("Open Sarga Documentation", DocumentationViewRequest(target),
            send = SargaWorkflowServer::browseDocumentation)
        withContext(Dispatchers.EDT) { BrowserUtil.browse(view.url) }
    }
}
