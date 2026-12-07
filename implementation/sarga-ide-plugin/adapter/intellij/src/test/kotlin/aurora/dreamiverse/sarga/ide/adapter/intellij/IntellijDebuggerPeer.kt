package aurora.dreamiverse.sarga.ide.adapter.intellij

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.BufferedInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import kotlin.system.exitProcess

/**
 * Runs on the other end of the editor's actual DAP connection. A controlled peer makes thread events,
 * rejected requests and shutdown deterministic without starting a project, game or native editor.
 */
internal object IntellijDebuggerPeer {
    @JvmStatic
    fun main(args: Array<String>) {
        Peer(Path.of(args[0]), args[1], args[2]).listen()
    }

    private class Peer(
        private val transcript: Path,
        private val source: String,
        private val scenario: String,
    ) {
        private val input = BufferedInputStream(System.`in`)
        private var sequence = 1

        fun listen() {
            while (true) {
                val request = receive() ?: return
                Files.writeString(transcript, "$request\n", CREATE, APPEND)
                val command = request.get("command").asString
                val arguments = request.getAsJsonObject("arguments") ?: JsonObject()
                if (!reply(request, command, arguments)) return
            }
        }

        private fun reply(
            request: JsonObject,
            command: String,
            arguments: JsonObject,
        ): Boolean {
            when (command) {
                "initialize" -> {
                    if (scenario == "reject-initialize") {
                        respond(request, success = false, message = "The adapter does not support this protocol.")
                    } else {
                        respond(request, """{"supportsConfigurationDoneRequest":true}""")
                    }
                }

                "attach", "launch" -> {
                    if (scenario == "reject") {
                        respond(request, success = false, message = "The reviewed runtime is unavailable.")
                        return true
                    }
                    respond(request)
                    event("initialized")
                    event("capabilities", """{"capabilities":{}}""")
                }

                "configurationDone" -> {
                    if (scenario == "reject-configuration") {
                        respond(request, success = false, message = "The runtime configuration changed.")
                        return true
                    }
                    respond(request)
                    event("output", """{"category":"stdout","output":"Debugger configured.\n"}""")
                    System.err.println("Debugger peer stderr.")
                    when (scenario) {
                        "exit" -> {
                            exitProcess(17)
                        }

                        "clean-exit" -> {
                            return false
                        }

                        "terminated" -> {
                            event("terminated", "{}")
                        }

                        "stderr-event" -> {
                            event(
                                "output",
                                """{"category":"stderr","output":"Native breakpoint condition failed.\n"}""",
                            )
                        }

                        "stopped-empty" -> {
                            event("stopped", """{"reason":"entry","threadId":7}""")
                        }
                    }
                }

                "setBreakpoints" -> {
                    val requested = arguments.getAsJsonArray("breakpoints")
                    if (scenario == "reject-breakpoint" && requested.any { it.asJsonObject.has("condition") }) {
                        respond(request, success = false, message = "Breakpoint condition cannot be evaluated.")
                        return true
                    }
                    if (scenario == "unreported-breakpoint" && requested.any { it.asJsonObject.has("condition") }) {
                        respond(request, """{"breakpoints":[]}""")
                        return true
                    }
                    val result =
                        requested.map { entry ->
                            val line = entry.asJsonObject.get("line").asInt
                            if (line == 2) {
                                """{"verified":true,"id":18,"line":2}"""
                            } else {
                                """{"verified":false,"id":19,"message":"No executable statement","line":$line}"""
                            }
                        }
                    respond(request, result.joinToString(",", """{"breakpoints":[""", "]}"))
                }

                "threads" -> {
                    val threads =
                        if (scenario ==
                            "empty" || scenario == "stopped-empty"
                        ) {
                            "[]"
                        } else {
                            """[{"id":2,"name":"Worker"},{"id":7,"name":"Runtime"}]"""
                        }
                    respond(request, """{"threads":$threads}""")
                }

                "stackTrace" -> {
                    if (scenario == "empty-stack") {
                        respond(request, """{"stackFrames":[],"totalFrames":0}""")
                        return true
                    }
                    if (scenario == "reject-stack") {
                        respond(request, success = false, message = "The stopped frame expired.")
                        return true
                    }
                    val thread = arguments.get("threadId").asInt
                    val frame =
                        JsonObject().apply {
                            addProperty("id", thread * 10)
                            addProperty("name", "renderStep")
                            addProperty("line", 2)
                            addProperty("column", 1)
                            if (scenario != "source-unavailable") {
                                val path = if (scenario == "source-moved") "file:///missing/Blueprint.sarga" else source
                                add("source", JsonObject().apply { addProperty("path", path) })
                            }
                        }
                    respond(request, """{"stackFrames":[$frame],"totalFrames":1}""")
                }

                "pause", "next", "stepIn", "stepOut" -> {
                    if (scenario == "reject-control" && command == "pause") {
                        respond(
                            request,
                            success = false,
                            message = "This runtime cannot pause at the current checkpoint.",
                        )
                        return true
                    }
                    if (scenario == "reject-step" && command != "pause") {
                        respond(request, success = false, message = "The current checkpoint cannot step.")
                        return true
                    }
                    respond(request)
                    val id =
                        when {
                            scenario == "fallback" && command == "pause" -> 99
                            command == "pause" -> 7
                            else -> arguments.get("threadId").asInt
                        }
                    event("stopped", """{"reason":"$command","threadId":$id,"allThreadsStopped":true}""")
                }

                "continue" -> {
                    respond(request, """{"allThreadsContinued":true}""")
                    val id = arguments.get("threadId").asInt
                    event("continued", """{"threadId":$id,"allThreadsContinued":true}""")
                }

                "disconnect" -> {
                    if (scenario == "reject-disconnect") {
                        respond(request, success = false, message = "The native role already finished.")
                        return true
                    }
                    respond(request)
                    if (scenario == "stubborn-disconnect") {
                        java.util.concurrent
                            .CountDownLatch(1)
                            .await()
                    }
                    return false
                }

                else -> {
                    respond(request, success = false, message = "Unexpected request $command")
                }
            }
            return true
        }

        private fun receive(): JsonObject? {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next == -1) return null
                header.append(next.toChar())
            }
            val size =
                header
                    .lineSequence()
                    .first { it.startsWith("Content-Length:", ignoreCase = true) }
                    .substringAfter(':')
                    .trim()
                    .toInt()
            val payload = input.readNBytes(size)
            check(payload.size == size) { "Incomplete DAP request." }
            return JsonParser.parseString(payload.decodeToString()).asJsonObject
        }

        private fun respond(
            request: JsonObject,
            body: String? = null,
            success: Boolean = true,
            message: String? = null,
        ) = send(
            JsonObject().apply {
                addProperty("seq", sequence++)
                addProperty("type", "response")
                add("request_seq", request.get("seq"))
                add("command", request.get("command"))
                addProperty("success", success)
                message?.let { addProperty("message", it) }
                body?.let { add("body", JsonParser.parseString(it)) }
            },
        )

        private fun event(
            name: String,
            body: String? = null,
        ) = send(
            JsonObject().apply {
                addProperty("seq", sequence++)
                addProperty("type", "event")
                addProperty("event", name)
                body?.let { add("body", JsonParser.parseString(it)) }
            },
        )

        private fun send(message: JsonObject) {
            val bytes = message.toString().encodeToByteArray()
            System.out.write("Content-Length: ${bytes.size}\r\n\r\n".encodeToByteArray())
            System.out.write(bytes)
            System.out.flush()
        }
    }
}
