package maestro.cli.session

import maestro.cli.harmonyos.AgentProtocolException
import maestro.cli.session.HarmonyOsSessionSupport.DeviceLockStatus
import maestro.harmonyos.hdc.HdcClient
import maestro.harmonyos.hdc.HdcCommandResult
import maestro.harmonyos.hdc.HdcCommandRunner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class HarmonyOsTouchReservationTest {
    @TempDir lateinit var locks: Path
    @TempDir lateinit var shared: Path
    private val id = "emulator-9221"
    private val name = HarmonyOsSessionSupport.lockName(id)
    private var idle = true
    private var checks = 0
    private val hdc = HdcClient("hdc", HdcCommandRunner { args, _ ->
        check(args.contains("shell") && args.last().contains("MAESTRO_TOUCH_IDLE"))
        checks++
        HdcCommandResult(0, if (idle) "MAESTRO_TOUCH_IDLE\n" else "unexpected", "")
    })
    private fun hold(block: (HarmonyOsTouchReservation) -> Unit) =
        HarmonyOsTouchReservation.withReservation(id, hdc, locks, shared, block)

    @Test
    fun `preflight distinguishes reservation alone from local touch recovery`() {
        fun observe() = HarmonyOsSessionSupport.observeDevice(id, locks, shared.toString())
        assertEquals(DeviceLockStatus.AVAILABLE, observe().status)
        HarmonyOsDevicePool.withAllocationGate(id, shared) {
            assertEquals(DeviceLockStatus.BUSY, observe().status)
        }
        hold { it.arm() }
        assertEquals(HarmonyOsSessionSupport.Observation(DeviceLockStatus.RECOVERY_REQUIRED, true), observe())
        Files.writeString(shared.resolve("$name.json"), "{}")
        assertEquals(HarmonyOsSessionSupport.Observation(DeviceLockStatus.UNKNOWN), observe())
    }

    @Test
    fun `picking is read only and an active reservation blocks both gates`() {
        assertEquals(DeviceLockStatus.AVAILABLE, HarmonyOsDevicePool.probeAllocationGate(id, shared))
        Files.list(shared).use { assertEquals(0L, it.count()) }
        hold { current ->
            assertEquals(DeviceLockStatus.BUSY, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
            assertEquals(DeviceLockStatus.BUSY, HarmonyOsDevicePool.probeAllocationGate(id, shared))
            assertThrows(AgentProtocolException::class.java) { hold { error("double grant") } }
            current.arm()
            assertThrows(IllegalStateException::class.java) { current.arm() }
            current.finish()
            assertEquals(DeviceLockStatus.BUSY, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
        }
        assertEquals(DeviceLockStatus.AVAILABLE, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
        assertEquals(DeviceLockStatus.AVAILABLE, HarmonyOsDevicePool.probeAllocationGate(id, shared))
        assertEquals(2, checks)
    }

    @Test
    fun `unarmed cancellation is harmless and interrupted recording needs proof before reacquisition`() {
        hold { }
        assertEquals(0, checks)
        var owner = ""
        hold { it.arm(); owner = it.token }
        assertEquals(DeviceLockStatus.RECOVERY_REQUIRED, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
        val error = assertThrows(AgentProtocolException::class.java) {
            HarmonyOsSessionSupport.withSession(id, hdc, lockDirectory = locks) { error("should not open") }
        }
        assertEquals("DEVICE_RECOVERY_REQUIRED", error.error.code)
        idle = false
        assertThrows(IllegalStateException::class.java) { hold { it.finish() } }
        assertEquals(owner, HarmonyOsTouchReservation.pendingOwner(id, locks))
        idle = true
        hold { assertEquals(owner, it.previous); it.finish() }
        assertEquals(DeviceLockStatus.AVAILABLE, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
    }

    @Test
    fun `failure at stop or mismatched ownership retains marker`() {
        hold {
            it.arm()
            idle = false
            assertThrows(IllegalStateException::class.java) { it.finish() }
        }
        idle = true
        hold {
            it.arm()
            val path = locks.resolve("$name.touch.pending")
            Files.writeString(path, Files.readString(path).replace(it.token, java.util.UUID.randomUUID().toString()))
            assertThrows(IllegalStateException::class.java) { it.finish() }
        }
        assertEquals(DeviceLockStatus.RECOVERY_REQUIRED, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
        Files.writeString(locks.resolve("$name.touch.pending"), "invalid")
        assertEquals(DeviceLockStatus.UNKNOWN, HarmonyOsSessionSupport.probeDeviceLock(id, locks))
        assertThrows(IllegalArgumentException::class.java) { hold { error("invalid marker") } }
    }

    @Test
    fun `malformed CI state or an unresolved native session forbids touch before HDC`() {
        val state = shared.resolve("$name.json")
        Files.writeString(state, "{}")
        assertEquals(DeviceLockStatus.UNKNOWN, HarmonyOsDevicePool.probeAllocationGate(id, shared))
        assertThrows(AgentProtocolException::class.java) { hold { it.arm() } }
        Files.delete(state)
        Files.writeString(locks.resolve("$name.owner.json"), "{}")
        assertThrows(Exception::class.java) { hold { it.arm() } }
        assertEquals(0, checks)
    }
}
