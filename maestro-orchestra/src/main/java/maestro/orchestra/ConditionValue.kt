package maestro.orchestra

/** Maestro's truth test for an already evaluated condition. This never evaluates JavaScript. */
@JvmSynthetic
fun isTruthyConditionValue(value: String): Boolean =
    value.isNotBlank() && !value.equals("false", ignoreCase = true) &&
        value != "undefined" && value != "null" && value.toDoubleOrNull() != 0.0
