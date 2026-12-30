package maestro.harmonyos.layout

import maestro.harmonyos.hdc.HdcClient
import java.security.MessageDigest
import java.util.Base64

/**
 * A fresh dump in the session's registered scratch file, returned by the same
 * tracked shell invocation. The outer journal still has to confirm completion.
 * Large files and older shells leave the original file for HDC file recv.
 */
internal class InlineLayout(private val path: String) {
    private val token = "MAESTRO_LAYOUT_" + path.substringAfterLast("layout-").removeSuffix(".json")

    init {
        require(path.matches(Regex("/data/local/tmp/maestro-(?:session-[0-9a-f-]{36}/files/)?layout-[0-9a-f-]{36}\\.json")))
    }

    // Leave space for Base64 line breaks, diagnostics and the recovery receipt
    // under ProcessHdcCommandRunner's 4 MiB output cap.
    fun command(extended: Boolean): List<String> {
        val dump = layoutDumpArgs(path, extended).joinToString(" ") { HdcClient.quoteShellArgument(it) }
        val script = """
            p='$path'
            [ ! -L "${'$'}p" ] && [ ! -e "${'$'}p" ] || exit 121
            $dump || exit $?
            [ -f "${'$'}p" ] && [ ! -L "${'$'}p" ] || exit 0
            command -v base64 >/dev/null && command -v sha256sum >/dev/null && command -v wc >/dev/null || exit 0
            n=$(wc -c < "${'$'}p") || exit 0
            [ "${'$'}n" -gt 0 ] && [ "${'$'}n" -le $LIMIT ] || exit 0
            hash=$(sha256sum < "${'$'}p") || exit 0
            printf '\n$token %s %s\n' "${'$'}n" "${'$'}{hash%% *}" || exit 122
            base64 "${'$'}p" && rm -f "${'$'}p" && [ ! -e "${'$'}p" ] && [ ! -L "${'$'}p" ] || exit 123
            printf '\n$token done\n'
        """.trimIndent().replace('\n', ';')
        return listOf("sh", "-c", script)
    }

    fun diagnostics(output: String): String = output.substringBefore(token)

    fun read(output: String, limit: Int): ByteArray? {
        val start = output.indexOf(token)
        if (start < 0) return null
        val headerEnd = output.indexOf('\n', start)
        if (headerEnd < 0) invalid()
        val header = output.substring(start, headerEnd).trimEnd('\r').split(' ')
        if (header.size != 3 || header[0] != token) invalid()
        val size = header[1].toIntOrNull()?.takeIf { it in 1..minOf(limit, LIMIT) } ?: invalid()
        val end = output.indexOf("\n$token done", headerEnd + 1)
        if (end < 0 || output.substring(end).trimEnd('\r', '\n') != "\n$token done") invalid()
        val encoded = output.substring(headerEnd + 1, end).replace("\r", "").replace("\n", "")
        if (encoded.length != 4 * ((size + 2) / 3)) invalid()
        val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { invalid() }
        if (bytes.size != size || java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)) != header[2]) invalid()
        return bytes
    }

    private fun invalid(): Nothing = throw HierarchyReadException("Inline UITest layout failed length, checksum or completion checks")

    companion object {
        const val LIMIT = 1024 * 1024
    }
}
