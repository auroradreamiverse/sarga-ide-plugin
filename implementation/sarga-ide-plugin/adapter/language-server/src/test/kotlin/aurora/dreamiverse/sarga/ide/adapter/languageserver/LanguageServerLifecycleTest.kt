package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.eclipse.lsp4j.InitializeParams
import org.eclipse.lsp4j.InitializedParams
import org.eclipse.lsp4j.jsonrpc.ResponseErrorException
import org.eclipse.lsp4j.jsonrpc.messages.ResponseErrorCode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CompletionException

class LanguageServerLifecycleTest {
    @Test
    fun acceptsOneInitializationForTheConnectionAndKeepsShutdownIdempotent() {
        SargaClientComposition().use { clients ->
            val unexpectedExit: (Int) -> Unit = { error("Shutdown must leave the exit decision to the client.") }
            SargaLanguageServer(clients, Runnable::run, unexpectedExit).use { server ->
                server.initialized(InitializedParams())
                val accepted = server.initialize(InitializeParams()).join()
                assertEquals("Sarga", accepted.serverInfo.name)
                assertEquals("utf-16", accepted.capabilities.positionEncoding)
                server.initialized(InitializedParams())
                server.initialized(InitializedParams())

                assertInitializationDenied(server)
                assertNull(server.shutdown().join())
                assertNull(server.shutdown().join())
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun exitsWithTheStatusOfTheShutdownHandshake(shutdown: Boolean) {
        val statuses = mutableListOf<Int>()
        SargaClientComposition().use { clients ->
            SargaLanguageServer(clients, Runnable::run) { status -> statuses.add(status) }.use { server ->
                if (shutdown) assertNull(server.shutdown().join())
                server.exit()
                assertEquals(listOf(if (shutdown) 0 else 1), statuses)
                assertInitializationDenied(server)
            }
        }
    }

    private fun assertInitializationDenied(server: SargaLanguageServer) {
        val failure =
            assertThrows(CompletionException::class.java) {
                server.initialize(InitializeParams()).join()
            }
        val rejected = assertInstanceOf(ResponseErrorException::class.java, failure.cause)
        assertEquals(ResponseErrorCode.InvalidRequest.value, rejected.responseError.code)
    }
}
