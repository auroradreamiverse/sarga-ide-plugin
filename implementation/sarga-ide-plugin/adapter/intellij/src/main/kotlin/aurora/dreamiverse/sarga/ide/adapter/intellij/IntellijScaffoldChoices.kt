package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.GameStarterSelection
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import java.nio.file.Path

internal class IntellijScaffoldChoices(
    private val requests: IntellijRequests,
) {
    suspend fun starter(
        query: ScaffoldStarterQuery,
        selectedParent: String? = null,
    ): Choice? {
        val starters = requests.read { it.projectStarters(query) }
        val wrapper = if (query.kind == "project") "verified" else "preserve"
        val available =
            starters.filter {
                it.wrapperMode == wrapper && (selectedParent == null || selectedParent in it.parentModuleIds)
            }
        val options = available.flatMap { choices(it, query.kind) }.toMutableList()
        if (starters.none { it.id == "empty" }) options.add(Choice("Empty ${query.kind}"))
        val choice = requests.choose("Sarga Starter", options) { it.label } ?: return null
        check(choice.prerequisites.isEmpty()) { choice.prerequisites.joinToString("\n") }
        return choice
    }

    private fun choices(
        starter: ScaffoldStarter,
        kind: String,
    ): List<Choice> {
        val detail =
            listOfNotNull(
                starter.id,
                starter.toolchainId,
                starter.toolchain?.let { "Gradle ${it.gradleVersion}" },
                "${starter.wrapperMode} wrapper",
            )
        val prerequisites = starter.prerequisites.map { it.message }
        if (starter.gameCombinations.isEmpty()) {
            val targets = if (kind == "project") starter.targetIds else emptyList()
            val label =
                if (starter.id == "empty" && prerequisites.isEmpty()) {
                    "Empty $kind"
                } else {
                    (detail + targets + prerequisites).joinToString(" · ")
                }
            return listOf(Choice(label, starter, prerequisites = prerequisites))
        }
        return starter.gameCombinations.map { combination ->
            val selection = combination.selection
            val targets = selection.targets.map { "${it.targetId} (${it.platform})" }
            val reasons = prerequisites + combination.prerequisites.map { it.message }
            val context = detail + selection.combinationId + selection.engineBaseline
            val label = (context + targets + reasons).joinToString(" · ")
            Choice(label, starter, selection, reasons)
        }
    }

    suspend fun parent(
        project: ProjectSnapshot,
        starter: ScaffoldStarter?,
        selected: String?,
    ): String? {
        val modules =
            (
                starter?.parentModuleIds ?: (
                    project.declaredModules.keys +
                        project.targets.map {
                            it.ref.module
                        }
                ).toList()
            ).filter { it != ":" && (selected == null || it == selected) }
        check(modules.isNotEmpty()) { "Choose an eligible published parent module for this starter." }
        return requests.choose("Parent Gradle Module", modules) { it }
    }

    fun detail(plan: ScaffoldPlan): String {
        check(plan.diagnostics.isEmpty()) { plan.diagnostics.joinToString("\n") { it.message } }
        val review = plan.review
        val files =
            if (review == null) {
                plan.changes.map { "${if (it.before == null) "Create" else "Update"} ${Path.of(it.path)}" }
            } else {
                review.files.map { "${if (it.before == null) "Create" else "Update"} ${Path.of(it.path)}" }
            }
        val registrations =
            review?.registrations.orEmpty().flatMap { registration ->
                val module = "Register ${registration.moduleId} · ${registration.targetIds.joinToString(", ")}"
                val details =
                    registration.gameTargets.map { game ->
                        val target = game.target
                        listOf(
                            target.targetId,
                            target.role,
                            "${target.platform} ${target.abi}",
                            game.engineBaseline,
                            target.toolProfileId,
                        ).joinToString(" · ")
                    }
                listOf(module) + details
            }
        val context =
            review?.selection?.let { choice ->
                val starter = choice.starter
                listOfNotNull(
                    "${starter.id} (revision ${starter.revision})",
                    "${choice.dialect.id.replaceFirstChar(Char::uppercaseChar)} syntax",
                    starter.toolchainId,
                    starter.toolchain?.let { "Gradle ${it.gradleVersion}" },
                    "${starter.wrapperMode} wrapper",
                    choice.gameSelection?.combinationId,
                    choice.parentModuleId?.let { "Parent $it" },
                ).joinToString(" · ")
            }
        return (listOfNotNull(context) + files + registrations).joinToString("\n")
    }

    data class Choice(
        val label: String,
        val starter: ScaffoldStarter? = null,
        val gameSelection: GameStarterSelection? = null,
        val prerequisites: List<String> = emptyList(),
    )
}
