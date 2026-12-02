package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem

class MediaPlaybackTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `seeks in a verified PCM preview and detects a changed file`() {
        val file = root.resolve("animatic-cue.wav")
        writeWave(file, 8000)
        val ref = receipt(file)
        val preview = success(SavedMedia().preview(ref))
        assertEquals(ref, preview.preview)
        assertEquals(Duration.ofSeconds(1), preview.duration)
        val playback = MediaPlayback()
        val positioned = success(playback.seek(preview, Duration.ofMillis(250)))
        assertEquals(Duration.ofMillis(250), positioned.position)
        assertEquals("media.seek-range",
            (playback.seek(preview, Duration.ofMillis(1001)) as Result.Failure).diagnostics.single().code)

        writeWave(file, 4000)
        assertEquals("media.changed", (SavedMedia().preview(ref) as Result.Failure).diagnostics.single().code)
        val shortened = success(SavedMedia().preview(receipt(file)))
        assertNotEquals(preview.source.identity, shortened.source.identity)
        val comparison = success(playback.align(positioned, shortened))
        assertEquals("PT1S → PT0.5S", comparison.differences["duration"])
        assertTrue(comparison.diagnostics.any { it.code == "media.comparison-alignment" })
    }

    private fun receipt(file: Path): ArtefactRef {
        val target = TargetRef(WorkspaceRef("review", root.toUri(), 1), ":", "visuals",
            "sarga", "graph", SourceDialect.KOTLIN)
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
        return ArtefactRef(file.toUri(), "wav", hash, target, null, null)
    }

    private fun writeWave(file: Path, frames: Int) {
        val format = AudioFormat(8000f, 16, 1, true, false)
        val tone = ByteArray(frames * 2)
        repeat(frames) { frame ->
            val sample = if (frame % 20 < 10) 4096 else -4096
            tone[frame * 2] = sample.toByte()
            tone[frame * 2 + 1] = (sample shr 8).toByte()
        }
        AudioInputStream(ByteArrayInputStream(tone), format, frames.toLong()).use {
            assertTrue(AudioSystem.write(it, AudioFileFormat.Type.WAVE, file.toFile()) > 44)
        }
    }

    private fun <T> success(result: Result<T>): T = when (result) {
        is Result.Success -> result.value
        is Result.Failure -> error(result.diagnostics.joinToString { it.message })
    }
}
