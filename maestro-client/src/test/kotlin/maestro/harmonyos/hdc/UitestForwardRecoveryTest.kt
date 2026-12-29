package maestro.harmonyos.hdc

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class UitestForwardRecoveryTest {
    @TempDir lateinit var directory: Path
    private var device = "fixture-device"
    private val timeout = Duration.ofSeconds(2)
    private val path get() = directory.resolve("recovery.json")

    @Test fun `missing listener does not create or register a forward`() {
        val fixture = ForwardFixture(listening = false)
        newJournal().use { journal ->
            assertThat(fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout).reason).isEqualTo("listener_missing")
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.creates).isEqualTo(0)
        assertThat(Files.readString(path)).doesNotContain("layoutForward")
    }

    @Test fun `a confirmed forward is persisted before use and recovered after reopen`() {
        val fixture = ForwardFixture()
        newJournal().use { journal ->
            assertThat(fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout).port).isEqualTo(fixture.port)
            assertThat(fixture.intentAtCreation).contains("\"confirmed\":false")
            assertThat(Files.readString(path)).contains("\"confirmed\":true")
        }
        HarmonyOSRecoveryJournal.open(path).use { journal ->
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.removes).isEqualTo(1)
        assertThat(fixture.row).isNull()
        assertThat(Files.readString(path)).doesNotContain("layoutForward")
    }

    @Test fun `discovery does not consume creation and verification budgets`() {
        val fixture = ForwardFixture()
        newJournal().use { journal ->
            val active = fixture.client.withRecoveryJournal(journal)
                .openAutomaticUitestLayoutForward(device, timeout)
            assertThat(active.port).isEqualTo(fixture.port)
            assertThat(fixture.creates).isEqualTo(1)
            assertThat(fixture.creationBudget).isEqualTo(timeout)
            assertThat(fixture.listBudgets).hasSize(2)
            assertThat(fixture.listBudgets.first()).isAtMost(timeout)
            assertThat(fixture.listBudgets.last()).isEqualTo(timeout)
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.removes).isEqualTo(1)
    }

    @Test fun `expired discovery never dispatches a forward`() {
        val fixture = ForwardFixture()
        newJournal().use { journal ->
            assertThrows<HdcTimeoutException> {
                fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, Duration.ZERO)
            }
            assertThat(fixture.creates).isEqualTo(0)
            assertThat(Files.readString(path)).doesNotContain("layoutForward")
        }
    }

    @Test fun `a lost reply after installing a rule is never replayed or removed automatically`() {
        val fixture = ForwardFixture().apply { loseCreationReply = true }
        newJournal().use { journal ->
            assertThrows<HdcTimeoutException> {
                fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout)
            }
            assertThat(fixture.creates).isEqualTo(1)
            assertThat(fixture.intentAtCreation).contains("\"confirmed\":false")
        }
        HarmonyOSRecoveryJournal.open(path).use { journal ->
            assertThat(journal.recover(fixture.client).state).isEqualTo("unknown")
            assertThat(fixture.removes).isEqualTo(0)
            fixture.row = null
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
    }

    @Test fun `a lost verification reply cleans the confirmed forward once`() {
        val fixture = ForwardFixture().apply { loseVerificationReply = true }
        newJournal().use { journal ->
            assertThrows<HdcTimeoutException> {
                fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout)
            }
            assertThat(fixture.creates).isEqualTo(1)
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
            assertThat(fixture.removes).isEqualTo(1)
        }
    }

    @Test fun `manual or replacement rule owned by another device is preserved`() {
        val fixture = ForwardFixture()
        newJournal().use { journal ->
            assertThat(fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout).port).isNotNull()
            fixture.row = fixture.row!!.replace(device, "another-device")
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.removes).isEqualTo(0)
        assertThat(fixture.row).startsWith("another-device")
    }

    @Test fun `ambiguous creation is quarantined and can be recovered after external release`() {
        val fixture = ForwardFixture(confirmCreation = false)
        newJournal().use { journal ->
            assertThrows<HdcException> { fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout) }
        }
        HarmonyOSRecoveryJournal.open(path).use { journal ->
            val report = journal.recover(fixture.client)
            assertThat(report.state).isEqualTo("unknown")
            assertThat(report.issues.map { it.code }).contains("UITEST_FORWARD_CLEANUP_UNCONFIRMED")
            assertThat(fixture.removes).isEqualTo(0)
            fixture.row = null
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
    }

    @Test fun `malformed rule listing never counts as confirmed release`() {
        val fixture = ForwardFixture()
        newJournal().use { journal ->
            assertThat(fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout).port).isNotNull()
            fixture.malformedList = true
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("unknown")
            assertThat(fixture.removes).isEqualTo(0)
            fixture.malformedList = false
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
    }

    private val proof = """
        x86_64
        321 (uitest) S ${List(18) { "0" }.joinToString(" ")} 9876 500
        321 /system/bin/uitest start-daemon singleness
        Active Internet connections (only servers)
        Proto Recv-Q Send-Q Local Address Foreign Address State
        tcp 0 0 127.0.0.1:8012 0.0.0.0:* LISTEN
    """.trimIndent()

    @Test fun `emulator binding must name a single local device and an owned daemon generation`() {
        device = "127.0.0.1:15555"
        val own = "$device/321/9876"
        val other = "127.0.0.1:15556/321/9876"
        for (value in listOf(own + "," + own, other, "$device/3;ls/9876", "$device/0/9876", "host/321/9876", "$own/1")) {
            assertThat(EmulatorUitestLease.find(device, value)).isNull()
        }
        assertThat(EmulatorUitestLease.find("127.0.0.1:65536", "127.0.0.1:65536/321/9876")).isNull()
        assertThat(EmulatorUitestLease.find("test", "test/321/9876")).isNull()
        val lease = requireNotNull(EmulatorUitestLease.find(device, "$other,$own"))
        assertThat(lease.matches(proof)).isTrue()
        for (changed in listOf(
            proof.replace("9876", "9999"), proof.replace("start-daemon", "other"),
            proof.replace("x86_64", "arm64"), proof.replace("127.0.0.1", "0.0.0.0"),
            proof + "\ntcp6 0 0 :::8012 :::* LISTEN", proof.replace("LISTEN", "CLOSED"),
        )) assertThat(lease.matches(changed)).isFalse()
    }

    @Test fun `unverified emulator never forwards and successful recovery removes only the owned TCP pair`() {
        device = "127.0.0.1:15555"
        val fixture = ForwardFixture(remote = "tcp:8012")
        newJournal().use { journal ->
            val client = fixture.client.withRecoveryJournal(journal)
            assertThat(client.openAutomaticUitestLayoutForward(device, timeout, "$device/321/9875").reason)
                .isEqualTo("emulator_lease_unverified")
            assertThat(fixture.creates).isEqualTo(0)
            val first = client.openAutomaticUitestLayoutForward(device, timeout, "$device/321/9876")
            assertThat(first.reason).isEqualTo("automatic_emulator_forward")
            assertThat(fixture.intentAtCreation).contains("\"emulator\":true")
            assertThat(fixture.intentAtCreation).contains("\"confirmed\":false")
        }
        HarmonyOSRecoveryJournal.open(path).use { journal ->
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.removes).isEqualTo(1)
        assertThat(fixture.row).isNull()
    }

    @Test fun `an emulator rule replaced by a Unix rule on the same device is preserved`() {
        device = "127.0.0.1:15555"
        val fixture = ForwardFixture(remote = "tcp:8012")
        newJournal().use { journal ->
            fixture.client.withRecoveryJournal(journal).openAutomaticUitestLayoutForward(device, timeout, "$device/321/9876")
            fixture.row = fixture.row!!.replace("tcp:8012", "localabstract:uitest_socket")
            journal.seal()
            assertThat(journal.recover(fixture.client).state).isEqualTo("complete")
        }
        assertThat(fixture.removes).isEqualTo(0)
    }

    private fun newJournal() = HarmonyOSRecoveryJournal.create(path, device, UUID.randomUUID().toString())

    private inner class ForwardFixture(private val listening: Boolean = true, private val confirmCreation: Boolean = true,
                                       private val remote: String = "localabstract:uitest_socket") {
        var creates = 0
        var removes = 0
        var port = 0
        var row: String? = null
        var intentAtCreation = ""
        var malformedList = false
        var creationBudget: Duration? = null
        val listBudgets = mutableListOf<Duration>()
        var loseCreationReply = false
        var loseVerificationReply = false
        val client = HdcClient("fixture", HdcCommandRunner { command, budget ->
            val output = when {
                command.last().startsWith("uname -m && cat /proc/321/stat") -> proof
                command.drop(1) == listOf("-t", device, "shell", "cat /proc/net/unix") ->
                    "Num RefCount Protocol Flags Type St Inode Path" +
                        if (listening) "\n0: 00000002 0 10000 1 1 1234 @uitest_socket" else ""
                command.drop(1) == listOf("fport", "ls") -> {
                    listBudgets += budget
                    if (loseVerificationReply && listBudgets.size == 2) throw HdcTimeoutException(budget)
                    if (malformedList) "unrecognized" else row ?: "[Empty]"
                }
                command.take(5) == listOf("fixture", "-t", device, "fport", "rm") -> {
                    check(command.drop(5) == listOf("tcp:$port", remote))
                    removes++
                    row = null
                    "Remove forward ruler success"
                }
                command.take(4) == listOf("fixture", "-t", device, "fport") -> {
                    check(command.last() == remote)
                    intentAtCreation = Files.readString(path)
                    creationBudget = budget
                    creates++
                    port = command[4].removePrefix("tcp:").toInt()
                    row = "$device tcp:$port $remote [Forward]"
                    if (loseCreationReply) throw HdcTimeoutException(budget)
                    if (confirmCreation) "Forwardport result:OK" else "unconfirmed"
                }
                else -> error("Unexpected HDC arguments: $command")
            }
            HdcCommandResult(0, output, "")
        })
    }
}
