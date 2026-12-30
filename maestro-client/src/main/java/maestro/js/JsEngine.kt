package maestro.js

interface JsEngine : AutoCloseable {
    fun onLogMessage(callback: (String) -> Unit)
    fun enterScope()
    fun leaveScope()
    fun putEnv(key: String, value: String)
    /** Read one existing scalar without evaluating expressions or invoking JS getters. */
    fun inspectVariable(name: String): String? = null
    fun setCopiedText(text: String?)
    fun evaluateScript(
        script: String,
        env: Map<String, String> = emptyMap(),
        sourceName: String = "inline-script",
        runInSubScope: Boolean = false,
        scriptDir: String? = null,
    ): Any?
    
    fun enterEnvScope()
    fun leaveEnvScope()
}
