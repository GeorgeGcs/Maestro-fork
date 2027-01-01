package maestro.harmonyos.driver

import java.time.Duration
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class HarmonyOSThemeProbeTest {
    private val bundle = """{"name":"${HarmonyOSThemeProbe.BUNDLE}","versionCode":1000000,
        "applicationInfo":{"debug":true,"appProvisionType":"debug"},
        "hapModuleInfos":[{"moduleName":"entry"}]}"""

    private fun read(transform: (String) -> String): Boolean {
        var calls = 0
        val budget = Duration.ofSeconds(9)
        return HarmonyOSThemeProbe.read(budget) { args, left ->
            if (++calls == 1) {
                assertEquals(HarmonyOSThemeProbe.metadataCommand, args)
                assertEquals(budget, left)
                bundle
            } else {
                assertEquals(2, calls)
                assertTrue(left <= budget)
                val nonce = args[11]
                assertTrue(nonce.matches(Regex("[a-f0-9]{32}")))
                assertEquals(listOf("aa", "test", "-b", HarmonyOSThemeProbe.BUNDLE, "-m", "entry",
                    "-s", "unittest", "ThemeRunner", "-s", "nonce", nonce, "-w", "5000"), args)
                transform("TestFinished-ResultCode: 0\r\nTestFinished-ResultMsg: MAESTRO_THEME_V1:$nonce:light\r\nuser test finished.\r\n")
            }
        }
    }

    @Test fun `never infer light mode from missing ambiguous stale or failed replies`() {
        assertFalse(read { it })
        assertTrue(read { it.replace("light", "dark") })
        for (mutation in listOf<(String) -> String>(
            { "" }, { it + it }, { it.substringBefore("user test") }, { it.replace("Code: 0", "Code: 1") },
            { it.replace("V1:", "V1:deadbeef") }, { it.replace("light", "unknown") }, { it + "failed" },
        )) assertThrows(IllegalStateException::class.java) { read(mutation) }
    }

    @Test fun `wrong helper or exhausted shared budget never starts a test`() {
        for (meta in listOf("{}", bundle.replace("themeprobe", "wrong"), bundle.replace("true", "false"),
            bundle.replace("1000000", "0"), bundle.replace("entry", "noentry"), bundle + bundle, bundle)) {
            assertThrows(IllegalStateException::class.java) {
                HarmonyOSThemeProbe.read(Duration.ofMillis(if (meta == bundle) 50L else 10_000L)) { args, _ ->
                    assertEquals("bm", args.first())
                    meta
                }
            }
        }
    }
}
