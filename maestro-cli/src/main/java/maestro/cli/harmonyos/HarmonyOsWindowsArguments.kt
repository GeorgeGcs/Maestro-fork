package maestro.cli.harmonyos

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary

/** JDK 17 can replace characters outside the Windows ANSI code page before main() runs. */
internal object HarmonyOsWindowsArguments {
    fun restore(args: Array<String>): Array<String> {
        if (!System.getProperty("os.name").startsWith("Windows") || args.none { '?' in it }) return args
        if (args.none { it == "check-syntax" || it == "harmonyos" || it == "--platform=harmonyos" ||
                it.startsWith("harmonyos-") }) return args
        val wide = try {
            readOwnCommandLine()
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
        return if (wide == null) args else restoreMatchingTail(args, wide)
    }

    // Trust the Java launcher's parsing. Do not reinterpret quoting, expand @files, or change
    // any option when Windows and Java disagree about token boundaries or literal characters.
    internal fun restoreMatchingTail(args: Array<String>, wide: Array<String>): Array<String> {
        val start = wide.size - args.size
        if (start < 2 || wide[start - 1] != "maestro.cli.AppKt") return args
        for (i in args.indices) {
            val seen = args[i]
            val original = wide[start + i]
            if (seen == original) continue
            if (seen.length != original.length || seen.indices.any { k ->
                    seen[k] != original[k] && (seen[k] != '?' || original[k].code < 128)
                }) return args
        }
        return wide.copyOfRange(start, wide.size)
    }

    private interface Kernel : StdCallLibrary {
        fun GetCommandLineW(): Pointer
        fun LocalFree(block: Pointer): Pointer?
    }

    private interface Shell : StdCallLibrary {
        fun CommandLineToArgvW(command: Pointer, count: IntByReference): Pointer?
    }

    private fun readOwnCommandLine(): Array<String>? {
        val kernel = Native.load("kernel32", Kernel::class.java)
        val shell = Native.load("shell32", Shell::class.java)
        val count = IntByReference()
        val block = shell.CommandLineToArgvW(kernel.GetCommandLineW(), count) ?: return null
        return try {
            block.getWideStringArray(0, count.value)
        } finally {
            kernel.LocalFree(block)
        }
    }
}
