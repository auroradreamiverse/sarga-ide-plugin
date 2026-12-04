package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Diagnostic
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.CompletableFuture

/** Discovers public exports once per SDK host, declared graph, target, dialect, and bundled module set. */
internal class SdkEditorExports {
    private val catalogues = mutableMapOf<Pair<String?, String>, Load>()

    @Synchronized
    fun visible(
        requests: SdkIdeRequests,
        expected: Map<String, String>,
    ): SdkExportVisibility {
        if (expected.isEmpty()) return SdkExportVisibility()
        val (generation, scope) = requests.exportScope
        val selection = scope["targetId"] to scope.getValue("dialect")
        val key = Key(generation, scope, expected)
        val current = catalogues[selection]
        val job =
            if (current?.key == key) {
                current.result
            } else {
                current?.result?.cancel(false)
                start(requests, key).also { catalogues[selection] = Load(key, it) }
            }
        return job.getNow(SdkExportVisibility(visibleIds = emptySet(), loading = true))
    }

    private fun start(
        requests: SdkIdeRequests,
        key: Key,
    ): CompletableFuture<SdkExportVisibility> {
        val result = CompletableFuture<SdkExportVisibility>()
        Thread.startVirtualThread {
            val exports =
                runCatching {
                    ExportPages(requests, key.expected, key.scope.getValue("dialect")).collect { result.isCancelled }
                }.getOrElse { failure ->
                    SdkExportVisibility(
                        visibleIds = emptySet(),
                        diagnostics = listOf(sdkDiagnostic("sdk.editor-exports", failure.message.orEmpty())),
                    )
                }
            result.complete(exports)
        }
        return result
    }

    private data class Load(
        val key: Key,
        val result: CompletableFuture<SdkExportVisibility>,
    )

    private data class Key(
        val generation: String,
        val scope: Map<String, String>,
        val expected: Map<String, String>,
    )
}

/** Public authoring identities verified against the bundled catalogue. */
internal data class SdkExportVisibility(
    val visibleIds: Set<String>? = null,
    val fingerprints: Map<String, String> = emptyMap(),
    val receivers: Map<String, String> = emptyMap(),
    val resultTypes: Map<String, String> = emptyMap(),
    val diagnostics: List<Diagnostic> = emptyList(),
    val loading: Boolean = false,
)

private class ExportPages(
    private val requests: SdkIdeRequests,
    private val expected: Map<String, String>,
    private val dialect: String,
) {
    private val modules = expected.keys.toSortedSet()
    private val fingerprints = mutableMapOf<String, String>()
    private val exports = mutableMapOf<String, ExportTypes>()
    private val cursors = mutableSetOf<String>()
    private var revision: String? = null

    fun collect(cancelled: () -> Boolean): SdkExportVisibility {
        var cursor: String? = null
        while (modules.isNotEmpty() && !cancelled()) {
            val payload =
                mapOf("moduleIds" to modules.toList(), "limit" to PAGE_LIMIT) +
                    listOfNotNull(cursor?.takeIf(String::isNotEmpty)?.let { "cursor" to it })
            when (val next = requests.query("editor.exports.list", payload)) {
                is Result.Failure -> return SdkExportVisibility(visibleIds = emptySet(), diagnostics = next.diagnostics)
                is Result.Success -> cursor = accept(next.value)
            }
            if (cursor == null) break
        }
        return SdkExportVisibility(
            visibleIds = exports.keys.toSet(),
            fingerprints = fingerprints.toMap(),
            receivers = exports.mapNotNull { (id, types) -> types.receiver?.let { id to it } }.toMap(),
            resultTypes = exports.mapNotNull { (id, types) -> types.result?.let { id to it } }.toMap(),
        )
    }

    private fun accept(page: JsonNode): String? {
        val selection = page.sdkText("revision")
        require(revision == null || revision == selection) { "The SDK export inventory changed during discovery." }
        revision = selection
        val incompatible = page.sdkRecords("items").mapNotNull(::record).toSet()
        if (incompatible.isNotEmpty()) {
            modules.removeAll(incompatible)
            revision = null
            cursors.clear()
            // Preserve mismatch diagnostics and rebuild compatible exports from the narrowed inventory.
            fingerprints.keys.removeAll(modules)
            exports.clear()
            return START
        }
        return if (page.hasNonNull("nextCursor")) {
            val next = page.sdkText("nextCursor")
            require(next.isNotBlank() && cursors.add(next)) { "The SDK export cursor did not advance." }
            next
        } else {
            null
        }
    }

    private fun record(item: JsonNode): String? {
        val module = item.sdkText("moduleId")
        require(module in modules) { "The SDK returned exports outside the selected catalogue modules." }
        val fingerprint = item.sdkText("moduleFingerprint")
        val previous = fingerprints.putIfAbsent(module, fingerprint)
        require(
            previous == null || previous == fingerprint,
        ) { "The SDK returned inconsistent fingerprints for $module." }
        if (expected[module] != fingerprint) return module
        val predicates = item.sdkRecords("applicability")
        if (item.sdkText("state") == "available" &&
            (predicates.isEmpty() || predicates.any { it.sdkText("dialect") == dialect })
        ) {
            val id = item.sdkText("exportId")
            val types = ExportTypes(item.get("receiverType")?.textValue(), item.get("resultType")?.textValue())
            val earlier = exports.putIfAbsent(id, types)
            require(earlier == null || earlier == types) { "The SDK export identity $id changed." }
        }
        return null
    }

    private data class ExportTypes(
        val receiver: String?,
        val result: String?,
    )

    private companion object {
        const val PAGE_LIMIT = 100
        const val START = ""
    }
}
