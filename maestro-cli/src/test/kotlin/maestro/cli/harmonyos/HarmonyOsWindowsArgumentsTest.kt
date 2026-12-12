package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class HarmonyOsWindowsArgumentsTest {
    private val launch = arrayOf("java.exe", "-cp", "C:\\Program Files\\cli\\lib\\*", "maestro.cli.AppKt")

    @Test fun `recovers lost UTF16 units for paths and parameter values without touching real question marks`() {
        val input = arrayOf("--platform", "harmonyos", "test", "-e", "TEXT=?? ?x?", "--", "suite ??\\??.yaml")
        val expected = arrayOf("--platform", "harmonyos", "test", "-e", "TEXT=🥇 ?x?", "--", "suite 目录\\🚦.yaml")
        assertThat(HarmonyOsWindowsArguments.restoreMatchingTail(input, launch + expected))
            .asList().containsExactlyElementsIn(expected.asList()).inOrder()
    }

    @Test fun `rejects a different main class or shifted argument boundaries`() {
        val input = arrayOf("harmonyos-flow-inputs", "--", "suite ??")
        val expected = arrayOf("harmonyos-flow-inputs", "--", "suite 目录")
        for (wide in listOf(
            arrayOf("java.exe", "OtherMain") + expected,
            launch + arrayOf("harmonyos-flow-inputs", "--", "suite", "目录"),
            launch + arrayOf("@options.txt"),
            emptyArray(),
        )) {
            assertThat(HarmonyOsWindowsArguments.restoreMatchingTail(input, wide)).isSameInstanceAs(input)
        }
    }

    @Test fun `rejects changes to plain characters and unequal lengths even with another recoverable argument`() {
        val input = arrayOf("check-syntax", "??", "file?.yaml")
        for (candidate in listOf("filE名.yaml", "file-.yaml", "file目录.yaml", "file.yaml")) {
            val wide = launch + arrayOf("check-syntax", "目录", candidate)
            assertThat(HarmonyOsWindowsArguments.restoreMatchingTail(input, wide)).isSameInstanceAs(input)
        }
    }
}
