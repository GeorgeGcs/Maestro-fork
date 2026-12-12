package maestro.cli.command

import maestro.cli.CliError
import maestro.orchestra.error.SyntaxError
import maestro.orchestra.yaml.YamlCommandReader
import picocli.CommandLine
import java.io.File
import java.util.concurrent.Callable

@CommandLine.Command(
    name = "check-syntax",
    description = [
        "Check a complete Maestro Flow file. Use --fragment or stdin for individual commands."
    ]
)
class CheckSyntaxCommand : Callable<Int> {

    @CommandLine.Parameters(
        index = "0",
        description = ["Check syntax of Maestro flow file or \"-\" for stdin"],
    )
    private lateinit var file: File

    @CommandLine.Option(names = ["--fragment"], description = ["Also allow a command or command list without a Flow header"])
    private var fragment = false

    override fun call(): Int {
        val maestroCode = if (file.path == "-") {
            System.`in`.readBytes().toString(Charsets.UTF_8)
        } else {
            if (!file.exists()) throw CliError("File does not exist: ${file.absolutePath}")
            file.readText()
        }
        if (maestroCode.isBlank()) throw CliError("Maestro code is empty.")
        try {
            val flowPath = if (file.path == "-") null else file.toPath()
            if (fragment || flowPath == null) YamlCommandReader.checkSyntax(maestroCode, flowPath)
            else YamlCommandReader.checkFlowSyntax(maestroCode, flowPath)
            println("OK")
        } catch (e: SyntaxError) {
            throw CliError(e.message)
        }
        return 0
    }
}
