package maestro.cli.harmonyos

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsGitChangesTest {
    @TempDir lateinit var repo: Path
    private val scope get() = repo.resolve("移动 测试")

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git", "-c", "user.name=Tester", "-c", "user.email=test@example.org",
            "-c", "commit.gpgSign=false", "-c", "core.autocrlf=false", "-c", "core.hooksPath=disabled-hooks") + args)
            .directory(repo.toFile()).redirectErrorStream(true).start()
        val result = process.inputStream.bufferedReader().use { it.readText().trim() }
        check(process.waitFor() == 0) { result }
        return result
    }

    private fun write(name: String, content: String = "changed") {
        val file = scope.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
    }

    @BeforeEach fun prepare() {
        git("init", "-q", "-b", "base")
        write(".gitignore", "*.ignored\n")
        write("cases/one.yaml", "appId: sample\n---\n- runFlow: ../lib/公共 file.yaml\n")
        write("cases/two.yaml", "appId: sample\n---\n- tapOn: Title\n")
        write("lib/公共 file.yaml", "appId: sample\n---\n- tapOn: Button\n")
        git("add", ".")
        git("commit", "-qm", "base")
    }

    private fun changes(ref: String = "HEAD") = HarmonyOsGitChanges.read(scope, ref)

    @Test fun cleanTreeAndUnreferencedYamlRemainDistinctFromNoQuery() {
        val clean = changes()
        assertThat(clean.base).isEqualTo(git("rev-parse", "HEAD"))
        assertThat(clean.files).isEmpty()
        write("extra.yaml")
        val git = changes()
        val impact = HarmonyOsFlowImpact(scope)
        val dirs = listOf(Path.of("cases"))
        val result = impact.plan(dirs, git.files, git = git)
        assertThat(result.git?.get("head")).isEqualTo(clean.head)
        assertThat(result.suites.single().status).isEqualTo("exact")
        assertThat(result.suites.single().entries.none { it.affected }).isTrue()
        assertThat(jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(impact.plan(dirs, emptyList())).has("git")).isFalse()
    }

    @Test fun bothCopiesExecuteOnlyAffectedEntriesAndChangedChildrenInvalidateThePlan() {
        val inputs = setOf(scope.resolve("cases"))
        val native = maestro.orchestra.workspace.WorkspaceExecutionPlanner.plan(inputs, emptyList(), emptyList(), null)
        fun schedule() = HarmonyOsShardPlanner.plan(native, inputs, null, 2, null, "HEAD", workingDirectory = scope)
        val clean = schedule()
        assertThat(clean.report.selection).isEqualTo("none")
        assertThat(clean.chunks).isEmpty()
        write("lib/公共 file.yaml", "appId: sample\n---\n- tapOn: New\n")
        val selected = schedule()
        assertThat(selected.report.selection).isEqualTo("exact")
        assertThat(selected.report.selected).isEqualTo(1)
        assertThat(selected.chunks.map { it.flowsToRun.single() })
            .containsExactly(scope.resolve("cases/one.yaml"), scope.resolve("cases/one.yaml"))
        selected.verifySources()
        write("lib/公共 file.yaml", "appId: sample\n---\n- tapOn: Another\n")
        assertThrows<maestro.cli.CliError> { selected.verifySources() }
        write("data.csv")
        val all = schedule()
        assertThat(all.report.selection).isEqualTo("full")
        assertThat(all.chunks.map { it.flowsToRun.size }).containsExactly(2, 2)
    }

    @Test fun branchDiffUsesMergeBaseAndCurrentFilesInThisScopeOnly() {
        val initial = git("rev-parse", "HEAD")
        git("checkout", "-qb", "topic")
        write("new.yaml")
        git("add", ".")
        git("commit", "-qm", "branch")
        git("checkout", "-q", "base")
        write("base-only.yaml")
        git("add", ".")
        git("commit", "-qm", "new base")
        git("checkout", "-q", "topic")
        write("cases/two.yaml")
        git("add", ".")
        write("lib/公共 file.yaml", "appId: sample\n---\n- assertVisible: OK\n")
        write("nested/a b & [1].js")
        write("nested/data.ignored")
        write("../outside.yaml")
        val diff = changes("base")
        assertThat(diff.base).isEqualTo(initial)
        assertThat(diff.head).isEqualTo(git("rev-parse", "HEAD"))
        assertThat(diff.files).containsExactly(Path.of("cases/two.yaml"), Path.of("lib/公共 file.yaml"),
            Path.of("nested/a b & [1].js"), Path.of("new.yaml"))
        assertThat(changes().files).doesNotContain(Path.of("new.yaml"))
    }

    @Test fun bothSidesOfRenameAreRetained() {
        git("mv", "移动 测试/cases/two.yaml", "移动 测试/cases/renamed.yaml")
        val git = changes()
        assertThat(git.files).containsExactly(Path.of("cases/two.yaml"), Path.of("cases/renamed.yaml"))
        val suite = HarmonyOsFlowImpact(scope).plan(listOf(Path.of("cases")), git.files, git = git).suites.single()
        assertThat(suite.status).isEqualTo("full")
        assertThat(suite.reasons.map { it["code"] }).contains("CHANGED_PATH_UNAVAILABLE")
    }

    @Test fun badRefsUnmergedIndexAndOverflowCannotBecomeEmptyLists() {
        listOf("", "--help", "HEAD..HEAD", "HEAD --", "HEAD:cases", "missing-ref", "origin/none").forEach {
            assertThrows<GitInputError> { changes(it) }
        }
        repeat(201) { write("tmp/$it.yaml") }
        assertThrows<GitInputError> { changes() }
    }

    @Test fun conflictIsReportedBeforeComputingSuggestions() {
        git("checkout", "-qb", "other")
        write("cases/two.yaml", "other")
        git("commit", "-qam", "other")
        git("checkout", "-q", "base")
        write("cases/two.yaml", "base")
        git("commit", "-qam", "base edit")
        assertThrows<IllegalStateException> { git("merge", "other", "--no-edit") }
        assertThat(assertThrows<GitInputError> { changes() }.message).contains("conflicts")
    }
}
