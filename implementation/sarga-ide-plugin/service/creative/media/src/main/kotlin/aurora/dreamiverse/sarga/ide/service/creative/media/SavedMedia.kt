package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.CapabilitySet
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.MediaView
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.UnsupportedAudioFileException
import kotlin.math.roundToLong

/** Validates retained media receipts and reports the controls the saved format can support. */
internal class SavedMedia {
    fun preview(source: ArtefactRef): Result<MediaView> = try {
        inspect(source)
    } catch (failure: IOException) {
        mediaFailure("media.read", failure.message ?: "The saved media file could not be read.")
    } catch (failure: IllegalArgumentException) {
        mediaFailure("media.location", failure.message ?: "The saved media location is invalid.")
    }

    fun present(
        view: MediaView,
        time: Duration?,
        playback: MediaPlayback,
    ): Result<MediaView> {
        val preview = view.preview ?: return Result.success(view)
        return when (val local = preview(preview)) {
            is Result.Failure -> {
                local
            }

            is Result.Success -> {
                val file = local.value
                val media =
                    view.copy(
                        resource = file.resource,
                        kind = file.kind,
                        capabilities =
                            view.capabilities.copy(
                                available = view.capabilities.available + file.capabilities.available,
                            ),
                        duration = file.duration,
                        position = file.position,
                        metadata = file.metadata + view.metadata,
                        preview = file.preview,
                        diagnostics = view.diagnostics + file.diagnostics,
                    )
                if (time == null || time == media.position) {
                    Result.success(media)
                } else {
                    playback.seek(media, time)
                }
            }
        }
    }

    private fun inspect(source: ArtefactRef): Result<MediaView> {
        val workspace = requireNotNull(source.target).workspace.root
        require(workspace.scheme == "file" && source.uri.scheme == "file") {
            "Select a saved media file in a local workspace."
        }
        val root = Path.of(workspace).toRealPath()
        val file = Path.of(source.uri).toRealPath()
        if (!file.startsWith(root) || !Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            return mediaFailure("media.location", "Select a saved media file inside the workspace.")
        }
        if (digest(file) !=
            source.identity
        ) {
            return mediaFailure("media.changed", "The saved media differs from the selected receipt.")
        }
        val format = source.format.lowercase()
        val descriptor = describe(file, format)
        if (digest(file) !=
            source.identity
        ) {
            return mediaFailure("media.changed", "The saved media changed during preview inspection.")
        }
        val issue =
            if (descriptor == null) {
                mediaDiagnostic(
                    "media.preview-unavailable",
                    "No verified local preview is available for $format.",
                    "info",
                )
            } else {
                null
            }
        val issues = listOfNotNull(issue)
        val capabilities =
            CapabilitySet(
                descriptor?.controls.orEmpty(),
                issue?.let { mapOf("preview" to it) }.orEmpty(),
                source.identity,
            )
        val metadata = mapOf("origin" to "saved-file", "format" to format) + descriptor?.metadata.orEmpty()
        return Result.success(
            MediaView(
                source,
                descriptor?.let { source.uri },
                descriptor?.kind ?: format,
                capabilities,
                descriptor?.duration,
                null,
                emptyList(),
                issues,
                descriptor?.duration?.let { Duration.ZERO },
                metadata = metadata,
                preview = descriptor?.let { source },
            ),
        )
    }

    private fun describe(
        file: Path,
        format: String,
    ): Descriptor? =
        when (format) {
            "sarga-unreal-frame" -> image(file, "png")
            "png", "jpg", "jpeg", "gif" -> image(file, format)
            "wav", "aiff", "aif" -> audio(file, format)
            "mp4", "webm", "glb" -> hosted(file, format)
            else -> null
        }

    private fun image(file: Path, format: String): Descriptor? = Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
        MemoryCacheImageInputStream(input).use imageStream@{ stream ->
            val imageFormat = if (format == "jpg") "jpeg" else format
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull {
                it.formatName.equals(imageFormat, ignoreCase = true)
            } ?: return@imageStream null
            try {
                reader.setInput(stream, true, true)
                val width = reader.getWidth(0)
                val height = reader.getHeight(0)
                if (width <= 0 || height <= 0 || width.toLong() * height > 40_000_000L) null
                else Descriptor("image", setOf("zoom"), metadata = mapOf("width" to width.toString(), "height" to height.toString()))
            } catch (_: IOException) {
                null
            } finally {
                reader.dispose()
            }
        }
    }

    private fun audio(file: Path, format: String): Descriptor? {
        val sound = try {
            AudioSystem.getAudioFileFormat(file.toFile())
        } catch (_: UnsupportedAudioFileException) {
            return null
        }
        val expected = if (format == "wav") AudioFileFormat.Type.WAVE else AudioFileFormat.Type.AIFF
        if (sound.type != expected ||
            sound.format.encoding !in setOf(AudioFormat.Encoding.PCM_SIGNED, AudioFormat.Encoding.PCM_UNSIGNED)) return null
        val rate = sound.format.frameRate.toDouble()
        val frames = sound.frameLength
        val duration = if (frames >= 0 && rate.isFinite() && rate > 0) {
            Duration.ofNanos((frames / rate * 1_000_000_000.0).roundToLong())
        } else null
        val controls = if (duration != null) setOf("play", "pause", "seek") else setOf("play", "pause")
        return Descriptor("audio", controls, duration, mapOf("channels" to sound.format.channels.toString()))
    }

    private fun hosted(file: Path, format: String): Descriptor? {
        val header = Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(12) }
        if (header.size < 12) return null
        return when {
            format == "mp4" && header.decodeToString(4, 8) == "ftyp" -> Descriptor("video", setOf("host-playback"))
            format == "webm" && ByteBuffer.wrap(header).int == 0x1a45dfa3 -> Descriptor("video", setOf("host-playback"))
            format == "glb" && header.decodeToString(0, 4) == "glTF" -> {
                val words = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                if (words.getInt(4) == 2 && Integer.toUnsignedLong(words.getInt(8)) == Files.size(file)) {
                    Descriptor("model", setOf("host-model-preview"))
                } else null
            }
            else -> null
        }
    }

    private fun digest(file: Path): String {
        val sha = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(file, NOFOLLOW_LINKS), sha).use { it.transferTo(OutputStream.nullOutputStream()) }
        return HexFormat.of().formatHex(sha.digest())
    }

    private data class Descriptor(
        val kind: String,
        val controls: Set<String>,
        val duration: Duration? = null,
        val metadata: Map<String, String> = emptyMap(),
    )
}
