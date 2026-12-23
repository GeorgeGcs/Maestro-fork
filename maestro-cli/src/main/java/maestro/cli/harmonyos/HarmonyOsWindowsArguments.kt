package maestro.cli.harmonyos

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File
import java.nio.file.Path

/** JDK 17 can replace characters outside the Windows ANSI code page before main() runs. */
internal object HarmonyOsWindowsArguments {
    private const val MAIN = "maestro.cli.AppKt"

    fun restore(args: Array<String>): Array<String>? {
        if (!System.getProperty("os.name").startsWith("Windows")) return args
        if (args.none { it == "check-syntax" || it.equals("harmonyos", true) || it.equals("--platform=harmonyos", true) ||
                it.startsWith("harmonyos-") }) return args
        // The launcher records the original ANSI arguments before expanding unquoted '?'.
        // The resulting argv can contain another valid filename and no '?' whatsoever.
        val command = System.getProperty("sun.java.command").orEmpty()
        if ('?' !in command && args.none { '?' in it }) return args
        return try {
            val kernel = Native.load("kernel32", Kernel::class.java)
            val shell = Native.load("shell32", Shell::class.java)
            val wide = parse(kernel, shell, kernel.GetCommandLineW().getWideString(0)) ?: return null
            val ansi = parse(kernel, shell, kernel.GetCommandLineA().getString(0, System.getProperty("sun.jnu.encoding"))) ?: return null
            restoreMatchingTail(args, wide, ansi, command)
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    // Never infer argument boundaries from sun.java.command (it does not contain quoting).
    // Validate both Windows argv arrays and the complete pre-expansion Java command instead.
    internal fun restoreMatchingTail(
        args: Array<String>, wide: Array<String>, ansi: Array<String>, command: String,
    ): Array<String>? {
        if (wide.contentEquals(ansi)) return args
        val start = wide.size - args.size
        if (start < 2 || wide.size != ansi.size || wide[start - 1] != MAIN || ansi[start - 1] != MAIN ||
            ansi.drop(start - 1).joinToString(" ") != command) return null
        var positional = false
        for (i in args.indices) {
            val seen = args[i]
            val original = wide[start + i]
            val encoded = ansi[start + i]
            if (seen == original && original == encoded) {
                if (seen == "--") positional = true
                continue
            }
            if (encoded == original || original.startsWith('@') || encoded.length != original.length ||
                encoded.indices.any { k -> encoded[k] != original[k] && (encoded[k] != '?' || original[k].code < 128) }
            ) return null
            if (!positional && original.startsWith('-') && original.substringBefore('=') != encoded.substringBefore('=')) return null
            if (seen != encoded && !matchesExpansion(original, encoded, seen)) return null
        }
        return wide.copyOfRange(start, wide.size)
    }

    // LauncherHelper expands only the final path component. Match its normalized path without
    // enumerating directories again. Multiple matches change argc and fail the checks above.
    private fun matchesExpansion(original: String, encoded: String, seen: String): Boolean {
        if ('?' in original || '*' in original || seen.startsWith('@') || seen.startsWith('-')) return false
        return try {
            val file = File(encoded)
            val parent = (file.parentFile ?: File(".")).toPath()
            val name = Path.of(seen).fileName ?: return false
            parent.resolve(name).normalize().toString() == seen &&
                parent.fileSystem.getPathMatcher("glob:" + file.name).matches(name)
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private interface Kernel : StdCallLibrary {
        fun GetCommandLineW(): Pointer
        fun GetCommandLineA(): Pointer
        fun LocalFree(block: Pointer): Pointer?
    }

    private interface Shell : StdCallLibrary {
        fun CommandLineToArgvW(command: WString, count: IntByReference): Pointer?
    }

    private fun parse(kernel: Kernel, shell: Shell, line: String): Array<String>? {
        val count = IntByReference()
        val block = shell.CommandLineToArgvW(WString(line), count) ?: return null
        return try {
            block.getWideStringArray(0, count.value)
        } finally {
            kernel.LocalFree(block)
        }
    }
}
