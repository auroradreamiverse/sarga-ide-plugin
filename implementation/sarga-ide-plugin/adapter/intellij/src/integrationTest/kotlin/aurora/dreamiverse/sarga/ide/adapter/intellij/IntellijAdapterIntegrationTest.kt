package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

private const val PACKAGED_NATIVE_TIMEOUT_SECONDS = 120L

class IntellijAdapterIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `packaged IntelliJ server discovers the standalone gallery and reports its exact pin`() {
        val boards = Files.createDirectory(temp.resolve("editorial"))
        val lock = Files.createDirectory(boards.resolve("gradle")).resolve("presentation.lock.json")
        val digest = "f".repeat(64)
        Files.writeString(
            lock,
            """{"schemaVersion":1,"pluginId":"aurora.dreamiverse.sarga.presentation","version":"98.3.0","manifestSha256":"$digest"}""",
        )
        withPackagedServer { input, output ->
            val opened =
                request(
                    input,
                    output,
                    2,
                    "sarga/project/openPresentation",
                    JsonObject().apply { addProperty("root", boards.toUri().toString()) },
                ).asJsonObject
            val workspace = opened.getAsJsonObject("workspace")
            assertEquals(boards.toRealPath(), Path.of(URI.create(workspace.get("root").asString)))
            val installation = opened.getAsJsonObject("installation")
            assertEquals(digest, installation.get("manifestDigest").asString)
            assertEquals(false, installation.get("available").asBoolean)
            val context =
                request(
                    input,
                    output,
                    3,
                    "sarga/actions/context",
                    JsonObject().apply {
                        add("workspace", workspace)
                        add("subject", JsonObject().apply { addProperty("resource", workspace.get("root").asString) })
                    },
                ).asJsonObject
            val gallery =
                context.getAsJsonArray("actions").map { it.asJsonObject }.single {
                    it.get("id").asString ==
                        "storyboard.gallery"
                }
            val candidate = gallery.getAsJsonArray("candidates").single().asJsonObject
            assertEquals(workspace, candidate.getAsJsonObject("workflow").getAsJsonObject("presentationWorkspace"))
            assertTrue(Files.notExists(boards.resolve(".gradle")))
        }
    }

    @Test
    fun `packaged IntelliJ server opens distinct Kotlin and Java project settings`() {
        val kotlin = project("ring", "kotlin")
        val java = project("ring-studio", "java")
        withPackagedServer { input, output ->
            for ((index, selection) in listOf(kotlin to "KOTLIN", java to "JAVA").withIndex()) {
                val (project, dialect) = selection
                val id = index + 2
                val params = JsonObject().apply { addProperty("root", project.toUri().toString()) }
                val snapshot = request(input, output, id, "sarga/project/open", params).asJsonObject
                assertEquals(dialect, snapshot.get("dialect").asString)
                val opened = Path.of(URI.create(snapshot.getAsJsonObject("workspace").get("root").asString))
                assertEquals(project.toRealPath(), opened)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_INTELLIJ_COURSE_PROJECT", matches = ".+")
    @EnabledOnOs(OS.MAC, architectures = ["aarch64"])
    fun packagedIntellijServerDiscoversTheExactDesktopBuildAction() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_INTELLIJ_COURSE_PROJECT"))).toRealPath()
        withPackagedServer(PACKAGED_NATIVE_TIMEOUT_SECONDS) { input, output ->
            val target = importedTarget(input, output, root, "course")
            val destinations =
                request(input, output, 4, "sarga/run/destinationOptions", JsonObject().apply { add("target", target) })
                    .asJsonArray
            val desktop =
                checkNotNull(
                    destinations.map { it.asJsonObject }.singleOrNull { it.get("id").asString == "desktop-packaged" },
                ) { "The installed SDK offered these destinations: $destinations" }
            val available = request(input, output, 5, "sarga/build/actions", target).asJsonArray
            val selection =
                JsonObject().apply {
                    add("target", target)
                    addProperty("destinationId", desktop.get("id").asString)
                }
            val bound = request(input, output, 6, "sarga/build/destinationActions", selection).asJsonArray
            val exactBuild = bound.map { it.asJsonObject }.single { it.get("id").asString == "unreal-package-course" }
            val unbound =
                available.map { it.asJsonObject }.single { it.get("id").asString == exactBuild.get("id").asString }
            assertEquals(unbound.get("platform"), exactBuild.get("platform"))
            assertTrue(unbound.get("selectionFingerprint") != exactBuild.get("selectionFingerprint"))
            assertTrue(desktop.getAsJsonArray("launchFormats").any { it.asString == "sarga.artifact.uri" })
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    fun packagedIntellijServerDiscoversStartersFromThePinnedSdk() {
        val root = project("ring-workshop", "kotlin")
        val location = root.toUri().toString()
        val sdk = Path.of(checkNotNull(System.getenv("SARGA_SDK_EXECUTABLE"))).toRealPath()
        withPackagedServer(PACKAGED_NATIVE_TIMEOUT_SECONDS) { input, output ->
            val opened =
                request(input, output, 2, "sarga/project/open", JsonObject().apply { addProperty("root", location) })
                    .asJsonObject
            val selection =
                JsonObject().apply {
                    add("workspace", opened.getAsJsonObject("workspace"))
                    addProperty("parent", location)
                    addProperty("kind", "project")
                    addProperty("dialect", "KOTLIN")
                    addProperty("sdk", sdk.toString())
                }
            val choices = request(input, output, 3, "sarga/project/starters", selection).asJsonArray
            assertTrue(
                choices.any {
                    it.asJsonObject
                        .get("toolchainId")
                        ?.asString
                        ?.isNotBlank() == true
                },
                "The installed archive must discover a toolchain-backed starter from the exact selected SDK",
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SARGA_SDK_EXECUTABLE", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_DISTANCE_PROJECT", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "SARGA_LSP_RETAINED_DISTANCE_MATRIX", matches = ".+")
    fun packagedIntellijServerReopensReviewedNativeTestEvidence() {
        val root = Path.of(checkNotNull(System.getenv("SARGA_LSP_DISTANCE_PROJECT"))).toRealPath()
        val matrixId = checkNotNull(System.getenv("SARGA_LSP_RETAINED_DISTANCE_MATRIX"))
        withPackagedServer(PACKAGED_NATIVE_TIMEOUT_SECONDS) { input, output ->
            val target = importedTarget(input, output, root, "smoke")

            fun saved(
                id: Int,
                format: String,
                receiptId: String? = null,
            ): JsonObject {
                val query =
                    JsonObject().apply {
                        add("target", target)
                        addProperty("format", format)
                    }
                val page = request(input, output, id, "sarga/artefacts/list", query).asJsonObject
                return page
                    .getAsJsonArray("items")
                    .map { it.asJsonObject }
                    .first {
                        it.getAsJsonObject("metadata").get("availability").asString == "current" &&
                            (receiptId == null || it.getAsJsonObject("ref").get("receiptId").asString == receiptId)
                    }
                    .getAsJsonObject("ref")
            }

            val build = saved(4, "jvm-class-archive")
            val selection =
                JsonObject().apply {
                    add("target", target)
                    add("build", build)
                }
            val cases = request(input, output, 5, "sarga/tests/discoverBuild", selection).asJsonArray
            assertEquals(
                setOf("correct-distance", "incorrect-distance"),
                cases.map { it.asJsonObject.get("id").asString }.toSet(),
            )
            val archive = saved(6, "sarga-test-matrix", matrixId)
            val retained =
                request(input, output, 7, "sarga/tests/retained", archive)
                    .asJsonArray.map { it.asJsonObject }
                    .single { it.getAsJsonObject("test").get("id").asString == "incorrect-distance" }
            assertEquals("failed", retained.get("status").asString)
            val native = retained.getAsJsonObject("native")
            assertEquals(archive.get("receiptId"), native.getAsJsonObject("matrixReceipt").get("receiptId"))
            assertTrue(native.getAsJsonArray("assertions").any { !it.asJsonObject.get("passed").asBoolean })
        }
    }

    private fun importedTarget(
        input: BufferedInputStream,
        output: OutputStream,
        root: Path,
        name: String,
    ): JsonObject {
        val selected = JsonObject().apply { addProperty("root", root.toUri().toString()) }
        val opened = request(input, output, 2, "sarga/project/open", selected).asJsonObject
        val grant =
            JsonObject().apply {
                add("workspace", opened.getAsJsonObject("workspace"))
                addProperty("action", "gradle.import")
                addProperty("trusted", true)
                addProperty("selectionFingerprint", "")
                addProperty("confirmation", "Review Gradle import for $name")
            }
        val refresh = JsonObject().apply { add("input", grant) }
        val imported = request(input, output, 3, "sarga/project/refresh", refresh).asJsonObject
        return imported
            .getAsJsonArray("targets")
            .map { it.asJsonObject.getAsJsonObject("ref") }
            .single { it.get("target").asString == name }
    }

    private fun withPackagedServer(
        timeout: Long = 30,
        run: (BufferedInputStream, OutputStream) -> Unit,
    ) {
        val distribution = Path.of(checkNotNull(System.getProperty("sarga.intellij.zip")))
        val libraries = Files.createDirectory(temp.resolve("lib"))
        ZipFile(distribution.toFile()).use { archive ->
            val names =
                archive.entries().asSequence().filter {
                    it.name.contains("/servers/language-server/lib/") &&
                        !it.isDirectory
                }
            for (file in names) {
                val destination = libraries.resolve(file.name.substringAfterLast('/'))
                archive.getInputStream(file).use { Files.copy(it, destination) }
            }
            assertTrue(
                archive.entries().asSequence().any {
                    it.name.endsWith(
                        "/debug-protocol/lib/adapter.debug-protocol.jar",
                    )
                },
            )
        }
        assertTrue(Files.isRegularFile(libraries.resolve("adapter.language-server.jar")))
        val javaExecutable =
            Path.of(
                System.getProperty("java.home"),
                "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java",
            )
        val process =
            ProcessBuilder(
                javaExecutable.toString(),
                "-Djava.awt.headless=true",
                "-cp",
                libraries.resolve("*").toString(),
                "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain",
            ).redirectError(temp.resolve("server.log").toFile())
                .start()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result =
                executor.submit<Unit> {
                    val input = process.inputStream.buffered()
                    val output = process.outputStream
                    send(output, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""")
                    assertTrue(response(input, 1).getAsJsonObject("result").has("capabilities"))
                    send(output, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                    run(input, output)
                    send(output, """{"jsonrpc":"2.0","id":100,"method":"shutdown"}""")
                    response(input, 100)
                    send(output, """{"jsonrpc":"2.0","method":"exit"}""")
                }
            result.get(timeout, TimeUnit.SECONDS)
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Language server did not exit")
            assertEquals(0, process.exitValue(), Files.readString(temp.resolve("server.log")))
        } finally {
            if (process.isAlive) process.destroyForcibly()
            executor.shutdownNow()
        }
    }

    private fun request(
        input: BufferedInputStream,
        output: OutputStream,
        id: Int,
        method: String,
        params: JsonObject,
    ): JsonElement {
        val message =
            JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
            }
        send(output, message.toString())
        val reply = response(input, id)
        val result = checkNotNull(reply.getAsJsonObject("result")) { reply.toString() }
        return checkNotNull(result.get("value")) { result.toString() }
    }

    private fun project(
        name: String,
        dialect: String,
    ): Path {
        val folder = Files.createDirectory(temp.resolve(name))
        Files.writeString(folder.resolve("settings.gradle.kts"), "rootProject.name = \"$name\"\n")
        Files.writeString(folder.resolve("gradle.properties"), "sarga.dialect=$dialect\n")
        return folder
    }

    private fun send(
        output: OutputStream,
        message: String,
    ) {
        val payload = message.toByteArray(Charsets.UTF_8)
        output.write("Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.write(payload)
        output.flush()
    }

    private fun response(
        input: BufferedInputStream,
        id: Int,
    ): JsonObject {
        while (true) {
            var length: Int? = null
            var header = line(input)
            while (header.isNotEmpty()) {
                if (header.startsWith("Content-Length:", ignoreCase = true)) {
                    length =
                        header.substringAfter(':').trim().toInt()
                }
                header = line(input)
            }
            val message =
                JsonParser
                    .parseString(
                        String(input.readNBytes(checkNotNull(length)), Charsets.UTF_8),
                    ).asJsonObject
            if (message.get("id")?.asInt == id) return message
        }
    }

    private fun line(input: InputStream): String =
        buildString {
            var next = input.read()
            while (next >= 0 && next != '\n'.code) {
                if (next != '\r'.code) append(next.toChar())
                next = input.read()
            }
            check(next >= 0) { "The packaged language server closed its transport." }
        }
}
