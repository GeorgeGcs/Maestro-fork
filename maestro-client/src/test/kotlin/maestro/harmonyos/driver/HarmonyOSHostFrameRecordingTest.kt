package maestro.harmonyos.driver

import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

class HarmonyOSHostFrameRecordingTest {
    @TempDir lateinit var temp: Path

    @Test
    fun `recording reaches the encoder with previously staged frames after being capped`() {
        // A missing encoder makes reaching the encode stage observable without provisioning FFmpeg.
        val encoder = temp.resolve("missing-ffmpeg")
        val recording = HarmonyOSHostFrameRecording(Buffer(), encoder, Duration.ofMillis(750),
            1024 * 1024, Duration.ofSeconds(3), deduplicateFrames = false)
        val header = ByteBuffer.allocate(24).putInt(16, 2).putInt(20, 2).array()
        recording.offer(HarmonyOSScreenFrame(header))
        Thread.sleep(800)
        assertFalse(recording.wantsFrame())
        val error = assertThrows(IOException::class.java) { recording.close() }
        assertTrue(error.message.orEmpty().contains(encoder.fileName.toString()), error.message)
    }

    @Test
    fun `concat resolves frames inside a recording directory containing spaces and a hash`() {
        val directory = Files.createDirectory(temp.resolve("recording #1"))
        val ffmpeg = temp.resolve("encoder tools").resolve("ffmpeg")
        val manifest = directory.resolve("frames.ffconcat")
        val output = directory.resolve("recording.mp4")
        val process = hostFrameEncoder(ffmpeg, manifest, output, 32, 32)
        val args = process.command()
        assertEquals(directory, process.directory().toPath())
        assertEquals(ffmpeg.toString(), args.first())
        assertEquals("frames.ffconcat", args[args.indexOf("-i") + 1])
        assertEquals("recording.mp4", args.last())
        assertThrows(IllegalArgumentException::class.java) {
            hostFrameEncoder(ffmpeg, manifest, temp.resolve("recording.mp4"), 32, 32)
        }
    }
}
