package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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

class IntellijAdapterIntegrationTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `packaged IntelliJ server opens distinct Kotlin and Java project settings`() {
        val distribution = Path.of(checkNotNull(System.getProperty("sarga.intellij.zip")))
        val libraries = Files.createDirectory(temp.resolve("lib"))
        ZipFile(distribution.toFile()).use { archive ->
            val names = archive.entries().asSequence().filter { it.name.contains("/servers/language-server/lib/") && !it.isDirectory }
            for (file in names) {
                val destination = libraries.resolve(file.name.substringAfterLast('/'))
                archive.getInputStream(file).use { Files.copy(it, destination) }
            }
            assertTrue(archive.entries().asSequence().any { it.name.endsWith("/debug-protocol/lib/adapter.debug-protocol.jar") })
        }
        assertTrue(Files.isRegularFile(libraries.resolve("adapter.language-server.jar")))
        val kotlin = project("ring", "kotlin")
        val java = project("ring-studio", "java")
        val javaExecutable = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val process = ProcessBuilder(javaExecutable.toString(), "-cp", libraries.resolve("*").toString(),
            "aurora.dreamiverse.sarga.ide.adapter.languageserver.LanguageServerMain")
            .redirectError(temp.resolve("server.log").toFile()).start()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Unit> {
                val input = process.inputStream.buffered()
                val output = process.outputStream
                send(output, """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""")
                assertTrue(response(input, 1).getAsJsonObject("result").has("capabilities"))
                send(output, """{"jsonrpc":"2.0","method":"initialized","params":{}}""")
                for ((index, selection) in listOf(kotlin to "KOTLIN", java to "JAVA").withIndex()) {
                    val (project, dialect) = selection
                    val id = index + 2
                    send(output, """{"jsonrpc":"2.0","id":$id,"method":"sarga/project/open","params":{"root":"${project.toUri()}"}}""")
                    val snapshot = response(input, id).getAsJsonObject("result").getAsJsonObject("value")
                    assertEquals(dialect, snapshot.get("dialect").asString)
                    assertEquals(project.toUri(), URI.create(snapshot.getAsJsonObject("workspace").get("root").asString))
                }
                send(output, """{"jsonrpc":"2.0","id":4,"method":"shutdown"}""")
                response(input, 4)
                send(output, """{"jsonrpc":"2.0","method":"exit"}""")
            }
            result.get(30, TimeUnit.SECONDS)
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Language server did not exit")
            assertEquals(0, process.exitValue(), Files.readString(temp.resolve("server.log")))
        } finally {
            if (process.isAlive) process.destroyForcibly()
            executor.shutdownNow()
        }
    }

    private fun project(name: String, dialect: String): Path {
        val folder = Files.createDirectory(temp.resolve(name))
        Files.writeString(folder.resolve("settings.gradle.kts"), "rootProject.name = \"$name\"\n")
        Files.writeString(folder.resolve("gradle.properties"), "sarga.dialect=$dialect\n")
        return folder
    }

    private fun send(output: OutputStream, message: String) {
        val payload = message.toByteArray(Charsets.UTF_8)
        output.write("Content-Length: ${payload.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.write(payload)
        output.flush()
    }

    private fun response(input: BufferedInputStream, id: Int): JsonObject {
        while (true) {
            var length: Int? = null
            var header = line(input)
            while (header.isNotEmpty()) {
                if (header.startsWith("Content-Length:", ignoreCase = true)) length = header.substringAfter(':').trim().toInt()
                header = line(input)
            }
            val message = JsonParser.parseString(String(input.readNBytes(checkNotNull(length)), Charsets.UTF_8)).asJsonObject
            if (message.get("id")?.asInt == id) return message
        }
    }

    private fun line(input: InputStream): String = buildString {
        var next = input.read()
        while (next >= 0 && next != '\n'.code) {
            if (next != '\r'.code) append(next.toChar())
            next = input.read()
        }
        check(next >= 0) { "The packaged language server closed its transport." }
    }
}
