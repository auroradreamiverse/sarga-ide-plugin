package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SargaCheckoutTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `requires a full revision`() {
        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(directory, "e1378f3") }

        assertTrue(error.message.orEmpty().contains("full Sarga Git revision"))
    }

    @Test
    fun `reports a missing checkout directory`() {
        val path = directory.resolve("missing")
        val error = assertThrows<IllegalArgumentException> { SargaCheckout.open(path, "a".repeat(40)) }

        assertTrue(error.message.orEmpty().contains(path.toString()))
    }
}
