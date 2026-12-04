package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import com.fasterxml.jackson.databind.node.ObjectNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.file.Files
import java.nio.file.Path

class SdkProjectManifestTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun retainsTheInstalledModelStarterFilesAndTargets() {
        val project = root.toRealPath()
        val manifest = SdkProjectManifest(project)
        val review = manifest.read(plan("model-project-plan.json"), "files")
        val selected = project.resolve("render-gallery")
        assertEquals(selected, manifest.destination(review, "render-gallery"))
        assertEquals(":", review.registrations.single().moduleId)
        assertEquals(listOf(":main", ":smoke"), review.registrations.single().targetIds)
        assertTrue(review.files.all { it.before == null && Path.of(it.path).startsWith(selected) })
        assertTrue(review.files.any { Path.of(it.path).endsWith("gradle/wrapper/gradle-wrapper.jar") })
        assertFalse(Files.exists(selected))
    }

    @Test
    fun retainsTheCourseGameRolesAndRejectsAnUnregisteredRole() {
        val response = plan("game-project-plan.json")
        val manifest = SdkProjectManifest(root.toRealPath())
        val review = manifest.read(response, "files")
        val native = review.registrations.flatMap { it.gameTargets }
        assertEquals(setOf("editor", "client", "dedicatedServer", "content"), native.map { it.target.role }.toSet())
        assertTrue(native.all { it.engine == "unreal" })
        val registration = response.items("registrations").first { it.has("gameTargets") } as ObjectNode
        registration.putArray("targetIds").add(":unrelated")
        val failure = assertThrows(IllegalArgumentException::class.java) { manifest.read(response, "files") }
        assertEquals("Sarga returned game facts for an unregistered target.", failure.message)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "/outside/settings.gradle.kts",
            "../settings.gradle.kts",
            "render-gallery/../settings.gradle.kts",
            ".",
        ],
    )
    fun rejectsAnSdkFileThatDoesNotIdentifyAnOwnedProjectPath(locator: String) {
        val response = plan("model-project-plan.json")
        val first = response.items("files").first() as ObjectNode
        first.put("path", locator)
        assertThrows(
            IllegalArgumentException::class.java,
        ) { SdkProjectManifest(root.toRealPath()).read(response, "files") }
    }

    @ParameterizedTest
    @ValueSource(strings = ["null", "0", "false", "{}", "[]"])
    fun rejectsAMalformedBeforeDigestInsteadOfTreatingItAsANewFile(value: String) {
        val response = plan("model-project-plan.json")
        val first = response.items("files").first() as ObjectNode
        first.replace("before", sdkIdeJson.readTree(value))
        val failure =
            assertThrows(
                IllegalArgumentException::class.java,
            ) { SdkProjectManifest(root.toRealPath()).read(response, "files") }
        assertTrue(failure.message.orEmpty().contains("before"), failure.message)
    }

    @Test
    fun rejectsDuplicatePathsAndInvalidActionsOrDigests() {
        val manifest = SdkProjectManifest(root.toRealPath())
        val duplicate = plan("model-project-plan.json")
        duplicate.withArray("files").add(duplicate.items("files").first().deepCopy<ObjectNode>())
        val duplicated = assertThrows(IllegalArgumentException::class.java) { manifest.read(duplicate, "files") }
        assertEquals("The SDK project manifest is empty or contains duplicate paths.", duplicated.message)

        val update = plan("model-project-plan.json")
        (update.items("files").first() as ObjectNode).put("action", "update")
        val unpinned = assertThrows(IllegalArgumentException::class.java) { manifest.read(update, "files") }
        assertEquals("Sarga returned an inconsistent project file action.", unpinned.message)

        val digest = plan("model-project-plan.json")
        (digest.items("files").first() as ObjectNode).put("after", "unverified")
        val invalid = assertThrows(IllegalArgumentException::class.java) { manifest.read(digest, "files") }
        assertEquals("Sarga returned an invalid project file digest.", invalid.message)
    }

    private fun plan(name: String): ObjectNode =
        checkNotNull(javaClass.getResourceAsStream("/sdk-batch/$name")).use { sdkIdeJson.readTree(it) as ObjectNode }
}
