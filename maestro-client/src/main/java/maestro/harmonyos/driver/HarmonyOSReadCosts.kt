package maestro.harmonyos.driver

internal val simpleHarmonyId = Regex("[A-Za-z0-9_-]{1,128}")

/** Per connection. Do not extrapolate from the first (often cold) layout. A point lookup
 * makes several round trips and loses to a small native tree on many emulators. */
internal class HarmonyOSReadCosts {
    private var recent = 0L
    private var previous = 0L
    private var queryMs = 250L
    private var skip = 0

    fun reset() {
        recent = 0L
        previous = 0L
        queryMs = 250L
        skip = 0
    }

    fun layout(ms: Long) {
        previous = recent
        recent = ms
        if (skip > 0) skip--
    }

    fun lookup(ms: Long, hit: Boolean) {
        queryMs = ms.coerceAtLeast(1L)
        if (!hit || queryMs >= minOf(previous, recent)) skip = 4
    }

    fun preferId() = skip == 0 && minOf(previous, recent) > queryMs
}
