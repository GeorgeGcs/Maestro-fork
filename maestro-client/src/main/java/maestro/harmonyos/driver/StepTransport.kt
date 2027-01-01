package maestro.harmonyos.driver

import kotlinx.coroutines.asContextElement
import maestro.TreeNode
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Per execution, including nested Flows. No command arguments or device identifiers. */
class StepTransport(private val sequence: Int) {
    enum class Phase(val field: String) {
        LOOKUP("lookup"), CONFIRM("confirm"), INPUT("input"), SETTLE("settle"),
        FALLBACK("fallback"), SCREENSHOT("screenshot"),
    }

    enum class TargetCheck { SAME, FIRST_MISSING, FIRST_AMBIGUOUS, FINAL_MISSING, FINAL_AMBIGUOUS, CHANGED, UNKNOWN }

    companion object {
        private val current = ThreadLocal<StepTransport?>()
        private val logger = LoggerFactory.getLogger(StepTransport::class.java)
        @PublishedApi internal fun active() = current.get()

        /** Times the existing action, including failed calls. Never executes it twice or catches its exception. */
        inline fun <T> measure(phase: Phase, action: () -> T): T {
            val trace = active() ?: return action()
            val start = System.nanoTime()
            try {
                return action()
            } finally {
                trace.addTime(phase, System.nanoTime() - start)
            }
        }
    }

    private val lines = ArrayDeque<String>()
    private var omitted = 0
    private var queries = 0
    private var inputs = 0
    private val times = mutableMapOf<Phase, Long>()
    private var targetCheck: TargetCheck? = null
    private var firstLayout: TreeNode? = null
    private var watching = false

    @PublishedApi @Synchronized internal fun addTime(phase: Phase, elapsed: Long) {
        times[phase] = (times[phase] ?: 0L) + elapsed.coerceAtLeast(0L)
    }

    // One adjacent assertion can compare the first post-input sample to the settled one.
    // The original TreeNode is never serialized or substituted for an actual selector query.
    @Synchronized fun watchFirstLayout() { watching = true }
    @Synchronized internal fun watchingTap(): Boolean = watching
    @Synchronized internal fun sampled(root: TreeNode) {
        if (watching) {
            firstLayout = root
            watching = false
        }
    }
    @Synchronized fun takeFirstLayout(): TreeNode? = firstLayout.also {
        firstLayout = null
        watching = false
    }
    @Synchronized fun compared(result: TargetCheck) { targetCheck = result }

    suspend fun <T> observe(block: suspend () -> T): T = withContext(current.asContextElement(this)) { block() }

    fun visualRegion(pixels: Int, total: Int, profile: String) {
        require(pixels in 1..total && profile.matches(Regex("[a-f0-9]{64}")))
        record("visual=regions pixels=$pixels total=$total profile=$profile")
    }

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
        // Timings must never evict a receipt or expand the existing transport bound.
        if (lines.size < 48 && (times.isNotEmpty() || targetCheck != null)) {
            val metrics = buildString {
                append("step=$sequence metrics")
                for ((phase, nanos) in times) append(" ${phase.field}Us=${nanos / 1_000}")
                targetCheck?.let { append(" firstTarget=$it") }
            }
            add(metrics)
        }
    }
}
