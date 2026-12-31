package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ActionGrant
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildOutput
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Uri
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JPanel

/** Presents the pinned authored Build selection and launches its reviewed SDK request. */
internal class IntellijBuildItemFlow(
    private val project: Project,
) {
    private val requests get() = project.service<IntellijRequests>()

    suspend fun open(query: BuildItemReviewQuery) {
        val review = requests.read { it.reviewBuildItem(query) }
        val text = describe(review)
        withContext(Dispatchers.EDT) {
            val view =
                IntellijBuildItemReviewView(
                    requests,
                    review,
                    text,
                    IntellijRunProgressView(project),
                ) { scope, observe ->
                    start(review, text, scope, observe)
                }
            val file = SargaEditorFile("Sarga Run", view, view)
            FileEditorManager.getInstance(project).openFile(file, true)
        }
    }

    private suspend fun start(
        review: BuildItemReview,
        text: String,
        scope: Uri?,
        observe: (SargaProgress) -> Unit,
    ): BuildOutput? {
        val target = review.query.target
        val draft =
            BuildRequest(
                target,
                target.target,
                "client",
                "jvm",
                "any",
                null,
                "compile",
                ActionGrant(target.workspace, "compile", false, "", ""),
                itemReview = review,
                refreshScope = scope,
            )
        val grant =
            requests.review(
                target.workspace,
                draft.action,
                draft.approvalFingerprint,
                "Build the selected Sarga item?\n$text\n${cacheSummary(scope)}",
            ) ?: return null
        val request = draft.copy(grant = grant)
        val diagnostics = requests.read { it.validateBuild(request) }
        diagnostics.firstOrNull { it.severity == "error" }?.let { error(it.description()) }
        return project.service<IntellijRunDebugViews>().buildOutput(request, showConsole = false, observe = observe)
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

private const val BUILD_VIEW_PADDING = 12
internal const val WARM_BUILD_CACHE = "Warm · Reuse when current"

internal fun cacheSummary(scope: Uri?): String =
    if (scope == null) "Cache · $WARM_BUILD_CACHE" else "Cache · Cold · Refresh project $scope"

private class IntellijBuildItemReviewView(
    requests: IntellijRequests,
    review: BuildItemReview,
    details: String,
    private val progress: IntellijRunProgressView,
    build: suspend (Uri?, (SargaProgress) -> Unit) -> BuildOutput?,
) : JPanel(BorderLayout()),
    Disposable {
    private var job: Job? = null

    init {
        val values = listOf(WARM_BUILD_CACHE) + listOfNotNull("Cold · Refresh".takeIf { review.refreshScope != null })
        val cache = ComboBox(values.toTypedArray())
        val submit =
            JButton("Build", AllIcons.Actions.BuildLoadChanges).apply {
                isEnabled =
                    review.diagnostics.isEmpty()
            }
        val area = JBTextArea().apply { isEditable = false }
        val scope = { review.refreshScope.takeIf { cache.selectedIndex == 1 } }

        fun reviewText(): String =
            listOf(
                details,
                cacheSummary(scope()),
                if (review.refreshScope ==
                    null
                ) {
                    "Cold is unavailable because the selected SDK does not advertise refresh."
                } else {
                    ""
                },
            ).filter(String::isNotBlank).joinToString("\n")
        area.text = reviewText()
        border = JBUI.Borders.empty(BUILD_VIEW_PADDING)
        add(
            JPanel(BorderLayout()).apply {
                add(moduleField("Cache", cache), BorderLayout.CENTER)
                add(submit, BorderLayout.EAST)
            },
            BorderLayout.NORTH,
        )
        add(JBScrollPane(area), BorderLayout.CENTER)
        add(progress, BorderLayout.SOUTH)
        cache.addActionListener {
            progress.begin()
            area.text = reviewText()
        }
        submit.addActionListener {
            if (job?.isActive == true || review.diagnostics.isNotEmpty()) return@addActionListener
            val selected = scope()
            val observe = progress.begin()
            submit.isEnabled = false
            cache.isEnabled = false
            job =
                requests.launchOperation {
                    try {
                        val output = build(selected, observe)
                        withContext(Dispatchers.EDT) { progress.complete(output) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (problem: IllegalStateException) {
                        withContext(Dispatchers.EDT) { area.text = reviewText() + "\n${problem.message.orEmpty()}" }
                    } finally {
                        withContext(Dispatchers.EDT) {
                            cache.isEnabled = true
                            submit.isEnabled = true
                        }
                    }
                }
        }
    }

    override fun dispose() {
        job?.cancel()
        progress.close()
    }
}
