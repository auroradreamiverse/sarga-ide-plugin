package aurora.dreamiverse.sarga.ide.adapter.intellij

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.project.Project
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** Publishes the SDK operation ID while its originating editor request is active. */
internal class IntellijExecutionProgress(
    private val project: Project,
    private val requests: IntellijRequests,
) {
    private val operations = ConcurrentHashMap<String, IntellijActiveExecution>()

    suspend inline fun <reified T> run(
        title: String,
        target: TargetRef,
        input: Any,
        crossinline observe: (SargaProgress) -> Unit,
        crossinline send: SargaWorkflowServer.(JsonElement) -> CompletableFuture<JsonObject>,
    ): T {
        val lock = Any()
        var active: IntellijActiveExecution? = null
        var finished = false
        try {
            return requests.run<T>(title, input, { progress ->
                synchronized(lock) {
                    val id = progress.operationId
                    if (!finished && active == null && id != null) {
                        active =
                            IntellijActiveExecution(id, target, title).also { operation ->
                                operations[id] = operation
                                notifyInventory(target)
                            }
                    }
                }
                observe(progress)
            }, send)
        } finally {
            synchronized(lock) {
                finished = true
                active?.let {
                    if (operations.remove(it.id, it)) notifyInventory(target)
                }
            }
        }
    }

    fun active(target: TargetRef): List<IntellijActiveExecution> =
        operations.values.filter { it.target == target }.sortedBy(IntellijActiveExecution::title)

    private fun notifyInventory(target: TargetRef) {
        if (!project.isDisposed) {
            project.messageBus.syncPublisher(IntellijInventoryListener.TOPIC).activeRunsChanged(target)
        }
    }
}

internal data class IntellijActiveExecution(
    val id: String,
    val target: TargetRef,
    val title: String,
)
