package aurora.dreamiverse.sarga.ide.adapter.debugprotocol

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugFrame
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugSnapshot
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DebugThread

/** Stores protocol integers without recycling stale frame and variable references. */
internal class DapHandles {
    private var next = 1
    private var session: String? = null
    private var revision: Long? = null
    private var inspectable = false
    private val threads = mutableMapOf<String, Int>()
    private val frames = mutableMapOf<String, Int>()
    private val scopes = mutableMapOf<DapVariableSource, Int>()
    private var snapshot: DebugSnapshot? = null

    fun update(value: DebugSnapshot) {
        if (session != value.sessionId) threads.clear()
        if (session != value.sessionId || revision != value.revision || inspectable != value.inspectable()) {
            frames.clear()
            scopes.clear()
        }
        session = value.sessionId
        revision = value.revision
        inspectable = value.inspectable()
        snapshot = value
        val currentThreads = nativeThreads().map { it.id }.toSet()
        threads.keys.retainAll(currentThreads)
        for (thread in currentThreads) threads.getOrPut(thread, ::allocate)
    }

    fun nativeThreads(): List<DebugThread> {
        val current = snapshot ?: return emptyList()
        return (current.threads + current.frames.map { DebugThread(it.threadId, it.threadId) }).distinctBy { it.id }
    }

    val threadIds: Map<String, Int> get() = threads.toMap()

    fun threadId(id: String): Int? = threads[id]

    fun nativeThread(id: Int): String? = threads.entries.firstOrNull { it.value == id }?.key

    fun frameId(frame: DebugFrame): Int = frames.getOrPut(frame.frameId, ::allocate)

    fun nativeFrame(id: Int): DebugFrame? = findFrame(frames, id)

    fun scope(source: DapVariableSource): Int = scopes.getOrPut(source, ::allocate)

    fun scopeReference(id: Int): DapVariableSource? =
        if (inspectable) scopes.entries.firstOrNull { it.value == id }?.key else null

    fun clear() {
        snapshot = null
        session = null
        revision = null
        inspectable = false
        threads.clear()
        frames.clear()
        scopes.clear()
    }

    private fun findFrame(index: Map<String, Int>, id: Int): DebugFrame? {
        if (!inspectable) return null
        val frame = index.entries.firstOrNull { it.value == id }?.key ?: return null
        return snapshot?.frames?.firstOrNull { it.frameId == frame }
    }

    private fun allocate(): Int = next++
}

/** Identifies either a native scope or a frame that already contains projected values. */
internal data class DapVariableSource(
    val reference: String,
    val native: Boolean,
)

internal fun DebugSnapshot.inspectable(): Boolean = mode == "paused" || mode == "inspection"
