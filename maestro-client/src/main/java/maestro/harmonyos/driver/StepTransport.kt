package maestro.harmonyos.driver

import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Per execution, including nested Flows. No command arguments or device identifiers. */
class StepTransport(private val sequence: Int) {
    companion object {
        private val current = ThreadLocal<StepTransport?>()
        private val logger = LoggerFactory.getLogger(StepTransport::class.java)
        internal fun active() = current.get()
    }

    private val lines = ArrayDeque<String>()
    private var omitted = 0
    private var queries = 0
    private var inputs = 0

    suspend fun <T> observe(block: suspend () -> T): T = withContext(current.asContextElement(this)) { block() }

    @Synchronized internal fun query() = ++queries
    @Synchronized internal fun input() = ++inputs

    @Synchronized internal fun record(event: String) {
        val line = "step=$sequence $event"
        if (lines.size == 48) {
            lines.removeFirst()
            omitted++
        }
        lines.addLast(line)
        runCatching { logger.info("MAESTRO_TRANSPORT {}", line) }
    }

    @Synchronized fun snapshot(): List<String> = buildList {
        if (omitted > 0) add("step=$sequence omitted=$omitted")
        addAll(lines)
    }
}
