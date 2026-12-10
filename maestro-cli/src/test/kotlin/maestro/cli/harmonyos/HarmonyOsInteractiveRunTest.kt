package maestro.cli.harmonyos

import maestro.cli.CliError
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsInteractiveRunTest {
    @TempDir lateinit var output: Path

    @Test
    fun `oversized preview leaves the next frame eligible`() {
        val run = HarmonyOsInteractiveRun(output, "attempt")
        Files.createFile(output.resolve("attempt.preview"))
        run.preview(ByteArray(4 * 1024 * 1024 + 1))

        assertTrue(run.wantsPreview())
        assertFalse(Files.exists(output.resolve("attempt.png")))
        val frame = byteArrayOf(1, 2, 3)
        run.preview(frame)
        assertArrayEquals(frame, Files.readAllBytes(output.resolve("attempt.png")))
    }

    @Test
    fun `an existing interactive marker keeps its original owner`() {
        val marker = output.resolve("attempt.interactive")
        Files.writeString(marker, "first attempt")
        val error = assertThrows(CliError::class.java) { HarmonyOsInteractiveRun(output, "attempt") }
        assertTrue(error.message.contains("fresh output directory"))
        assertEquals("first attempt", Files.readString(marker))
    }
}
