package aurora.dreamiverse.sarga.ide.adapter.languageserver

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.util.concurrent.CompletableFuture

class LspReadsTest {
    @Test
    fun closesPendingReadsAcrossDocumentsAndKeepsAlreadyCompletedReplies() {
        val studio = URI.create("file:///studio/acting/Preview.sarga")
        val desktop = URI.create("file:///studio/desktop/Main.sarga")
        val reads = LspReads()
        val alreadyReceived = reads.track(studio, CompletableFuture.completedFuture("Reviewed preview"))
        val first = reads.track(studio, CompletableFuture<String>())
        val second = reads.track(desktop, CompletableFuture<String>())
        reads.cancel(URI.create("file:///studio/missing/Other.sarga"))
        assertFalse(first.isDone)
        assertFalse(second.isDone)
        reads.close()
        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
        assertEquals("Reviewed preview", alreadyReceived.join())
    }

    @Test
    fun keepsOtherPendingReadsWhenOneCompletes() {
        val source = URI.create("file:///studio/acting/Preview.sarga")
        LspReads().use { reads ->
            val symbols = reads.track(source, CompletableFuture<List<String>>())
            val references = reads.track(source, CompletableFuture<List<String>>())

            assertTrue(symbols.complete(listOf("keyLight")))
            assertFalse(references.isDone)
            reads.cancel(source)

            assertEquals(listOf("keyLight"), symbols.join())
            assertTrue(references.isCancelled)
        }
    }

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
