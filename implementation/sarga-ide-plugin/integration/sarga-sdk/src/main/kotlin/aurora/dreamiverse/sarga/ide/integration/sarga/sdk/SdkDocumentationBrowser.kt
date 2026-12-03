package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.DocumentationViewRequest
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Operation
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask

/** Manages the local documentation site through the SDK's public browser command. */
internal class SdkDocumentationBrowser(private val channel: SdkConnection) {
    private val sessions = ConcurrentHashMap<DocumentationView, Process>()

    fun browse(request: DocumentationViewRequest): Operation<DocumentationView> = SdkOperation("docs") {
        if (request.target.workspace != channel.workspace) {
            return@SdkOperation sdkFailure("sdk.workspace", "Choose documentation from the active workspace.")
        }
        if ("docs" !in channel.commands) return@SdkOperation channel.unsupported("documentation browser")

        val root = Path.of(channel.workspace.root).toRealPath()
        val module = request.moduleDirectory?.let { Path.of(it).toRealPath() } ?: root
        require(Files.isDirectory(module) && module.startsWith(root)) {
            "The documentation folder must be an existing module directory in the project."
        }
        val child = channel.start(listOf("-C", module.toString(), "docs", "--no-open"))
        attach(child)
        var published = false
        try {
            val url = awaitAddress(child)
            if (url is Result.Failure) return@SdkOperation url
            val view = DocumentationView(id, request.target, (url as Result.Success).value, channel.revision)
            sessions[view] = child
            child.onExit().thenAccept { sessions.remove(view, it) }
            published = true
            Result.success(view)
        } finally {
            if (!published) SdkConnection.terminate(child)
        }
    }

    fun close(view: DocumentationView): Result<Unit> {
        sessions.remove(view)?.let(SdkConnection::terminate)
        return Result.success(Unit)
    }

    private fun awaitAddress(child: Process): Result<URI> {
        val address = CompletableFuture<Result<URI>>()
        val errorOutput = FutureTask { child.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() } }
        Thread.startVirtualThread(errorOutput)
        Thread.startVirtualThread {
            try {
                child.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        if (!address.isDone && line.startsWith("Open: ")) {
                            val uri = URI(line.removePrefix("Open: ").trim())
                            require(
                                uri.scheme == "http" && uri.host?.removeSurrounding("[", "]") in localHosts &&
                                    uri.userInfo == null && uri.port in 1..MAX_TCP_PORT,
                            ) {
                                "The SDK documentation process did not return a valid HTTP loopback address."
                            }
                            address.complete(Result.success(uri))
                        }
                    }
                }
                if (!address.isDone) {
                    SdkConnection.terminate(child)
                    val error = errorOutput.get()
                    address.complete(sdkFailure("sdk.docs", error.ifBlank { "Sarga did not publish a documentation site." }))
                }
            } catch (failure: Exception) {
                address.complete(sdkFailure("sdk.docs", failure.message ?: failure.javaClass.simpleName))
            }
        }
        return address.get()
    }

    private companion object {
        const val MAX_TCP_PORT = 65_535
        val localHosts = setOf("127.0.0.1", "::1", "localhost")
    }
}
