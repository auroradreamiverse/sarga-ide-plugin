package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.BuildAction
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Page
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.PipelineEntry
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.RunRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TestCaseRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceInventoryChange
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import com.intellij.util.messages.Topic
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URI

internal interface IntellijInventoryListener {
    fun projectChanged(root: URI) {}

    fun scaffoldCreated(root: URI) {}

    fun moduleCreated(
        root: URI,
        module: String,
    ) {}

    fun inventoryChanged(change: WorkspaceInventoryChange) {}

    fun activeRunsChanged(target: TargetRef) {}

    companion object {
        val TOPIC = Topic.create("Sarga project inventory changes", IntellijInventoryListener::class.java)
    }
}

internal enum class IntellijInventorySection(
    val title: String,
) {
    TESTS("Tests"),
}

internal sealed interface IntellijInventorySelection {
    data class Pipeline(
        val registration: PipelineEntry,
    ) : IntellijInventorySelection

    data class Storyboard(
        val board: ArtefactRef,
    ) : IntellijInventorySelection

    data class Asset(
        val ref: ArtefactRef,
    ) : IntellijInventorySelection

    data class Result(
        val ref: ArtefactRef,
    ) : IntellijInventorySelection

    data class Test(
        val test: TestCaseRef,
        val suite: Boolean,
    ) : IntellijInventorySelection

    data class Run(
        val run: RunRef,
    ) : IntellijInventorySelection

    data class Operation(
        val id: String,
    ) : IntellijInventorySelection

    data class GameEntry(
        val id: String,
        val actions: List<BuildAction>,
    ) : IntellijInventorySelection
}

internal data class IntellijInventoryEntry(
    val title: String,
    val detail: String?,
    val selection: IntellijInventorySelection,
) {
    override fun toString(): String = listOfNotNull(title, detail).joinToString(" · ")
}

internal class IntellijProjectInventory(
    private val requests: IntellijRequests,
) {
    suspend fun hierarchy(workspace: WorkspaceRef) = requests.read { it.buildHierarchy(workspace) }

    suspend fun pipeline(
        target: TargetRef,
        id: String,
    ): PipelineEntry? =
        pages { cursor ->
            requests.query<Page<PipelineEntry>>(BoardList(target, cursor), SargaWorkflowServer::listedPipelines)
        }.singleOrNull { it.id == id }

    suspend fun gameEntries(target: TargetRef): List<IntellijInventoryEntry> =
        gameEntrySelections(requests.read { it.buildActions(target) })

    suspend fun tests(target: TargetRef): List<IntellijInventoryEntry> {
        val tests = requests.query<List<TestCaseRef>>(target, SargaWorkflowServer::tests)
        val suites =
            tests.distinctBy(TestCaseRef::suite).map {
                IntellijInventoryEntry(it.suite, "Test suite", IntellijInventorySelection.Test(it, suite = true))
            }
        return suites +
            tests.map {
                IntellijInventoryEntry(it.id, it.suite, IntellijInventorySelection.Test(it, suite = false))
            }
    }

    private suspend fun <T> pages(query: suspend (String?) -> Page<T>): List<T> =
        buildList {
            val first = query(null)
            addAll(first.items)
            val visited = mutableSetOf<String>()
            var next = first.next
            while (next != null) {
                currentCoroutineContext().ensureActive()
                check(visited.add(next)) { "The Sarga provider repeated a catalogue cursor." }
                val page = query(next)
                check(page.revision == first.revision) { "The Sarga catalogue changed. Open the selection again." }
                addAll(page.items)
                next = page.next
            }
        }
}

internal fun gameEntrySelections(actions: List<BuildAction>): List<IntellijInventoryEntry> =
    actions
        .flatMap { action ->
            action.native
                ?.entryIds
                .orEmpty()
                .distinct()
                .map { id -> id to action }
        }.groupBy({ it.first }, { it.second })
        .map { (id, candidates) ->
            IntellijInventoryEntry(
                id.substringAfterLast(':'),
                null,
                IntellijInventorySelection.GameEntry(id, candidates),
            )
        }
