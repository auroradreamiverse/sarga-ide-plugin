package aurora.dreamiverse.sarga.ide.service.creative.media

import aurora.dreamiverse.sarga.ide.contract.shared.contracts.ArtefactRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.Result
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.SourceDialect
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.TargetRef
import aurora.dreamiverse.sarga.ide.contract.shared.contracts.WorkspaceRef
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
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
    fun usesTheVerifiedAudioDurationForAProviderPreview() {
        val file = root.resolve("animatic-cue.wav")
        writeWave(file, 8000)
        val saved = SavedMedia()
        val ref = receipt(file)
        val audio = success(saved.preview(ref))
        val published =
            audio.copy(
                kind = "media",
                duration = null,
                position = null,
                capabilities = audio.capabilities.copy(available = setOf("native")),
                metadata = mapOf("origin" to "sdk", "operationId" to "animatic-review"),
            )
        val playback = MediaPlayback()
        assertEquals(
            published.copy(preview = null),
            success(saved.present(published.copy(preview = null), null, playback)),
        )
        val initial = success(saved.present(published, null, playback))
        assertEquals(initial, success(saved.present(published, Duration.ZERO, playback)))
        val positioned = success(saved.present(published, Duration.ofMillis(750), playback))
        assertEquals(Duration.ofMillis(750), positioned.position)
        assertEquals(setOf("native", "play", "pause", "seek"), positioned.capabilities.available)
        assertEquals("sdk", positioned.metadata["origin"])
        assertEquals("1", positioned.metadata["channels"])
        assertEquals("animatic-review", positioned.metadata["operationId"])
        writeWave(file, 4000)
        val stale = saved.present(published, null, playback) as Result.Failure
        assertEquals("media.changed", stale.diagnostics.single().code)
    }

    @Test
    fun distinguishesPlaybackCapabilityAndDurationFromItsSelectedPosition() {
        val file = root.resolve("arrival.wav")
        writeWave(file, 8000)
        val valid = success(SavedMedia().preview(receipt(file)))
        val playback = MediaPlayback()
        val unavailable =
            listOf(
                valid.copy(resource = null),
                valid.copy(duration = null),
                valid.copy(capabilities = valid.capabilities.copy(available = setOf("play"))),
            )
        for (unresolved in unavailable) {
            val result = playback.seek(unresolved, Duration.ZERO) as Result.Failure
            assertEquals("media.seek-unavailable", result.diagnostics.single().code)
        }
        val negative = playback.seek(valid, Duration.ofMillis(-1)) as Result.Failure
        assertEquals("media.seek-range", negative.diagnostics.single().code)
        assertEquals(Duration.ofSeconds(1), success(playback.seek(valid, Duration.ofSeconds(1))).position)
    }

    @Test
    fun comparesRecordedTimingAndSettings() {
        val file = root.resolve("animatic-cut.wav")
        writeWave(file, 8000)
        val before = success(SavedMedia().preview(receipt(file)))
        val playback = MediaPlayback()
        val unchanged = success(playback.align(before, before))
        assertTrue(unchanged.differences.isEmpty())
        assertEquals(listOf("media.comparison-scope"), unchanged.diagnostics.map { it.code })
        val otherKind = playback.align(before, before.copy(kind = "video")) as Result.Failure
        assertEquals("media.comparison-kind", otherKind.diagnostics.single().code)

        val variants =
            listOf(
                before.copy(frameRate = "24/1") to "frameRate",
                before.copy(variant = "beauty") to "variant",
                before.copy(profile = "review") to "profile",
                before.copy(settings = mapOf("gain" to "0.5")) to "settings.gain",
            )
        for ((updated, key) in variants) {
            val difference = success(playback.align(before, updated))
            assertTrue(difference.differences.getValue(key).startsWith("unreported → "))
            assertEquals("media.comparison-alignment", difference.diagnostics.last().code)
            assertTrue(success(playback.align(updated, before)).differences.getValue(key).endsWith(" → unreported"))
        }
        val metadata = success(playback.align(before, before.copy(metadata = before.metadata + ("cue" to "arrival"))))
        assertEquals("unreported → arrival", metadata.differences["metadata.cue"])
        assertNull(metadata.differences["settings.gain"])
        assertEquals(listOf("media.comparison-scope"), metadata.diagnostics.map { it.code })
    }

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
