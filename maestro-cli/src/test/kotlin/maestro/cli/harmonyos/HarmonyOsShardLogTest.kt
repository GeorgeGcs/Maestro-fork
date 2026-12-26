package maestro.cli.harmonyos

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import maestro.debuglog.ScopedLogCapture
import org.apache.logging.log4j.ThreadContext
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HarmonyOsShardLogTest {
    @TempDir lateinit var root: Path

    @Test fun concurrentWorkersNeverShareDeviceEventsOrLeakTheirContextToThePool() {
        val barrier = CyclicBarrier(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val jobs = listOf("cart", "search").map { name ->
                pool.submit {
                    ThreadContext.put(ScopedLogCapture.CAPTURE_GROUP, "outside")
                    try {
                        runBlocking(ShardLogContext(name)) {
                            ScopedLogCapture.start(root.resolve("$name.log").toFile()).use {
                                barrier.await(15, TimeUnit.SECONDS)
                                LoggerFactory.getLogger("maestro.fixture").info("flow-$name")
                                withContext(Dispatchers.IO) {
                                    LoggerFactory.getLogger("MAESTRO").warn("transport-$name")
                                }
                                barrier.await(15, TimeUnit.SECONDS)
                            }
                        }
                        assertThat(ThreadContext.get(ScopedLogCapture.CAPTURE_GROUP)).isEqualTo("outside")
                    } finally {
                        ThreadContext.remove(ScopedLogCapture.CAPTURE_GROUP)
                    }
                }
            }
            jobs.forEach { it.get(40, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        for ((own, foreign) in listOf("cart" to "search", "search" to "cart")) {
            val text = root.resolve("$own.log").toFile().readText()
            assertThat(text).contains("flow-$own")
            assertThat(text).contains("transport-$own")
            assertThat(text).doesNotContain("flow-$foreign")
            assertThat(text).doesNotContain("transport-$foreign")
        }
    }
}
