package maestro.orchestra

/** An omitted count has command-specific semantics. A supplied count must be valid
 * both before dispatch (literals) and after expression evaluation. */
internal fun executionCount(field: String, value: String): Int {
    val count = value.toIntOrNull()
    require(count != null && count >= 0) { "$field must be a non-negative integer between 0 and ${Int.MAX_VALUE}." }
    return count
}
