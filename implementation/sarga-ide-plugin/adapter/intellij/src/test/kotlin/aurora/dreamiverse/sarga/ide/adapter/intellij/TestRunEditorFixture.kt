package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel

internal fun currentTestRunEditor(project: Project): JComponent {
    UIUtil.dispatchAllInvocationEvents()
    return FileEditorManager
        .getInstance(project)
        .selectedFiles
        .filterIsInstance<SargaEditorFile>()
        .single { it.name == "Sarga Run" }
        .view
}

internal fun currentTestRunText(project: Project): String =
    currentTestRunEditor(project).let { view ->
        (
            UIUtil
                .findComponentsOfType(
                    view,
                    JLabel::class.java,
                ).filter { it.name == "sarga.run.status" }
                .map(JLabel::getText) +
                UIUtil.findComponentsOfType(view, JBTextArea::class.java).map(JBTextArea::getText)
        ).joinToString("\n")
    }

internal fun testRunButtons(project: Project): List<JButton> =
    UIUtil.findComponentsOfType(currentTestRunEditor(project), JButton::class.java)

internal fun testRunButton(
    project: Project,
    label: String,
): JButton =
    testRunButtons(project).single {
        it.text == label
    }

internal fun testRunCases(project: Project): List<JCheckBox> =
    UIUtil.findComponentsOfType(currentTestRunEditor(project), JCheckBox::class.java)
