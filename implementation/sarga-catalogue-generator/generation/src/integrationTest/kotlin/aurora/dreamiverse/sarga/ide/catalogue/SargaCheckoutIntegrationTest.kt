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

    private val manifest = Path.of("gradle", "product-modules.json")
    private val productModules = """{"schemaVersion":1,"rootName":"aurora.sarga.language","group":"aurora.sarga.language","modules":[]}"""

    @Test
    fun `reads tracked files from a detached checkout and excludes untracked syntax`() {
        val revision = commitProductModules()
        catalogueGit(directory, "checkout", "--detach", revision)
        Files.writeString(directory.resolve("LocalOnly.kt"), "private val localOnly = true")

        val checkout = SargaCheckout.open(directory, revision)

        assertEquals(directory.toRealPath(), checkout.root)
        assertEquals(revision, checkout.revision)
        assertEquals(listOf(manifest), checkout.trackedPaths())
        assertEquals(productModules, checkout.readSource(manifest))
        val error = assertThrows<IllegalArgumentException> { checkout.readSource(Path.of("LocalOnly.kt")) }
        assertTrue(error.message.orEmpty().contains("LocalOnly.kt"))
        assertEquals("?? LocalOnly.kt", catalogueGit(directory, "status", "--porcelain"))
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
    fun `requires a tracked Sarga product manifest`() {
        val revision = commitCatalogueFixture(directory)
        writeProductModules()

        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, revision) }

        assertTrue(error.message.orEmpty().contains(manifest.toString()))
    }

    @Test
    fun `rejects changes to the pinned source files`() {
        val revision = commitProductModules()
        Files.writeString(directory.resolve(manifest), "{}")

        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, revision) }

        assertTrue(error.message.orEmpty().contains("must match $revision"))
    }

    @Test
    fun rejectsTrackedSourceReplacedWithDirectoryAfterOpen() {
        val revision = commitProductModules()
        val checkout = SargaCheckout.open(directory, revision)
        val source = directory.resolve(manifest)
        Files.delete(source)
        Files.createDirectory(source)

        val error = assertThrows<IllegalArgumentException> { checkout.readSource(manifest) }

        assertEquals("Sarga source is not a regular file in the checkout: $manifest", error.message)
    }

    @Test
    fun rejectsTrackedSourceRedirectedOutsideCheckoutAfterOpen() {
        val root = Files.createDirectory(directory.resolve("sarga"))
        val source = root.resolve(manifest)
        Files.createDirectories(source.parent)
        Files.writeString(source, productModules)
        val checkout = SargaCheckout.open(root, commitCatalogueFixture(root))
        val external = Files.writeString(directory.resolve("external.json"), "{}")
        Files.delete(source)
        Files.createSymbolicLink(source, external)

        val error = assertThrows<IllegalArgumentException> { checkout.readSource(manifest) }

        assertEquals("Sarga source is not a regular file in the checkout: $manifest", error.message)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_REFERENCE_CHECKOUT", matches = ".+")
    fun `reads the pinned Sarga reference in place`() {
        val reference = Path.of(System.getenv("SARGA_REFERENCE_CHECKOUT"))
        val revision = System.getenv("SARGA_REFERENCE_REVISION")

        val checkout = SargaCheckout.open(reference, revision)

        assertEquals(reference.toRealPath(), checkout.root)
        assertEquals(revision, checkout.revision)
        assertTrue(checkout.readSource(manifest).contains("\"project\": \":libraries.blender.scene\""))
    }

    private fun commitProductModules(): String {
        writeProductModules()
        return commitCatalogueFixture(directory)
    }

    private fun writeProductModules() {
        Files.createDirectory(directory.resolve(manifest.parent))
        Files.writeString(directory.resolve(manifest), productModules)
    }
}
