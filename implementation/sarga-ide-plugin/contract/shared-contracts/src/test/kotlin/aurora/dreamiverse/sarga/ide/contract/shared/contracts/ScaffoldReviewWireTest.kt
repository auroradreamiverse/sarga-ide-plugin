package aurora.dreamiverse.sarga.ide.contract.shared.contracts

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScaffoldReviewWireTest {
    private val wire = Gson()

    @Test
    fun keepsTheEmptySubmoduleRegistrationUnderItsPublishedKotlinParent() {
        // Sarga offered references as an empty submodule beneath the existing empty-assets module.
        val starter =
            ScaffoldStarter(
                "empty",
                1,
                "macos-arm64",
                "preserve",
                listOf(":empty-assets", ":lighting-previews", ":lighting-previews:shot-review"),
                emptyList(),
                emptyList(),
                "7d2eb153e17bea223bb05608eef44473b5ff1534f6342d08284fedabb9a76468",
                ScaffoldToolchain(
                    "ba5f5f0c42f3452d9308bd058ae98b9fccb4d0bb",
                    "499cd3cb2dd6840c8d6e7992c81bb5b352d24ad9739315a89592dec3acfc1727",
                    "9.7.0",
                    "2.4.21",
                    21,
                ),
            )
        val selection = ScaffoldSelection("submodule", SourceDialect.KOTLIN, starter, ":empty-assets")
        val review =
            ScaffoldReview(
                emptyList(),
                listOf(ScaffoldRegistration(":empty-assets:references", emptyList())),
                selection,
            )
        val restored = wire.fromJson(wire.toJson(review), ScaffoldReview::class.java)
        val current = checkNotNull(restored.selection)
        val registration = restored.registrations.single()
        val toolchain = checkNotNull(current.starter.toolchain)
        assertEquals("submodule", current.kind)
        assertEquals(SourceDialect.KOTLIN, current.dialect)
        assertEquals("preserve", current.starter.wrapperMode)
        assertEquals(":empty-assets", current.parentModuleId)
        assertTrue(current.parentModuleId in current.starter.parentModuleIds)
        assertEquals(":empty-assets:references", registration.moduleId)
        assertTrue(registration.targetIds.isEmpty())
        assertTrue(registration.gameTargets.isEmpty())
        assertNull(current.gameSelection)
        assertEquals(starter.toolchain?.sdkRevision, toolchain.sdkRevision)
        assertEquals(starter.toolchain?.releaseDigest, toolchain.releaseDigest)
        assertEquals("9.7.0", toolchain.gradleVersion)
        assertEquals("2.4.21", toolchain.compilerVersion)
        assertEquals(21, toolchain.jvmTarget)
    }

    @Test
    fun keepsAllFourNativeRolesInTheVerifiedDesktopStarterChoice() {
        val baseline = "unreal-5.8.4-58902052"
        val profile = "unreal-5.8.4-58902052-macos-arm64"
        val revision = "2f1336deb5dbc28cb9939715f9e01883ab92af863ec7ec94d4d5a0e936f4b381"
        val declared =
            mapOf(
                ":editor" to "editor",
                ":client" to "client",
                ":server" to "dedicatedServer",
                ":content" to "content",
            )
        val nativeTargets = declared.map { (id, role) -> GameTarget(id, role, "Mac", "arm64", profile, revision) }
        val selection = GameStarterSelection("desktop", "unreal", baseline, listOf(":gameplay"), nativeTargets)
        val choices = StarterGameCombination(selection, listOf(SourceDialect.KOTLIN, SourceDialect.JAVA), emptyList())
        val restored = wire.fromJson(wire.toJson(choices), StarterGameCombination::class.java)
        val current = restored.selection
        val registration =
            ScaffoldRegistration(
                current.moduleIds.single(),
                current.targets.map { it.targetId },
                current.targets.map { PublishedGameTarget(current.engine, current.engineBaseline, it) },
            )
        val read = wire.fromJson(wire.toJson(registration), ScaffoldRegistration::class.java)
        assertEquals("desktop", current.combinationId)
        assertEquals(listOf(SourceDialect.KOTLIN, SourceDialect.JAVA), restored.dialects)
        assertTrue(restored.prerequisites.isEmpty())
        assertEquals(":gameplay", read.moduleId)
        assertEquals(declared.keys, read.targetIds.toSet())
        assertEquals(declared, read.gameTargets.associate { it.target.targetId to it.target.role })
        assertTrue(read.gameTargets.all { it.engine == "unreal" && it.engineBaseline == baseline })
        assertTrue(read.gameTargets.all { it.target.platform == "Mac" && it.target.abi == "arm64" })
        assertTrue(
            read.gameTargets.all {
                it.target.toolProfileId == profile &&
                    it.target.toolProfileRevision == revision
            },
        )
    }
}
