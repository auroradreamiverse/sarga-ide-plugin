package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class SargaCheckoutIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `accepts a pinned root on detached HEAD`() {
        val revision = commitProductModules()
        git("checkout", "--detach", revision)

        val checkout = SargaCheckout.open(directory, revision)

        assertEquals(directory.toRealPath(), checkout.root)
        assertEquals(revision, checkout.revision)
        assertEquals("", git("status", "--porcelain"))
    }

    @Test
    fun `rejects a subdirectory of the input repository`() {
        val revision = commitProductModules()
        val error = assertThrows<IllegalArgumentException> {
            SargaCheckout.open(directory.resolve("gradle"), revision)
        }

        assertTrue(error.message.orEmpty().contains("checkout root"))
    }

    @Test
    fun `rejects a directory outside a Git checkout`() {
        val error = assertThrows<IllegalArgumentException> {
            SargaCheckout.open(directory, "a".repeat(40))
        }

        assertTrue(error.message.orEmpty().contains("Cannot read the Sarga Git revision"))
    }

    @Test
    fun `reports the expected and actual revisions`() {
        val actual = commitProductModules()
        val expected = "a".repeat(40)
        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, expected) }

        assertTrue(error.message.orEmpty().contains(actual))
        assertTrue(error.message.orEmpty().contains(expected))
    }

    @Test
    fun `requires Sarga product module metadata`() {
        val revision = initialCommit()

        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, revision) }

        assertTrue(error.message.orEmpty().contains("gradle/product-modules.json"))
    }

    @Test
    fun `rejects tracked changes after checkout`() {
        val revision = commitProductModules()
        Files.writeString(directory.resolve("gradle/product-modules.json"), "{}")

        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, revision) }

        assertTrue(error.message.orEmpty().contains("must match the pinned commit"))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun `identifies the pinned Sarga reference in place`() {
        val reference = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
        val revision = System.getenv("SARGA_REFERENCE_REVISION")

        val checkout = SargaCheckout.open(reference, revision)

        assertEquals(reference.toRealPath(), checkout.root)
        assertEquals(revision, checkout.revision)
    }

    private fun commitProductModules(): String {
        val gradle = Files.createDirectory(directory.resolve("gradle"))
        Files.writeString(
            gradle.resolve("product-modules.json"),
            """{"schemaVersion":1,"rootName":"aurora.sarga.language","group":"aurora.sarga.language","modules":[]}""",
        )
        return initialCommit()
    }

    private fun initialCommit(): String {
        git("init", "--quiet")
        git("add", ".")
        git(
            "-c", "user.name=Catalogue Integration",
            "-c", "user.email=catalogue-test@example.invalid",
            "-c", "commit.gpgsign=false",
            "commit", "--quiet", "--allow-empty", "--message", "Fixture for checkout provenance",
        )
        return git("rev-parse", "HEAD")
    }

    private fun git(vararg arguments: String): String {
        val process = ProcessBuilder("git", "-C", directory.toString(), *arguments)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        assertEquals(0, process.waitFor(), output)
        return output
    }
}
