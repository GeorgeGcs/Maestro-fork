package maestro

import com.fasterxml.jackson.annotation.JsonIgnore

data class TapRepeat @JvmOverloads constructor(
    val repeat: Int,
    val delay: Long, // millis
    // Only doubleTapOn without an explicit delay may be dispatched as a single native gesture.
    @get:JsonIgnore val isDoubleTapGesture: Boolean = false,
)