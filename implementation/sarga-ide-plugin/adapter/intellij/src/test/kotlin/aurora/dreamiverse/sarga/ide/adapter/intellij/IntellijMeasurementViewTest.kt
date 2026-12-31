package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemReviewQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildItemSourceQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementBinding
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildMeasurementQuery
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunItemScope
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton

internal class IntellijMeasurementViewTest : IntellijSdkPlatformTestCase() {
    fun testSelectsBandVariantAndReviewsOneMeasurementPageAtATime() {
        val root = Files.createTempDirectory("sarga-intellij-band-measurements-").toRealPath()
        val adapter = project.service<IntellijAdapter>()
        val editor = FileEditorManager.getInstance(project)
        try {
            val (input, alternate) = writeBandProject(root)
            val snapshot = interact { requests.read { it.openProject(OpenProject(root.toUri())) } }
            adapter.projectChanged(ProjectChange(snapshot.workspace.root, snapshot, false))
            UIUtil.dispatchAllInvocationEvents()
            val selection = IntellijMeasurementSelection(BuildMeasurementQuery(snapshot.workspace, ":band", input))
            openBuildMeasurement(project, adapter, selection)
            val form =
                interact {
                    withTimeout(12_000) {
                        var ready = withContext(Dispatchers.EDT) { measurementView(editor) }
                        while (ready == null) {
                            delay(25)
                            ready = withContext(Dispatchers.EDT) { measurementView(editor) }
                        }
                        ready
                    }
                }
            val values = checkNotNull(UIUtil.findComponentOfType(form, JBTable::class.java))
            assertEquals("18.2", values.getValueAt(0, 1))
            assertEquals("mm", values.getValueAt(0, 2))
            assertTrue(labels(form).contains("1 of 2"))
            UIUtil.findComponentsOfType(form, JButton::class.java).single { it.text == "Next" }.doClick()
            assertTrue(labels(form).contains("Outer envelope"))
            assertEquals("21.5", values.getValueAt(0, 1))
            checkNotNull(UIUtil.findComponentOfType(form, ComboBox::class.java)).selectedIndex = 1
            assertEquals("19.5", values.getValueAt(0, 1))
            assertEquals(alternate.toUri(), selection.binding?.variant)
            assertEquals(input, selection.binding?.query?.input)
            assertMeasurementSource(editor, selection, alternate)
            assertReviews(
                editor,
                snapshot.targets.single { it.ref.module == ":band" }.ref,
                checkNotNull(selection.binding),
            )
        } finally {
            editor.openFiles
                .filterIsInstance<SargaEditorFile>()
                .filter { it.view is IntellijMeasurementView || it.name == "Sarga Run" }
                .forEach(editor::closeFile)
            adapter.projectChanged(ProjectChange(root.toUri(), null, false))
            UIUtil.dispatchAllInvocationEvents()
            root.toFile().deleteRecursively()
        }
    }

    private fun assertMeasurementSource(
        editor: FileEditorManager,
        selection: IntellijMeasurementSelection,
        alternate: Path,
    ) {
        val source =
            interact {
                requests.read {
                    it.buildItemSource(
                        BuildItemSourceQuery(
                            selection.query.workspace,
                            measurement = selection.query,
                            variant = alternate.toUri(),
                        ),
                    )
                }
            }
        assertEquals(alternate.toUri(), source.uri)
        interact { project.service<IntellijSourceActions>().revealAuthoredSource(alternate, source) }
        assertEquals(alternate, editor.selectedFiles.single().toNioPath())
    }

    private fun assertReviews(
        editor: FileEditorManager,
        target: TargetRef,
        binding: BuildMeasurementBinding,
    ) {
        assertBuildReview(editor, target, binding)
        assertRunReview(editor, target, binding)
    }

    private fun assertBuildReview(
        editor: FileEditorManager,
        target: TargetRef,
        binding: BuildMeasurementBinding,
    ) {
        interact {
            IntellijBuildItemFlow(project).open(BuildItemReviewQuery(target, "operation::band", listOf(binding)))
        }
        val review = editor.selectedFiles.filterIsInstance<SargaEditorFile>().single { it.name == "Sarga Run" }
        val details = checkNotNull(UIUtil.findComponentOfType(review.view, JBTextArea::class.java))
        assertTrue(details.text.contains(binding.variant.toString()))
        assertTrue(details.text.contains("does not admit a measurement override"))
        val cache = checkNotNull(UIUtil.findComponentOfType(review.view, ComboBox::class.java))
        assertEquals(WARM_BUILD_CACHE, cache.selectedItem)
        cache.selectedItem = "Cold · Refresh"
        assertTrue(details.text.contains(cacheSummary(target.workspace.root)))
        val build = UIUtil.findComponentsOfType(review.view, JButton::class.java).single { it.text == "Build" }
        assertFalse(build.isEnabled)
    }

