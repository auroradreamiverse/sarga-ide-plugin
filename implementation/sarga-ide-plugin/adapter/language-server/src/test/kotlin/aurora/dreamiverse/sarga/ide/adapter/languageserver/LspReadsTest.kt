package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CompletableFuture

class LspReadsTest {
    @Test
    fun cancelsOnlyTheChangedDocumentAndAllowsItsNextRead() {
        val affected = URI.create("file:///studio/acting/Preview.sarga")
        val unrelated = URI.create("file:///studio/desktop/Main.sarga")
        LspReads().use { reads ->
            val initial = reads.track(affected, CompletableFuture<String>())
            val second = reads.track(affected, CompletableFuture<String>())
            val other = reads.track(unrelated, CompletableFuture<String>())
            reads.cancel(affected)

            assertTrue(initial.isCancelled)
            assertTrue(second.isCancelled)
            assertFalse(other.isDone)
            val fresh = reads.track(affected, CompletableFuture<String>())
            assertTrue(fresh.complete("Current project revision"))
            assertEquals("Current project revision", fresh.join())
            assertTrue(other.complete("Unrelated project"))
            assertEquals("Unrelated project", other.join())
        }
    }
}
