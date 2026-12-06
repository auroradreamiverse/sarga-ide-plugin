package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SourceSelectionContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun keepsThePublishedLotusBandEntryAndItsAuthoredRangeTogether() {
        // This is the SDK navigation result for the published LotusRing band operation.
        val authored = root.resolve("lotus-ring/src/main/sarga/artwork/lotus/assembly/LotusRingModel.sarga").toUri()
        val expected = SourceSpan(authored, 1, Range(16789, 16802))
        val published =
            SourceRunEntry(
                ":band",
                "artwork.lotus.assembly.LotusBandPlan",
                expected,
                true,
                false,
                true,
                "ring-workspace",
            )
        val restored = wire.fromJson(wire.toJson(published), SourceRunEntry::class.java)
        assertEquals(":band", restored.selector)
        assertEquals("LotusBandPlan", restored.className.substringAfterLast('.'))
        assertEquals(expected, restored.declaration)
        assertEquals("ring-workspace", restored.instanceId)
        assertTrue(restored.planEntry && restored.launchable)
        assertFalse(restored.operationSource)
    }

    @Test
    fun preservesTheMoveDestinationAndRechecksTheOrganizeImportsRevision() {
        // The studio editor verification recorded both operations at document revision 1.
        val destination =
            Files.writeString(
                root.resolve("Destination.sarga"),
                "package example\n\nfun destinationAnchor() = 2\n",
            )
        val end = Files.readString(destination).length
        val move =
            roundTrip(
                EditorActionSelection(
                    symbolId = "41477969b67b0241238f38322030e7c7ffbc5847a55800a596660fcb6eafb981",
                    destination = SourceSpan(destination.toUri(), 1, Range(end, end)),
                ),
            )
        val review =
            roundTrip(
                EditorActionSelection(
                    reviewedPreviewRevision = "8950069df247b7bd1a1396f87460140cd07dd4a5e8fdea913b75038ae9730b50",
                ),
            )
        assertEquals(SourceSpan(destination.toUri(), 1, Range(end, end)), move.destination)
        assertEquals("41477969b67b0241238f38322030e7c7ffbc5847a55800a596660fcb6eafb981", move.symbolId)
        assertNull(move.reviewedPreviewRevision)
        assertNull(review.destination)
        assertNull(review.symbolId)
        assertEquals("8950069df247b7bd1a1396f87460140cd07dd4a5e8fdea913b75038ae9730b50", review.reviewedPreviewRevision)
        assertNotEquals(review, EditorActionSelection())
    }

    @Test
    fun keepsExtractInlineAndMemberRequestsIndependent() {
        val extract = roundTrip(EditorActionSelection(declarationKind = "variable", name = "totalHeat"))
        val inline =
            roundTrip(
                EditorActionSelection(
                    symbolId = "790b21bb181beef308d962b24ac9f4b3d980876fb255be2fe00b4cd5bfa92feb",
                    usage = "allInScope",
                ),
            )
        val member = "ffbb194949357f16d1ed3270860a960ce5ad1244147bf37551e5821e92ddfa27"
        val generate =
            roundTrip(
                EditorActionSelection(
                    typeSymbolId = "c03aca8b7562d3ec33342fba626fca625a4d4cb3dbfd0968a4e4f8a8023f4727",
                    memberIds = listOf(member),
                ),
            )
        assertEquals("variable", extract.declarationKind)
        assertEquals("totalHeat", extract.name)
        assertNull(extract.usage)
        assertEquals("allInScope", inline.usage)
        assertTrue(inline.memberIds.isEmpty())
        assertEquals(listOf(member), generate.memberIds)
        assertEquals("c03aca8b7562d3ec33342fba626fca625a4d4cb3dbfd0968a4e4f8a8023f4727", generate.typeSymbolId)
        assertTrue(generate.exportIds.isEmpty())
        assertNull(generate.fixId)
        assertNull(generate.diagnosticId)
    }

    @Test
    fun keepsTheNativeGenerateMembersCandidateOnItsExactAuthoredClass() {
        val text = "package example\n\ninterface Lighting { fun shade(): Int }\nclass DefaultLighting : Lighting {\n}\n"
        val source = Files.writeString(root.resolve("Members.sarga"), text)
        val candidate =
            EditorEditCandidate(
                "generateMembers",
                "ffbb194949357f16d1ed3270860a960ce5ad1244147bf37551e5821e92ddfa27",
                "shade",
                SourceSpan(source.toUri(), 1, Range(63, 78)),
                "c03aca8b7562d3ec33342fba626fca625a4d4cb3dbfd0968a4e4f8a8023f4727",
            )
        val restored = wire.fromJson(wire.toJson(candidate), EditorEditCandidate::class.java)
        val selection =
            roundTrip(EditorActionSelection(typeSymbolId = restored.symbolId, memberIds = listOf(restored.id)))
        assertEquals("generateMembers", restored.kind)
        assertEquals("shade", restored.label)
        assertEquals(source, Path.of(restored.source.uri))
        assertEquals(1L, restored.source.revision)
        assertEquals("DefaultLighting", text.substring(restored.source.range.start, restored.source.range.end))
        assertEquals(restored.symbolId, selection.typeSymbolId)
        assertEquals(listOf(restored.id), selection.memberIds)
    }

    private fun roundTrip(value: EditorActionSelection): EditorActionSelection =
        wire.fromJson(wire.toJson(value), EditorActionSelection::class.java)
}
