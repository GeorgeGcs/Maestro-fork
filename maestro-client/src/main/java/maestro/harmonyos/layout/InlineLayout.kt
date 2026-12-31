package maestro.harmonyos.layout

import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.InlineDeviceFile

/** Keep the layout-specific failure type for existing readers. */
internal class InlineLayout(private val path: String, private val display: Boolean = false) {
    private val stream = InlineDeviceFile(path)
    private val separator = "MAESTRO_DISPLAY_" + path.substringAfterLast("layout-").removeSuffix(".json")

    fun command(extended: Boolean): List<String> {
        val parts = stream.command(layoutDumpArgs(path, extended))
        if (!display) return parts
        // Some builds omit the session fields when hidumper is piped. Write to the shell's stdout.
        val prefix = "hidumper -s DisplayManagerService -a -a 2>/dev/null; printf '\\n$separator %s\\n' \"\$?\"; "
        return parts.dropLast(1) + (prefix + parts.last())
    }

    fun displayDump(output: String): String? {
        if (!display) return null
        val end = output.indexOf("\n$separator ")
        if (end !in 1..96 * 1024 || output.lastIndexOf(separator) != end + 1) return null
        if (output.substringAfter("\n$separator ").substringBefore('\n').trimEnd('\r') != "0") return null
        return output.substring(0, end)
    }

    fun diagnostics(output: String): String {
        if (!display) return stream.diagnostics(output)
        val content = output.substringAfter("\n$separator ", "").substringAfter('\n', "")
        return stream.diagnostics(content)
    }

    fun read(output: String, limit: Int): ByteArray? = try {
        stream.read(output, limit)
    } catch (error: HdcException) {
        throw HierarchyReadException("Inline UITest layout failed length, checksum or completion checks", error)
    }
}
