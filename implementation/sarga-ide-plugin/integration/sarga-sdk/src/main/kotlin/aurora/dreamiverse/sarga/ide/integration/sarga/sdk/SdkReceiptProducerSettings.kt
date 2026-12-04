package aurora.dreamiverse.sarga.ide.integration.sarga.sdk

import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Points the SDK at an explicitly enrolled producer and its existing Gradle configuration. */
internal data class SdkReceiptProducerSettings(
    val session: String,
    val registry: Path,
) {
    companion object {
        fun enabled(): Boolean = setting(CONFIGURATION) != null && setting(REGISTRY) != null

        fun configured(
            root: Path,
            target: String,
        ): SdkReceiptProducerSettings? {
            val configuration = checkNotNull(setting(CONFIGURATION))
            val registry = checkNotNull(setting(REGISTRY))
            val producer = read(root.resolve(configuration))
            val outputs =
                if (URI(sdkIdeText(producer, "workspaceUri")) == root.toUri()) {
                    producer.items("outputs").filter { sdkIdeText(it, "targetId") == target }
                } else {
                    emptyList()
                }
            if (outputs.isEmpty()) return null
            val manifest = root.resolve(registry).normalize()
            val enrolled = read(manifest)
            require(URI(sdkIdeText(enrolled, "workspaceUri")) == root.toUri()) {
                "The configured receipt producer registry belongs to another workspace."
            }
            val id = sdkIdeText(producer, "producerId")
            val revision = sdkIdeText(producer, "producerRevision")
            val enrollment =
                requireNotNull(
                    enrolled.items("producers").find { entry ->
                        sdkIdeText(entry, "producerId") == id && sdkIdeText(entry, "producerRevision") == revision
                    },
                ) { "The configured Gradle producer is absent from the SDK registry." }
            require(
                enrollment.items("outputs").toSet().containsAll(outputs),
            ) { "The configured Gradle output is absent from the SDK registry." }
            val session = sdkIdeText(producer, "session")
            require(sessionName.matches(session) && !session.endsWith('.')) {
                "The configured receipt producer session name is invalid."
            }
            return SdkReceiptProducerSettings(session, manifest)
        }

        private fun read(path: Path): com.fasterxml.jackson.databind.JsonNode {
            val file = path.toAbsolutePath().normalize()
            require(Files.isRegularFile(file, NOFOLLOW_LINKS) && file.toRealPath() == file) {
                "Select a regular SDK receipt producer configuration."
            }
            val bytes = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(MAX_CONFIGURATION_BYTES + 1) }
            require(
                bytes.size <= MAX_CONFIGURATION_BYTES,
            ) { "The SDK receipt producer configuration exceeds its size limit." }
            val config = sdkIdeJson.readTree(bytes)
            val version = config.required("schemaVersion")
            require(
                version.isInt && version.intValue() == 1,
            ) { "Unsupported SDK receipt producer configuration schema." }
            return config
        }

        private fun setting(key: String): String? = System.getenv(key)?.takeIf(String::isNotBlank)

        private val sessionName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,47}")
        private const val CONFIGURATION = "SARGA_IDE_RECEIPT_CONFIGURATION"
        private const val REGISTRY = "SARGA_IDE_RECEIPT_REGISTRY"
        private const val MAX_CONFIGURATION_BYTES = 256 * 1024
    }
}
