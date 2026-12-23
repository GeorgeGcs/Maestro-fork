package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File

class HarmonyOsWindowsArgumentsTest {
    private val launch = arrayOf("java.exe", "-cp", "C:\\Program Files\\cli\\lib\\*", "maestro.cli.AppKt")
    private val check = arrayOf("--platform", "harmonyos", "harmonyos-check", "--format", "json", "--")

    private fun restore(args: Array<String>, original: Array<String>, encoded: Array<String> = args) =
        HarmonyOsWindowsArguments.restoreMatchingTail(args, launch + original, launch + encoded, command(encoded))

    private fun command(encoded: Array<String>) = (arrayOf(launch.last()) + encoded).joinToString(" ")

    @Test fun `recovers lost UTF16 units for paths and parameter values without touching real question marks`() {
        val input = arrayOf("--platform", "harmonyos", "test", "-e", "TEXT=?? ?x?", "--", "suite ??\\??.yaml")
        val expected = arrayOf("--platform", "harmonyos", "test", "-e", "TEXT=🥇 ?x?", "--", "suite 目录\\🚦.yaml")
        assertThat(restore(input, expected))
            .asList().containsExactlyElementsIn(expected.asList()).inOrder()
    }

    @Test fun `recovers a path even after wildcard expansion removed all question marks`() {
        for (prefix in listOf(check, arrayOf("--platform=harmonyos", "test", "--"), arrayOf("check-syntax", "--"))) {
            val original = prefix + "demo💡.yaml"
            val encoded = prefix + "demo??.yaml"
            assertThat(restore(prefix + "demo01.yaml", original, encoded)).asList()
                .containsExactlyElementsIn(original.asList()).inOrder()
            assertThat(restore(encoded, original)).asList().containsExactlyElementsIn(original.asList()).inOrder()
        }
    }

    @Test fun `matches launcher path but never changes parent or accepts multiple matches`() {
        val original = check + File("folder", "demo💡.yaml").path
        val encoded = check + File("folder", "demo??.yaml").path
        val seen = check + File("folder", "demo01.yaml").path
        assertThat(restore(seen, original, encoded)).asList().containsExactlyElementsIn(original.asList()).inOrder()
        assertThat(restore(check + File("other", "demo01.yaml").path, original, encoded)).isNull()
        assertThat(restore(check + File("folder", "demo001.yaml").path, original, encoded)).isNull()
        assertThat(restore(seen + File("folder", "demo02.yaml").path, original, encoded)).isNull()
        assertThat(HarmonyOsWindowsArguments.restoreMatchingTail(seen, launch + original, launch + encoded, command(seen))).isNull()
    }

    @Test fun `preserves quotes backslashes real question marks and empty values`() {
        val original = arrayOf("--platform=harmonyos", "test", "-e", "TEXT=\"💡?\"\\", "-e", "EMPTY=", "--", "suite \\")
        val encoded = original.copyOf().apply { this[3] = "TEXT=\"???\"\\" }
        assertThat(restore(encoded, original)).asList().containsExactlyElementsIn(original.asList()).inOrder()
        assertThat(restore(original, original)).isSameInstanceAs(original)
    }

    @Test fun `refuses to invent switches expand argument files or mix in real wildcards`() {
        assertThat(restore(arrayOf("test", "--??"), arrayOf("test", "--💡"))).isNull()
        assertThat(restore(check + "@??", check + "@💡")).isNull()
        assertThat(restore(check + "-x", check + "💡", check + "??")).isNull()
        assertThat(restore(check + "abc", check + "💡?", check + "???")).isNull()
        assertThat(restore(check + "abc", check + "💡*", check + "??*")).isNull()
        assertThat(restore(check + "name01", check + "name💡", check + "nameXY")).isNull()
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
            assertThat(HarmonyOsWindowsArguments.restoreMatchingTail(input, wide, launch + input, command(input))).isNull()
        }
    }

    @Test fun `rejects changes to plain characters and unequal lengths even with another recoverable argument`() {
        val input = arrayOf("check-syntax", "??", "file?.yaml")
        for (candidate in listOf("filE名.yaml", "file-.yaml", "file目录.yaml", "file.yaml")) {
            assertThat(restore(input, arrayOf("check-syntax", "目录", candidate))).isNull()
        }
    }
}
