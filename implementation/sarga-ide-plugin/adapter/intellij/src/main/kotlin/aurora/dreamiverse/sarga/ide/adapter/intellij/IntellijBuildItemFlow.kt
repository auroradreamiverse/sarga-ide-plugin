package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Presents the pinned authored Build selection and launches its reviewed SDK request. */
internal class IntellijBuildItemFlow(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()

    suspend fun open(query: BuildItemReviewQuery) {
        val review = requests.read { it.reviewBuildItem(query) }
        val text = describe(review)
        val view =
            withContext(Dispatchers.EDT) {
                val area = JBTextArea(text).apply { isEditable = false }
                val file = SargaEditorFile("Sarga Run", JBScrollPane(area), null)
                FileEditorManager.getInstance(project).openFile(file, true)
                area
            }
        if (review.diagnostics.isNotEmpty()) return
        val target = query.target
        val grant =
            requests.review(target.workspace, "compile", review.fingerprint, "Build the selected Sarga item?\n$text")
                ?: return
        val request =
            BuildRequest(target, target.target, "client", "jvm", "any", null, "compile", grant, itemReview = review)
        val diagnostics = requests.read { it.validateBuild(request) }
        diagnostics.firstOrNull { it.severity == "error" }?.let { error(it.description()) }
        val output = project.service<IntellijRunDebugViews>().buildOutput(request)
        withContext(Dispatchers.EDT) {
            view.text =
                text + "\n\n" + output.produced.joinToString("\n") { it.uri.toString() }
        }
    }

    private fun describe(review: BuildItemReview): String {
        val target = review.query.target
        val label =
            review.item.kind.name
                .lowercase()
                .replaceFirstChar(Char::uppercase)
        val language = target.dialect.id.replaceFirstChar(Char::uppercase)
        return buildList {
            add("$label · ${review.item.selector}")
            add("Target · ${target.module} · ${target.target}")
            add("Sarga compiler · ${target.sdk} · $language")
            add("Source · ${review.source.uri}")
            add("Source SHA-256 · ${review.source.contentDigest}")
            review.measurements.forEach {
                add("${it.query.input} · ${it.variant} · SHA-256 ${it.digest.digest}")
            }
            review.item.libraryTargets.forEach { add("Declared library · $it") }
            review.item.outputs.forEach { add("Declared output · $it") }
            add("Build output · Sarga plan archive")
            review.diagnostics.forEach { add(it.description()) }
        }.joinToString("\n")
    }
}
