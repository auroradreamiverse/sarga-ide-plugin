package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ProjectSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldPlan
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarter
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ScaffoldStarterQuery
import java.nio.file.Path

internal class IntellijScaffoldChoices(
    private val requests: IntellijRequests,
) {
    suspend fun starter(query: ScaffoldStarterQuery): Choice? {
        val starters = requests.read { it.projectStarters(query) }
        val options =
            starters.map { starter ->
                val detail =
                    listOfNotNull(
                        starter.id,
                        starter.toolchainId,
                        starter.toolchain?.let { "Gradle ${it.gradleVersion}" },
                        "${starter.wrapperMode} wrapper",
                    )
                val targets = if (query.kind == "project") starter.targetIds else emptyList()
                Choice((detail + targets + starter.prerequisites.map { it.message }).joinToString(" · "), starter)
            } + Choice("Empty ${query.kind}", null)
        val choice = requests.choose("Sarga Starter", options) { it.label } ?: return null
        val prerequisites = choice.starter?.prerequisites.orEmpty()
        check(prerequisites.isEmpty()) { prerequisites.joinToString("\n") { it.message } }
        return choice
    }

    suspend fun parent(
        project: ProjectSnapshot,
        starter: ScaffoldStarter?,
    ): String? {
        val modules =
            starter?.parentModuleIds ?: project.targets
                .map { it.ref.module }
                .distinct()
                .filterNot { it == ":" }
        check(modules.isNotEmpty()) { "Select an existing Gradle module before creating a submodule." }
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
            review?.registrations.orEmpty().map {
                "Register ${it.moduleId} · ${it.targetIds.joinToString(", ")}"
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
                    choice.parentModuleId?.let { "Parent $it" },
                ).joinToString(" · ")
            }
        return (listOfNotNull(context) + files + registrations).joinToString("\n")
    }

    data class Choice(
        val label: String,
        val starter: ScaffoldStarter?,
    )
}