    private fun assertRunReview(
        editor: FileEditorManager,
        target: TargetRef,
        binding: BuildMeasurementBinding,
    ) {
        interact {
            openAuthoredRunReview(
                project,
                BuildItemReviewQuery(target, "operation::band", listOf(binding), RunItemScope()),
            ) { _, _ ->
                error("This test exercises review without launching the native operation.")
            }
        }
        val review = editor.selectedFiles.filterIsInstance<SargaEditorFile>().single { it.name == "Sarga Run" }
        val text =
            UIUtil
                .findComponentsOfType(
                    review.view,
                    JBTextArea::class.java,
                ).single { it.text.contains("Target ·") }
        assertTrue(text.text.contains("does not admit a measurement override"))
        val run = UIUtil.findComponentsOfType(review.view, JButton::class.java).single { it.text == "Run" }
        assertFalse(run.isEnabled)
        checkNotNull(UIUtil.findComponentOfType(review.view, ComboBox::class.java)).selectedIndex = 0
        interact {
            withTimeout(12_000) {
                while (!withContext(Dispatchers.EDT) { run.isEnabled }) delay(25)
            }
        }
        assertFalse(text.text.contains("does not admit a measurement override"))
        val cache = UIUtil.findComponentsOfType(review.view, ComboBox::class.java).last()
        assertEquals(WARM_BUILD_CACHE, cache.selectedItem)
        cache.selectedItem = "Cold · Refresh"
        assertTrue(text.text.contains(cacheSummary(target.workspace.root)))
    }

    private fun measurementView(editor: FileEditorManager): IntellijMeasurementView? =
        editor.selectedFiles
            .filterIsInstance<SargaEditorFile>()
            .mapNotNull {
                it.view as? IntellijMeasurementView
            }.firstOrNull()

    private fun labels(form: IntellijMeasurementView): List<String> =
        UIUtil.findComponentsOfType(form, JBLabel::class.java).map { it.text }

    private fun writeBandProject(root: Path): Pair<String, Path> {
        val input = writeVariant(root, "ring-band", "18.2")
        val alternate = writeVariant(root, "alternate-band", "19.5")
        val relative = root.relativize(input).joinToString("/")
        Files.writeString(root.resolve("settings.gradle.kts"), "rootProject.name = \"Lotus Ring\"\n")
        Files.writeString(root.resolve("gradle.properties"), "sarga.dialect=kotlin\n")
        val source = Files.createDirectories(root.resolve("band/src/main/sarga/artwork/lotus/models/band"))
        Files.writeString(source.resolve("RingBand.sarga"), "package artwork.lotus.models.band\n\nclass RingBand\n")
        Files.writeString(
            root.resolve("sarga.project.json"),
            """
            {
              "schemaVersion":1,"dialect":"kotlin",
              "projects":[{"projectPath":":","directory":""},{"projectPath":":band","directory":"band"}],
              "targets":[{"id":":band:main","kind":"LIBRARY","providerClass":"artwork.lotus.models.band.RingBand",
                "libraryCoordinate":{"group":"artwork.lotus","module":"lotus-ring-band","version":"1.0.0"},
                "sourceRoots":[{"id":"main","sargaRoot":"src/main/sarga","kotlinRoot":"src/main/kotlin"}]}]
            }
            """.trimIndent(),
        )
        Files.writeString(
            root.resolve("sarga.run.json"),
            """
            {"operations":[{
              "role":"component","class":"artwork.lotus.models.band.RingBand",
              "declaration":{"task":":band","modelTarget":":band:main"},
              "planInputs":["$relative"]
            }]}
            """.trimIndent(),
        )
        return relative to alternate
    }

    private fun writeVariant(
        root: Path,
        variant: String,
        width: String,
    ): Path {
        val directory =
            Files.createDirectories(
                root.resolve("band/src/main/resources/measurement-sets/$variant/shank-geometry"),
            )
        return Files.writeString(
            directory.resolve("ring-band-measurements.json"),
            """
            {
              "schema_version":1,"measurement_id":"production","component":{"id":"lotus-ring-band","version":"1.0.0"},
              "values":{"parameters":{"band":{"inner_opening":{"width_mm":$width},"outer_envelope":{"width_mm":21.5}}}}
            }
            """.trimIndent(),
        )
    }
}
