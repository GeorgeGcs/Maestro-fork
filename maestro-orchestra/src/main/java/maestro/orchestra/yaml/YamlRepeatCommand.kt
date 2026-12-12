package maestro.orchestra.yaml

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls

data class YamlRepeatCommand(
    @param:JsonSetter(nulls = Nulls.FAIL)
    val times: String? = null,
    val `while`: YamlCondition? = null,
    val commands: List<YamlFluentCommand>,
    val label: String? = null,
    val optional: Boolean = false,
)
