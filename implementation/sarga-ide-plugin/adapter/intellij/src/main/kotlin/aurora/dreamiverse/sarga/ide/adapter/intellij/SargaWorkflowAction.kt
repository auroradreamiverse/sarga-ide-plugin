package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

internal class SargaWorkflowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val project = event.project
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val context = if (project == null || file == null) null else project.service<IntellijAdapter>().projectFor(file)
        val action = ActionManager.getInstance().getId(this)
        event.presentation.isEnabled = project != null && (action == "Sarga.Refresh" || context?.needsImport != true)
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val action = ActionManager.getInstance().getId(this)
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val requests = project.service<IntellijRequests>()
        requests.action {
            val run by lazy { project.service<IntellijRunDebugViews>() }
            val creative by lazy { project.service<IntellijCreativeViews>() }
            val delivery by lazy { project.service<IntellijDelivery>() }
            when (action) {
                "Sarga.Refresh" -> refresh(project, file, requests)
                "Sarga.Build" -> run.build(file)
                "Sarga.BuildAndRun" -> run.buildAndRun(file, false)
                "Sarga.LaunchSaved" -> run.launchSaved(file)
                "Sarga.Debug" -> run.buildAndRun(file, true)
                "Sarga.Attach" -> run.attach()
                "Sarga.Stop" -> run.stop()
                "Sarga.Rerun" -> run.rerun()
                "Sarga.InspectRuntime" -> run.inspect(file, false)
                "Sarga.CaptureRuntime" -> run.inspect(file, true)
                "Sarga.Tests" -> project.service<IntellijTesting>().run(file)
                "Sarga.RetryTest" -> project.service<IntellijTesting>().retry(file)
                "Sarga.Artefact" -> creative.artefact(file)
                "Sarga.Results" -> creative.results(file)
                "Sarga.Pipeline" -> creative.pipeline(file, false)
                "Sarga.RunPipeline" -> creative.pipeline(file, true)
                "Sarga.Asset" -> creative.asset(file, false)
                "Sarga.ConvertAsset" -> creative.asset(file, true)
                "Sarga.Storyboard" -> project.service<IntellijStoryboards>().gallery(file)
                "Sarga.RunStoryboard" -> creative.storyboard(file, true)
                "Sarga.Media" -> creative.media(file, false)
                "Sarga.Render" -> creative.media(file, true)
                "Sarga.OpenNative" -> creative.openNative(file)
                "Sarga.Delivery" -> delivery.open(file)
                "Sarga.DeliveryStatus" -> delivery.status(file)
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

    companion object {
        private val creationKinds = mapOf(
            "project.new" to "project",
            "project.add-module" to "module",
            "project.add-submodule" to "submodule",
        )
        fun supportsContextual(id: String): Boolean =
            id in creationKinds || id == "project.inspect" || id == RESOLVE_DEPENDENCIES_ACTION ||
                IntellijSourceAction.forId(id) != null || IntellijExecutionAction.forId(id) != null ||
                IntellijScopedResults.supports(id) || IntellijCreativeAction.forId(id) != null ||
                IntellijStoryboards.supports(id) ||
                IntellijTesting.supports(id) || id == "run.inspect" || id == "run.capture" ||
                id == "pipeline.results" || id == "run.results"

        suspend fun dispatchContextual(
            project: Project,
            selection: IntellijActionAnchor,
            actionId: String,
            scope: IntellijActionScope,
            choice: IntellijActionCandidate?,
        ) {
            val actions = project.service<IntellijProjectActions>()
            val kind = creationKinds[actionId]
            val source = IntellijSourceAction.forId(actionId)
            val execution = IntellijExecutionAction.forId(actionId)
            val creative = IntellijCreativeAction.forId(actionId)
            if (source != null) {
                project.service<IntellijSourceActions>().perform(source, selection, choice?.target, scope.preferredTarget)
            } else if (kind != null) {
                actions.create(kind, selection.file, selection.node)
            } else if (actionId == "project.inspect") {
                actions.inspectActionContext(selection, scope, choice?.target)
            } else if (execution != null) {
                val candidate = checkNotNull(choice) { "Choose the current Sarga execution action." }
                project.service<IntellijRunDebugViews>().contextual(execution, scope, candidate, selection)
            } else if (actionId == "pipeline.results") {
                val pipeline = checkNotNull(choice?.workflow?.pipeline) { "Select the registered Sarga pipeline." }
                project.service<IntellijCreativeViews>().pipelineResults(pipeline)
            } else if (actionId == "run.results") {
                val workflow = checkNotNull(choice?.workflow) { "Select the exact Sarga run role." }
                project.service<IntellijRunDebugViews>().results(workflow)
            } else if (actionId == "run.inspect" || actionId == "run.capture") {
                val candidate = checkNotNull(choice) { "Select the exact Sarga runtime action." }
                project.service<IntellijRunDebugViews>().runtime(actionId, candidate)
            } else if (IntellijTesting.supports(actionId)) {
                val candidate = checkNotNull(choice) { "Select the exact Sarga test action." }
                project.service<IntellijTesting>().contextual(actionId, candidate)
            } else if (IntellijStoryboards.supports(actionId)) {
                project.service<IntellijStoryboards>().contextual(actionId, scope, choice)
            } else if (creative != null) {
                val candidate = checkNotNull(choice) { "Select the current Sarga workflow." }
                project.service<IntellijCreativeViews>().contextual(creative, candidate)
            } else if (IntellijScopedResults.supports(actionId)) {
                project.service<IntellijScopedResults>().contextual(actionId, scope, choice)
            }
        }
    }
}
