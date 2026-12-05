package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

@EnabledOnOs(OS.LINUX, OS.MAC)
class SdkBuildScopeTest {
    @TempDir
    lateinit var sandbox: Path

    private lateinit var workspace: Path
    private lateinit var module: Path
    private lateinit var target: TargetRef

    @BeforeEach
    fun openTheLotusRingStoryboardModule() {
        workspace = Files.createDirectory(sandbox.toRealPath().resolve("LotusDiamondRing"))
        module = Files.createDirectory(workspace.resolve("lotus-ring-production"))
        target =
            TargetRef(
                WorkspaceRef("lotus-ring", workspace.toUri(), 1),
                ":lotus-ring-production",
                "storyboards",
                "sarga",
                "lotus-ring-graph",
                SourceDialect.KOTLIN,
                module.toUri(),
            )
    }

    @Test
    fun prefersTheFullyQualifiedTargetWhenTheWorkspaceDeclaresTheModule() {
        val full = ":lotus-ring-production:storyboards"
        register(workspace, ":art-a01-lotus-ring-design:storyboards", full)
        register(module, ":storyboards")

        val scope = SdkBuildScope.resolve(target)

        assertEquals(workspace, scope.root)
        assertEquals(target, scope.target)
        assertTrue(scope.declaresTarget())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun usesTheModuleAsItsOwnProjectWhenOnlyItDeclaresTheStoryboard(rootDeclaration: Boolean) {
        if (rootDeclaration) register(workspace, ":art-a01-lotus-ring-design:storyboards")
        register(module, ":storyboards")

        val scope = SdkBuildScope.resolve(target)

        assertEquals(module, scope.root)
        assertEquals(target.copy(module = ":"), scope.target)
        assertTrue(scope.declaresTarget())
    }

    @Test
    fun keepsWorkspaceScopeWhenTheDirectoryHasNoIndependentTargetDeclaration() {
        register(workspace, ":art-a01-lotus-ring-design:storyboards")
        register(module, ":main")

        val scope = SdkBuildScope.resolve(target)

        assertEquals(SdkBuildScope(workspace, target), scope)
    }

    @Test
    fun refusesToResolveAModuleThatPointsToAnotherWorkspace() {
        val other = Files.createDirectory(sandbox.toRealPath().resolve("OtherLotus"))
        register(other, ":storyboards")
        val external = target.copy(moduleRoot = other.toUri())

        val error = assertThrows(IllegalArgumentException::class.java) { SdkBuildScope.resolve(external) }

        assertEquals("The Sarga module directory must be inside the open workspace.", error.message)
    }

    @Test
    fun refusesToResolveAnImportedModuleThroughAnAliasToAnExternalWorkspace() {
        val other = Files.createDirectory(sandbox.toRealPath().resolve("OtherLotus"))
        val alias = Files.createSymbolicLink(workspace.resolve("linked-lotus-production"), other)

        val external = target.copy(moduleRoot = alias.toUri())
        assertThrows(IllegalArgumentException::class.java) { SdkBuildScope.resolve(external) }
    }

    private fun register(
        owner: Path,
        vararg ids: String,
    ) {
        val declarations = mapOf("targets" to ids.map { id -> mapOf("id" to id) })
        Files.writeString(owner.resolve("sarga.project.json"), sdkIdeJson.writeValueAsString(declarations))
    }
}
