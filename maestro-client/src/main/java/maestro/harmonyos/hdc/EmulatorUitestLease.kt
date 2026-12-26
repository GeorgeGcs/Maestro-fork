package maestro.harmonyos.hdc

/** Local x86_64 agents use a fixed TCP service. Only the wrapper that started one advertises its identity.
 * There is no general TCP fallback and no caller-supplied shell fragment or service port.
 */
internal data class EmulatorUitestLease private constructor(val pid: String, val ticks: String) {
    val observation: String get() =
        "uname -m && cat /proc/$pid/stat && ps -A -o PID,ARGS | grep '^[[:space:]]*$pid[[:space:]]' && netstat -ltn"

    fun matches(output: String): Boolean {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (lines.size < 6 || lines.first() != "x86_64" || !lines[1].startsWith("$pid (")) return false
        if (lines[1].substringAfterLast(") ", "").split(columns).getOrNull(19) != ticks) return false
        if (!lines[2].matches(Regex("$pid\\s+(?:/system/bin/)?uitest\\s+start-daemon\\s+singleness"))) return false
        if (lines[3] != "Active Internet connections (only servers)" ||
            lines[4].split(columns) != listOf("Proto", "Recv-Q", "Send-Q", "Local", "Address", "Foreign", "Address", "State")) return false
        val row = lines.drop(5).map { it.split(columns) }.filter { it.getOrNull(3)?.endsWith(":8012") == true && it.last() == "LISTEN" }.singleOrNull()
        return row?.size == 6 && row[0] == "tcp" && row[3] == "127.0.0.1:8012" && row[4] == "0.0.0.0:*" && row[5] == "LISTEN"
    }

    companion object {
        const val ENDPOINT = "tcp:8012"
        const val VARIABLE = "MAESTRO_HARMONYOS_LAYOUT_RPC_EMULATORS"
        private val columns = Regex("\\s+")
        private val target = Regex("127\\.0\\.0\\.1:[1-9][0-9]{0,4}")
        private val number = Regex("[1-9][0-9]{0,18}")
        fun localTarget(device: String) = target.matches(device) && device.substringAfter(':').toInt() in 1..65535

        fun find(device: String, bindings: String?): EmulatorUitestLease? {
            if (!localTarget(device) || bindings.isNullOrEmpty() || bindings.length > 1024) return null
            val leases = mutableMapOf<String, EmulatorUitestLease>()
            for (entry in bindings.split(',')) {
                val values = entry.split('/')
                if (values.size != 3) return null
                val (id, pid, ticks) = values
                if (!localTarget(id) || !number.matches(pid) || !number.matches(ticks) || id in leases) return null
                leases[id] = EmulatorUitestLease(pid, ticks)
            }
            return leases[device]
        }
    }
}
