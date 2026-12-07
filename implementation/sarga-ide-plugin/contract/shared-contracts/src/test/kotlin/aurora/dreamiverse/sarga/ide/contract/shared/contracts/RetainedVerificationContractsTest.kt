package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class RetainedVerificationContractsTest {
    @TempDir
    lateinit var root: Path
    private val wire = Gson()

    @Test
    fun keepsTheDistanceCaseBoundToItsPublishedBuildToolchainAndDestination() {
        val sdk = "ba5f5f0c42f3452d9308bd058ae98b9fccb4d0bb"
        val target =
            TargetRef(
                WorkspaceRef("Distance", root.toUri(), 1),
                ":",
                "smoke",
                sdk,
                "6923f58819ee7f68a0fb3d46054a481d558b3b85480e87943ac2234e5c1cb147",
                SourceDialect.KOTLIN,
            )
        val build =
            ArtefactRef(
                root.resolve("classes.jar").toUri(),
                "jvm-class-archive",
                "f88710e51c1a78766d3a047bfa4ce1a8eecc2662cbe698069d24607ed2580ded",
                target,
                null,
                null,
                receiptId = "229b5a2d-ec03-48af-a24e-2b71fcfb4080.compile",
            )
        val selected = TestBuildSelection(target, build)
        val choice =
            NativeTestChoice(
                "99cedbf7562ccc0623f47419fe508665263b5c34a4866234c46ae6b5cc86c725",
                "units",
                "correct-distance",
                "jvm",
                "c555785c6b1cd04a2460e6c87ac19567309919b2ee0b3ba83893d8c7eb6bcbfa",
                listOf("main"),
                "local-desktop",
                "desktop",
                "local-jvm",
                "mac os x",
                "aarch64",
                NativeTestChoiceBuild(build.format, build.receiptId, build.identity),
                "supported",
                emptyList(),
            )
        val destination =
            RunDestination(
                "local-desktop",
                "mac os x",
                "desktop",
                sdk,
                "aarch64",
                CapabilitySet(setOf("testing.run"), emptyMap(), sdk),
            )
        val source = root.resolve("src/test/sarga/example/Smoke.sarga").toUri()
        val offered =
            NativeTestCase(
                "d8490872eb548068d171a46c3aa12fab790426b2aae013a4eb69b3132bdc9dce",
                listOf("local-jvm"),
                listOf("local-desktop"),
                listOf(checkNotNull(build.receiptId)),
                source,
                listOf(choice),
                listOf(destination),
            )
        val original = TestCaseRef("correct-distance", "units", target, listOf("main"), null, native = offered)
        val restored = wire.fromJson(wire.toJson(original), TestCaseRef::class.java)
        val catalogue = checkNotNull(restored.native)
        val cell = catalogue.cellChoices.single()
        val destinationFacts = catalogue.destinations.single()
        assertEquals(offered.catalogueRevision, catalogue.catalogueRevision)
        assertEquals(source, catalogue.source)
        assertEquals(selected.target, restored.target)
        assertEquals(selected.build.receiptId, catalogue.eligibleBuildIds.single())
        assertEquals(selected.build.receiptId, cell.build.receiptId)
        assertEquals(selected.build.identity, cell.build.digest)
        assertEquals(selected.build.format, cell.build.format)
        assertEquals(restored.suite, cell.suiteId)
        assertEquals(restored.id, cell.caseId)
        assertEquals(restored.roles, cell.roleIds)
        assertNull(restored.gradleTask)
        assertEquals(choice.choiceId, cell.choiceId)
        assertEquals("jvm", cell.toolchainId)
        assertEquals(choice.toolchainRevision, cell.toolchainRevision)
        assertEquals(catalogue.destinationIds.single(), cell.destinationId)
        assertEquals(destinationFacts.id, cell.destinationId)
        assertEquals(destinationFacts.kind, cell.destinationKind)
        assertEquals(destinationFacts.architecture, cell.abi)
        assertEquals(destinationFacts.platform, cell.platform)
        assertEquals("supported", cell.availability)
        assertEquals(catalogue.modes.single(), cell.evidenceMode)
        assertTrue(cell.prerequisites.isEmpty())
        assertTrue("testing.run" in destinationFacts.capabilities.available)
        assertFalse(destinationFacts.acceptsArguments)
    }
}
