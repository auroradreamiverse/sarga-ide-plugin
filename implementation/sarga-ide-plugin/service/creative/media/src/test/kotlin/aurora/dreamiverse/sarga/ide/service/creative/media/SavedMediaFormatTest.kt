package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.zip.CRC32
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

class SavedMediaFormatTest {
    @TempDir
    lateinit var root: Path

    @TempDir
    lateinit var outside: Path

    private val saved = SavedMedia()

    @Test
    fun readsPreviewDimensionsOnlyFromTheReceiptFormat() {
        val still = image(root.resolve("course-frame.png"), "png")
        val jpeg = image(root.resolve("harbour-review.jpg"), "jpg")
        val gif = image(root.resolve("animatic.gif"), "gif")
        for ((file, format) in listOf(still to "sarga-unreal-frame", jpeg to "jpg", gif to "gif")) {
            val receipt = reference(file, format)
            val preview = value(saved.preview(receipt))
            assertEquals("image", preview.kind)
            assertEquals(receipt, preview.preview)
            assertEquals(setOf("zoom"), preview.capabilities.available)
            assertEquals("64", preview.metadata["width"])
            assertEquals("48", preview.metadata["height"])
        }
        val mislabelled = value(saved.preview(reference(jpeg, "png")))
        assertNull(mislabelled.resource)
        assertEquals("media.preview-unavailable", mislabelled.diagnostics.single().code)
    }

    @Test
    fun declinesOversizedOrTruncatedPngPreviewsBeforeDecodingPixels() {
        val file = image(root.resolve("review.png"), "png")
        val buffer = ByteBuffer.wrap(Files.readAllBytes(file))
        buffer.putInt(16, 10_000)
        buffer.putInt(20, 10_000)
        val crc = CRC32().apply { update(buffer.array(), 12, 17) }
        buffer.putInt(29, crc.value.toInt())
        Files.write(file, buffer.array())
        assertNull(value(saved.preview(reference(file, "png"))).preview)

        Files.write(file, buffer.array().copyOf(14))
        val invalid = value(saved.preview(reference(file, "png")))
        assertNull(invalid.resource)
        assertEquals("media.preview-unavailable", invalid.diagnostics.single().code)
    }

    @Test
    fun readsTheExactAiffCueAndRejectsReceiptsWithWrongEncodings() {
        val cue = root.resolve("narration.aiff")
        val pcm = AudioFormat(8000f, 16, 2, true, true)
        AudioInputStream(ByteArrayInputStream(ByteArray(16_000)), pcm, 4000).use { audio ->
            assertTrue(AudioSystem.write(audio, AudioFileFormat.Type.AIFF, cue.toFile()) > 16_000)
        }
        val audible = value(saved.preview(reference(cue, "aiff")))
        assertEquals("audio", audible.kind)
        assertEquals("2", audible.metadata["channels"])
        assertEquals(Duration.ofMillis(500), audible.duration)
        assertEquals(setOf("play", "pause", "seek"), audible.capabilities.available)
        assertNull(value(saved.preview(reference(cue, "wav"))).preview)
        assertNull(value(saved.preview(reference(image(root.resolve("panel.png"), "png"), "aiff"))).preview)
    }

    @Test
    fun checksVersionAndLengthBeforeEnablingTheHostModelPreview() {
        val model = root.resolve("beacon.glb")
        val jsonChunk = """{"asset":{"version":"2.0"},"nodes":[{"name":"Beacon"}],"scenes":[{"nodes":[0]}],"scene":0}"""
        val padded = jsonChunk.padEnd((jsonChunk.length + 3) / 4 * 4).encodeToByteArray()
        val glb = ByteBuffer.allocate(20 + padded.size).order(ByteOrder.LITTLE_ENDIAN)
        glb.put("glTF".encodeToByteArray()).putInt(2).putInt(glb.capacity())
        glb.putInt(padded.size).putInt(0x4e4f534a).put(padded)
        Files.write(model, glb.array())
        val preview = value(saved.preview(reference(model, "glb")))
        assertEquals("model", preview.kind)
        assertEquals(setOf("host-model-preview"), preview.capabilities.available)

        glb.putInt(8, glb.capacity() - 4)
        Files.write(model, glb.array())
        assertNull(value(saved.preview(reference(model, "glb"))).resource)
        glb.putInt(4, 1).putInt(8, glb.capacity())
        Files.write(model, glb.array())
        assertNull(value(saved.preview(reference(model, "glb"))).resource)
        Files.write(model, glb.array().copyOf(8))
        assertNull(value(saved.preview(reference(model, "glb"))).resource)
    }

    @Test
    fun enablesHostPlaybackForTheRecordedMp4AndWebmContainers() {
        for (format in listOf("mp4", "webm")) {
            val savedVideo = root.resolve("timeline-calibration.$format")
            checkNotNull(javaClass.getResourceAsStream("/timeline-calibration.$format")).use { stream ->
                Files.copy(stream, savedVideo)
            }
            val preview = value(saved.preview(reference(savedVideo, format)))
            assertEquals("video", preview.kind)
            assertEquals(setOf("host-playback"), preview.capabilities.available)
            assertNull(preview.duration)
            val wrongFormat = if (format == "mp4") "webm" else "mp4"
            assertNull(value(saved.preview(reference(savedVideo, wrongFormat))).resource)
        }
    }

    @Test
    fun refusesRelocatedFilesAndReportsUnreadableReceipts() {
        val external = image(outside.resolve("another-review.png"), "png")
        val local = image(root.resolve("current-review.png"), "png")
        val reference = reference(local, "png")
        val link = Files.createSymbolicLink(root.resolve("wrong-project.png"), external)
        assertEquals("media.location", error(saved.preview(reference(link, "png"))))
        assertEquals("media.location", error(saved.preview(reference.copy(uri = root.toUri()))))
        assertEquals(
            "media.location",
            error(saved.preview(reference.copy(uri = URI.create("https://example.invalid/review.png")))),
        )
        val target = checkNotNull(reference.target)
        val externalWorkspace = target.workspace.copy(root = URI.create("https://example.invalid/project"))
        assertEquals(
            "media.location",
            error(saved.preview(reference.copy(target = target.copy(workspace = externalWorkspace)))),
        )
        Files.delete(local)
        assertEquals("media.read", error(saved.preview(reference)))
    }

    private fun image(
        file: Path,
        format: String,
    ): Path {
        val still = BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB)
        assertTrue(ImageIO.write(still, format, file.toFile()))
        return file
    }

    private fun reference(
        file: Path,
        format: String,
    ): ArtefactRef {
        val workspace = WorkspaceRef("course-review", root.toUri(), 1)
        val target = TargetRef(workspace, ":", "visuals", "sarga", "reviewed", SourceDialect.KOTLIN)
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
        return ArtefactRef(file.toUri(), format, HexFormat.of().formatHex(digest), target, null, null)
    }

    private fun error(result: Result<*>): String =
        assertInstanceOf(Result.Failure::class.java, result).diagnostics.single().code

    private fun <T> value(result: Result<T>): T =
        when (result) {
            is Result.Success -> result.value
            is Result.Failure -> error(result.diagnostics.joinToString { it.message })
        }
}
