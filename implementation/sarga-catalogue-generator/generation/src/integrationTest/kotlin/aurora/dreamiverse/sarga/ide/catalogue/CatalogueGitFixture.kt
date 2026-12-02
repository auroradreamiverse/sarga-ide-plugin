package aurora.dreamiverse.sarga.ide.catalogue

import org.junit.jupiter.api.Assertions.assertEquals
import java.nio.file.Path

internal fun commitCatalogueFixture(directory: Path): String {
    catalogueGit(directory, "init", "--quiet")
    catalogueGit(directory, "add", ".")
    catalogueGit(
        directory,
        "-c",
        "user.name=Catalogue Integration",
        "-c",
        "user.email=catalogue-test@example.invalid",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "--quiet",
        "--allow-empty",
        "--message",
        "Fixture for checkout provenance",
    )
    return catalogueGit(directory, "rev-parse", "HEAD")
}

internal fun catalogueGit(
    directory: Path,
    vararg arguments: String,
): String {
    val process =
        ProcessBuilder("git", "-C", directory.toString(), *arguments)
            .redirectErrorStream(true)
            .start()
    val reader = process.inputStream.bufferedReader()
    val output = reader.use { it.readText().trim() }
    assertEquals(0, process.waitFor(), output)
    return output
}
