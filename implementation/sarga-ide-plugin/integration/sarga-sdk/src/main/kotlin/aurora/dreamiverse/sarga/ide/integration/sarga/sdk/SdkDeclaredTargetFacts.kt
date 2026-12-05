package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DependencyView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetModel
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.fasterxml.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Projects the SDK's admitted source, library and profile facts into the editor model. */
internal class SdkDeclaredTargetFacts(
    private val root: Path,
    private val target: SdkPublishedTarget,
) {
    fun model(
        ref: TargetRef,
        facts: JsonNode,
        capabilities: CapabilitySet,
    ): TargetModel {
        val sources =
            facts
                .items("sourceSets")
                .flatMap { row ->
                    listOf("sargaRoot", "kotlinRoot").map { checkedPath(target.directory, sdkIdeText(row, it)).toUri() }
                }.distinct()
        val profiles =
            facts.items("profiles").map { sdkIdeText(it, "candidateId") } +
                listOfNotNull(facts.path("toolProfileId").textValue(), capabilities.gameTarget?.target?.toolProfileId)
        return TargetModel(
            ref = ref,
            sources = sources,
            outputs = emptyList(),
            dependencies = dependencies(facts),
            profileIds = profiles.distinct(),
            capabilities = capabilities,
            kind = sdkIdeText(facts, "targetKind").uppercase(),
            resourceOnly = target.resourceOnly,
            gameTarget = capabilities.gameTarget,
        )
    }

    private fun dependencies(facts: JsonNode): List<DependencyView> =
        (
            facts.items("compileLibraries").map { dependency(it, "compile") } +
                facts.items("runtimeLibraries").map { dependency(it, "runtime") }
        ).distinct()

    private fun dependency(
        row: JsonNode,
        scope: String,
    ): DependencyView {
        val identity = sdkIdeText(row, "id")
        val kind =
            when (sdkIdeText(row, "kind")) {
                "project" -> "projectComponent"
                "component" -> "moduleComponent"
                "jvm" -> "jvmModule"
                else -> error("Sarga returned an unknown declared dependency kind.")
            }
        val archive =
            row.path("archivePath").textValue()?.let { address ->
                val path = checkedPath(root, address)
                val expected = sdkIdeText(row, "sha256")
                if (Files.isRegularFile(path, NOFOLLOW_LINKS) && artefactDigest(path) == expected) {
                    ArtefactRef(path.toUri(), "jar", expected, null, null, null)
                } else {
                    null
                }
            }
        return DependencyView(identity, kind, null, archive, scope)
    }

    private fun checkedPath(
        owner: Path,
        relative: String,
    ): Path {
        val path = owner.resolve(relative).normalize()
        require(!Path.of(relative).isAbsolute && path.startsWith(owner)) {
            "Sarga published a path outside its owning project: $relative."
        }
        val ancestor = generateSequence(path, Path::getParent).first { Files.exists(it, NOFOLLOW_LINKS) }
        val canonical = ancestor.toRealPath().resolve(ancestor.relativize(path))
        require(canonical.startsWith(owner)) { "Sarga published a path linked outside its owning project: $relative." }
        return canonical
    }
}
