package maestro.cli.harmonyos

import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A local comparison only. A missing or ambiguous base must never mean "nothing changed". */
internal data class GitChanges(
    val base: String,
    val head: String,
    val files: List<Path>,
) {
    val revisions get() = mapOf("base" to base, "head" to head)
}

internal class GitInputError(message: String) : IllegalArgumentException(message)

internal object HarmonyOsGitChanges {
    private val revision = Regex("[A-Za-z0-9_][A-Za-z0-9_./-]*(?:[~^][0-9]*)*")
    private val objectId = Regex("[0-9a-f]{40}(?:[0-9a-f]{24})?")
    private const val LIMIT = 1024 * 1024

    fun read(root: Path, since: String): GitChanges {
        if (since.length > 255 || !revision.matches(since) || ".." in since) {
            throw GitInputError("Use a local revision such as HEAD, HEAD~1, origin/main or a commit ID.")
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        fun git(vararg args: String) = run(root, args.toList(), deadline)
        fun sha(value: String) = value.trimEnd('\r', '\n').takeIf(objectId::matches)
            ?: throw GitInputError("Expected exactly one Git commit. Check the local history and shared base.")
        fun resolve(ref: String) = sha(git("rev-parse", "--verify", "--end-of-options", "$ref^{commit}"))
        val head = resolve("HEAD")
        val target = if (since == "HEAD") head else resolve(since)
        val base = if (head == target) head else sha(git("merge-base", "--all", head, target))
        if (git("ls-files", "--unmerged", "-z", "--", ".").isNotEmpty()) {
            throw GitInputError("Resolve conflicts before selecting tests.")
        }
        val files = linkedSetOf<Path>()
        fun collect(names: String) {
            if (names.isEmpty()) return
            if (!names.endsWith('\u0000')) throw GitInputError("Incomplete Git path list.")
            for (name in names.dropLast(1).splitToSequence('\u0000')) {
                if (name.length > 32768 || name.any { it.code < 32 || it == '\\' || it == ':' } ||
                    name.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
                    throw GitInputError("Unsupported Git path. Inspect the changes and run the full suite.")
                }
                val file = Path.of(name)
                if (!files.add(file) && files.none { it.toString() == file.toString() }) {
                    throw GitInputError("Ambiguous path case. Run the full suite.")
                }
                if (files.size > 200) throw GitInputError("More than 200 changed files. Narrow the root or run the full suite.")
            }
        }
        // Do not collapse a rename to just the destination. Missing inputs trigger full coverage.
        collect(git("diff", "--no-ext-diff", "--no-textconv", "--no-renames", "--name-only",
            "--ignore-submodules=none", "--relative", "-z", base, "--", "."))
        collect(git("ls-files", "--others", "--exclude-standard", "-z", "--", "."))
        if (resolve("HEAD") != head || (since != "HEAD" && resolve(since) != target)) {
            throw GitInputError("Git references changed. Refresh the selection.")
        }
        return GitChanges(base, head, files.sortedBy { it.toString().replace('\\', '/') })
    }

    private fun run(root: Path, args: List<String>, deadline: Long): String {
        if (System.nanoTime() >= deadline) throw GitInputError("Git comparison timed out.")
        val builder = ProcessBuilder(listOf("git", "--no-pager", "-c", "core.fsmonitor=false") + args)
            .directory(root.toAbsolutePath().normalize().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().apply {
            listOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_COMMON_DIR", "GIT_PREFIX", "GIT_EXTERNAL_DIFF",
                "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES").forEach { remove(it) }
            put("GIT_TERMINAL_PROMPT", "0")
            put("GIT_OPTIONAL_LOCKS", "0")
            put("GIT_NO_LAZY_FETCH", "1")
            put("GIT_ALLOW_PROTOCOL", "")
        }
        val process = try { builder.start() } catch (_: Exception) {
            throw GitInputError("Cannot start Git in this workspace.")
        }
        try {
            process.outputStream.close()
            val read = FutureTask { process.inputStream.use { it.readNBytes(LIMIT + 1) } }
            thread(name = "maestro-local-diff", isDaemon = true) { read.run() }
            val bytes = read.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
            if (bytes.size > LIMIT) throw GitInputError("Git output exceeds 1 MiB. Run the full suite.")
            if (!process.waitFor(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw GitInputError("Git comparison failed. Check the local revision, common history and workspace.")
            }
            return bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (error: GitInputError) {
            throw error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw GitInputError("Git comparison interrupted.")
        } catch (_: Exception) {
            throw GitInputError("Git comparison timed out or returned invalid output.")
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }
}
