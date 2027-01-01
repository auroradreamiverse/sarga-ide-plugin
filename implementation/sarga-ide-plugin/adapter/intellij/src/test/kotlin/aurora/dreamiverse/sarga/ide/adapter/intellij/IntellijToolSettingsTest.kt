package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton

internal class IntellijToolSettingsTest : IntellijSdkPlatformTestCase() {
    fun testReviewsAnAuthoredRangeAndShowsTheNextProjectsGradleVersion() {
        val root = Files.createTempDirectory("sarga-tool-settings-").toRealPath()
        val authored = fixture(root, "lotus")
        val gradle = fixture(root, "beacon")
        val source = authored.resolve("sarga.run.json")
        Files.writeString(
            source,
            """{"operations":[],"tools":[{"toolId":"blender","minVersion":"5.2.3","maxVersion":"5.2.3"}]}""",
        )
        Files.writeString(gradle.resolve("build.gradle.kts"), "plugins {}\n")
        val graph = gradle.resolve("build/sarga/run-graph.json")
        Files.createDirectories(graph.parent)
        Files.writeString(
            graph,
            """
            {"schemaVersion":1,"build":{},"run":{"tools":[
                {"toolId":"unreal","minVersion":"5.8.4","maxVersion":"5.8.4"}
            ]}}
            """.trimIndent(),
        )
        try {
            val left = interact { requests.read { it.openProject(OpenProject(authored.toUri())) } }
            val right = interact { requests.read { it.openProject(OpenProject(gradle.toUri())) } }
            val settings = project.service<IntellijSettings>()
            settings.open(left)
            await { button("Tools") != null }
            checkNotNull(button("Tools")).doClick(0)
            await { button("Review") != null }
            val maximum = checkNotNull(field("Maximum version"))
            assertEquals("5.2.3", maximum.text)
            maximum.text = "5.3.0"
            val previous =
                TestDialogManager.setTestDialog { detail ->
                    assertTrue(detail.contains("5.2.3 to 5.3.0"))
                    assertTrue(detail.contains("sarga.run.json"))
                    Messages.YES
                }
            try {
                checkNotNull(button("Review")).doClick(0)
                await { Files.readString(source).contains("5.3.0") }
            } finally {
                TestDialogManager.setTestDialog(previous)
            }
            assertTrue(Files.readString(source).contains("\"operations\":[]"))
            settings.select(right)
            await { field("Maximum version")?.text == "5.8.4" }
            assertFalse(checkNotNull(field("Maximum version")).isEditable)
            assertNull(button("Review"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun fixture(
        root: Path,
        id: String,
    ): Path =
        Files.createDirectory(root.resolve(id)).also {
            Files.writeString(
                it.resolve("sarga.project.json"),
                """
                {"schemaVersion":1,"dialect":"kotlin","projects":[{"projectPath":":","directory":""}],"targets":[]}
                """.trimIndent(),
            )
        }

    private fun currentEditor() =
        FileEditorManager
            .getInstance(project)
            .selectedFiles
            .filterIsInstance<SargaEditorFile>()
            .firstOrNull { it.name == "Sarga Settings" }
            ?.view

    private fun button(label: String) =
        currentEditor()?.let { view ->
            UIUtil.findComponentsOfType(view, JButton::class.java).firstOrNull { it.text == label }
        }

    private fun field(label: String) =
        currentEditor()?.let { view ->
            UIUtil.findComponentsOfType(view, JBTextField::class.java).firstOrNull {
                it.accessibleContext.accessibleName ==
                    label
            }
        }

    private fun await(condition: () -> Boolean) =
        interact {
            withTimeout(8_000) {
                while (!withContext(Dispatchers.EDT) { condition() }) delay(10)
            }
        }
}
