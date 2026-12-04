package aurora.dreamiverse.sarga.ide.service.authoring.analysis

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.EditPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Range
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceEdit
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceSpan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.nio.file.Path

class VersionedSourceTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a project refresh invalidates sibling documents and keeps other project scopes independent`() {
        val devices = source("Device", "val mobile = true")
        val assets = source("Assets", "val parts = listOf(\"mesh\")")
        val separate = devices.copy(target = devices.target.copy(workspace = devices.target.workspace.copy(id = "other")))
        val snapshots = DocumentSnapshots()
        assertInstanceOf(Result.Success::class.java, snapshots.replace(devices))
        assertInstanceOf(Result.Success::class.java, snapshots.replace(assets))
        assertInstanceOf(Result.Success::class.java, snapshots.replace(separate))
        val desktop = devices.copy(version = 3, text = "val mobile = false")
        assertInstanceOf(Result.Success::class.java, snapshots.replace(desktop))
        assertFalse(snapshots.accepts(devices))
        assertInstanceOf(Result.Failure::class.java, snapshots.replace(devices))
        assertInstanceOf(Result.Failure::class.java, snapshots.replace(desktop.copy(text = devices.text)))
        snapshots.remove(devices)
        assertTrue(snapshots.accepts(desktop))

        val mixed = desktop.copy(target = desktop.target.copy(dialect = SourceDialect.JAVA))
        assertInstanceOf(Result.Failure::class.java, snapshots.replace(mixed))
        val rebound = desktop.copy(target = desktop.target.copy(
            workspace = desktop.target.workspace.copy(revision = 2), graphFingerprint = "graph-2", dialect = SourceDialect.JAVA,
        ))
        assertInstanceOf(Result.Success::class.java, snapshots.replace(rebound))
        assertFalse(snapshots.accepts(assets))
        assertFalse(snapshots.matches(rebound.target.workspace, span(assets, 0, 3)))
        assertInstanceOf(Result.Failure::class.java, snapshots.replace(assets))
        assertTrue(snapshots.accepts(separate))
        snapshots.remove(rebound)
        assertFalse(snapshots.accepts(rebound))
    }

    @Test
    fun forwardsOnlyOpenPeersOfTheSameSelectedTarget() {
        val scene = source("Scene", "val lighting = keyLight()")
        val key = source("KeyLight", "fun keyLight() = 4")
        val fill = source("FillLight", "fun fillLight() = 2")
        val otherGraph = fill.copy(target = fill.target.copy(graphFingerprint = "graph-2"))
        val otherSdk = source("Preview", "val review = true")
        val mismatchedSdk = otherSdk.copy(target = otherSdk.target.copy(sdk = "another-sarga"))
        val snapshots = DocumentSnapshots()
        val platform = source("Platform", "val mobile = true")
        val sibling = platform.copy(target = platform.target.copy(module = ":gameplay", target = "editor"))
        listOf(scene, key, otherGraph, mismatchedSdk, sibling).forEach { snapshots.replace(it) }

        assertEquals(listOf(key), snapshots.relatedTo(scene))
        val updated = key.copy(version = key.version + 1, text = "fun keyLight() = 5")
        snapshots.replace(updated)
        assertEquals(listOf(updated), snapshots.relatedTo(scene))
        snapshots.remove(updated)
        assertTrue(snapshots.relatedTo(scene).isEmpty())
    }

    @Test
    fun keepsOnlyCurrentAbsoluteDocumentsAndReleasesAClosedProjectBinding() {
        val scene = source("Scene", "val lighting = keyLight()")
        val snapshots = DocumentSnapshots()
        val revision = scene.target.workspace
        val relative = scene.copy(uri = URI.create("src/main/sarga/Scene.sarga"))
        assertEquals("analysis.stale", failure(snapshots.replace(relative)))
        assertEquals("analysis.stale", failure(snapshots.replace(scene.copy(version = -1))))
        assertEquals(Result.Success(Unit), snapshots.replace(scene))
        assertEquals(Result.Success(Unit), snapshots.replace(scene))
        assertTrue(snapshots.accepts(scene))
        assertTrue(snapshots.matches(revision, span(scene, 0, scene.text.length)))
        assertFalse(snapshots.matches(revision, span(scene.copy(version = scene.version - 1), 0, 3)))
        assertFalse(snapshots.matches(revision, span(scene, 0, scene.text.length + 1)))
        assertFalse(snapshots.matches(revision.copy(revision = 2L), span(scene, 0, 3)))
        val onDiskOnly = source("Mesh", "val parts = listOf(\"body\")")
        assertTrue(snapshots.matches(revision, span(onDiskOnly, 0, 3)))

        snapshots.remove(scene)
        val reopened = scene.copy(target = scene.target.copy(dialect = SourceDialect.JAVA), version = 0)
        assertEquals(Result.Success(Unit), snapshots.replace(reopened))
        assertTrue(snapshots.accepts(reopened))
    }

    @Test
    fun interpretsOffsetsAsUtf16AndPreservesCompleteUnicodeCharacters() {
        val text = "val flower = \"🌸\""
        val flower = text.indexOf("🌸")
        assertTrue(text.containsOffset(0))
        assertTrue(text.containsOffset(text.length))
        assertTrue(text.containsOffset(flower))
        assertFalse(text.containsOffset(flower + 1))
        assertTrue(text.containsOffset(flower + 2))
        assertFalse(text.containsOffset(-1))
        assertFalse(text.containsOffset(text.length + 1))
        assertTrue(text.containsRange(Range(flower, flower + 2)))
        assertFalse(text.containsRange(Range(flower, flower + 1)))
    }

    @Test
    fun `accepts an atomic review across current documents and rejects stale versions and overlapping edits`() {
        val model = source("Model", "model🌸()")
        val scene = source("Scene", "model()")
        val snapshots = DocumentSnapshots()
        snapshots.replace(model)
        snapshots.replace(scene)
        val validator = EditValidator()
        val rename = EditPlan(model.target, listOf(
            SourceEdit(span(model, 0, 5), "flower"),
            SourceEdit(span(scene, 0, 5), "flower"),
        ), emptyList())
        assertEquals(Result.Success(rename), validator.validate(rename, snapshots))
        val split = rename.copy(changes = listOf(SourceEdit(span(model, 6, 6), "?")))
        assertEquals("analysis.edit-stale", failure(validator.validate(split, snapshots)))
        val overlap = rename.copy(changes = rename.changes + SourceEdit(span(model, 1, 3), "parts"))
        assertEquals("analysis.edit-overlap", failure(validator.validate(overlap, snapshots)))
        val sameAnchor = rename.copy(changes = rename.changes + SourceEdit(span(model, 0, 0), "preview"))
        assertEquals("analysis.edit-overlap", failure(validator.validate(sameAnchor, snapshots)))
        val adjacent = rename.copy(changes = rename.changes + SourceEdit(span(model, 5, 7), ""))
        assertEquals(Result.Success(adjacent), validator.validate(adjacent, snapshots))
        val wrongDialect = rename.copy(target = model.target.copy(dialect = SourceDialect.JAVA))
        assertEquals("analysis.edit-stale", failure(validator.validate(wrongDialect, snapshots)))
        snapshots.replace(scene.copy(version = scene.version + 1, text = "val updated = true"))
        assertEquals("analysis.edit-stale", failure(validator.validate(rename, snapshots)))
        snapshots.remove(model)
        assertEquals("analysis.edit-source", failure(validator.validate(rename, snapshots)))
    }

    private fun source(name: String, text: String): SourceSnapshot {
        val workspace = WorkspaceRef("review", root.toUri(), 1)
        val target = TargetRef(workspace, ":art", "main", "sarga", "graph-1", SourceDialect.KOTLIN)
        return SourceSnapshot(target, root.resolve("$name.sarga").toUri(), 2, text)
    }

    private fun span(source: SourceSnapshot, start: Int, end: Int): SourceSpan =
        SourceSpan(source.uri, source.version, Range(start, end))

    private fun failure(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code
}
