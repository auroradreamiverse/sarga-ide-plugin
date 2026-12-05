package aurora.dreamiverse.sarga.ide.adapter.languageserver

import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** Owns cancellable document reads so a project change can withdraw pending results. */
internal class LspReads : AutoCloseable {
    private val pending = ConcurrentHashMap<URI, Set<CompletableFuture<*>>>()

    fun <T> track(
        resource: URI,
        future: CompletableFuture<T>,
    ): CompletableFuture<T> {
        pending.compute(resource) { _, reads -> reads.orEmpty() + future }
        future.whenComplete { _, _ ->
            pending.computeIfPresent(resource) { _, reads -> (reads - future).takeIf { it.isNotEmpty() } }
        }
        return future
    }

    fun cancel(resource: URI) {
        pending.remove(resource)?.forEach { it.cancel(true) }
    }

    override fun close() {
        pending.keys.toList().forEach(::cancel)
    }
}
