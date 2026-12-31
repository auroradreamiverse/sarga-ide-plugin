package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReview
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementSet
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JPanel

internal suspend fun openAuthoredRunReview(
    project: Project,
    query: BuildItemReviewQuery,
    run: suspend (BuildItemReview) -> Unit,
) {
    val requests = project.service<IntellijRequests>()
    val review = requests.read { it.reviewRunItem(query) }
    val choices = review.measurements.map { binding -> requests.read { it.measurements(binding.query) } }
    withContext(Dispatchers.EDT) {
        val view = IntellijAuthoredRunReview(requests, review, choices, run)
        FileEditorManager.getInstance(project).openFile(SargaEditorFile("Sarga Run", JBScrollPane(view), view), true)
    }
}

private class IntellijAuthoredRunReview(
    private val requests: IntellijRequests,
    original: BuildItemReview,
    initialChoices: List<BuildMeasurementSet>,
    private val run: suspend (BuildItemReview) -> Unit,
) : JPanel(BorderLayout()),
    Disposable {
    private var review = original
    private var choices = initialChoices
    private var job: Job? = null
    private var message = ""
    private val summary = JBTextArea().apply { isEditable = false }
    private val fields = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val runButton = JButton("Run")
    private val subjectLabel = JBLabel()

    init {
        add(
            JPanel(BorderLayout()).apply {
                add(subjectLabel, BorderLayout.CENTER)
                add(runButton, BorderLayout.EAST)
            },
            BorderLayout.NORTH,
        )
        add(fields, BorderLayout.CENTER)
        add(summary, BorderLayout.SOUTH)
        runButton.addActionListener {
            if (review.diagnostics.isEmpty()) update(review.query, executing = true)
        }
        render()
    }

    override fun dispose() {
        job?.cancel()
    }

    private fun render(running: Boolean = false) {
        val placement = review.placement
        subjectLabel.text = placement?.let { "${it.pipeline.selector} › ${it.stage.id}" } ?: review.item.selector
        runButton.isEnabled = !running && review.diagnostics.isEmpty()
        fields.removeAll()
        if (review.measurements.isNotEmpty()) fields.add(JBLabel("Measurement inputs"))
        review.measurements.zip(choices).forEachIndexed { index, (binding, set) ->
            val options = ComboBox(set.variants.map { it.label }.toTypedArray())
            options.selectedIndex = set.variants.indexOfFirst { it.binding == binding }
            options.isEnabled = !running
            options.addActionListener {
                val selected = set.variants.getOrNull(options.selectedIndex)?.binding ?: return@addActionListener
                val inputs = review.measurements.toMutableList().apply { set(index, selected) }
                update(review.query.copy(measurements = inputs), executing = false)
            }
            fields.add(moduleField("${binding.query.itemSelector} · ${set.title}", options))
            fields.add(JBLabel("${binding.variant} · ${binding.digest.digest}"))
        }
        summary.text =
            buildList {
                add("Target · ${review.query.target.module} · ${review.query.target.target}")
                add("Source · ${review.source.uri} · ${review.source.contentDigest}")
                placement?.let {
                    add("Pipeline source · ${it.source.uri} · ${it.source.contentDigest}")
                    if (it.stage.dependencies.isNotEmpty()) {
                        add(
                            "Predecessor stages · ${it.stage.dependencies.joinToString()}",
                        )
                    }
                }
                addAll(review.diagnostics.map { it.description() })
                if (message.isNotBlank()) add(message)
            }.joinToString("\n")
        revalidate()
        repaint()
    }

    private fun update(
        query: BuildItemReviewQuery,
        executing: Boolean,
    ) {
        if (job?.isActive == true) return
        message = ""
        render(running = true)
        job =
            requests.launchOperation {
                try {
                    val current = requests.read { it.reviewRunItem(query) }
                    val changed = withContext(Dispatchers.EDT) { review != current }
                    if (changed) {
                        val available =
                            current.measurements.map { binding ->
                                requests.read { it.measurements(binding.query) }
                            }
                        withContext(Dispatchers.EDT) {
                            review = current
                            choices = available
                            if (executing) message = "The authored inputs changed. Review the current selection."
                        }
                    }
                    if (executing && !changed && current.diagnostics.isEmpty()) run(current)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: IllegalStateException) {
                    withContext(Dispatchers.EDT) { message = failure.message.orEmpty() }
                } finally {
                    withContext(Dispatchers.EDT) { render() }
                }
            }
    }
}
