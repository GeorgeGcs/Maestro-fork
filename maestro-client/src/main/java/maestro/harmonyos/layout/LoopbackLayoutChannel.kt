package maestro.harmonyos.layout

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import maestro.TreeNode
import maestro.harmonyos.hdc.HdcException
import maestro.harmonyos.hdc.HdcTimeoutException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.ConnectException
import java.time.Duration

/** UITest operations over a separately managed loopback forward. */
internal class LoopbackLayoutChannel(private val port: Int) : AutoCloseable {
    private val mapper = ObjectMapper(
        JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build(),
    ).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private val layouts = UitestLayoutParser()
    private var connection: Socket? = null
    private var input: BufferedInputStream? = null
    private var readDeadlineNanos = 0L
    private var sequence = 0L
    private var driverRef: String? = null
    private val logger = org.slf4j.LoggerFactory.getLogger(LoopbackLayoutChannel::class.java)

    @Synchronized
    fun snapshot(timeout: Duration): TreeNode {
        readDeadlineNanos = System.nanoTime() + timeout.toNanos()
        try {
            return request(timeout)
        } catch (error: EOFException) {
            // Only this read-only request can be repeated after a peer closes the socket.
            logger.debug("UITest closed the layout connection; opening it once more", error)
            return try {
                request(timeout)
            } catch (repeated: EOFException) {
                throw HdcException("UITest closed the layout connection again", repeated)
            }
        }
    }

    private fun request(timeout: Duration): TreeNode {
        val layout = exchange("Captures", mapOf("api" to "captureLayout", "args" to emptyMap<String, String>()), timeout)
        return try {
            val tree = if (layout.isTextual) layouts.parse(layout.asText()) else layouts.parseTree(layout)
            remainingMillis()
            tree
        } catch (error: SocketTimeoutException) {
            close()
            throw HdcTimeoutException(timeout, "UITest layout RPC exceeded its read deadline")
        } catch (error: UitestLayoutException) {
            close()
            throw error
        }
    }

    @Synchronized
    fun displaySize(timeout: Duration): Pair<Int, Int> {
        readDeadlineNanos = System.nanoTime() + timeout.toNanos()
        try {
            val size = driverCall("Driver.getDisplaySize", emptyList(), timeout)
            val width = size.path("x").asInt()
            val height = size.path("y").asInt()
            if (width <= 0 || height <= 0 || width.toLong() * height > 16_000_000) {
                throw HdcException("UITest returned invalid display dimensions")
            }
            return width to height
        } catch (error: EOFException) {
            throw HdcException("UITest closed the display-size connection", error)
        }
    }

    @Synchronized
    fun displayRotation(timeout: Duration): Int {
        readDeadlineNanos = System.nanoTime() + timeout.toNanos()
        val value = rotationCall("Driver.getDisplayRotation", emptyList(), timeout)
        if (!value.isIntegralNumber || value.asInt(-1) !in 0..3) {
            throw HdcException("UITest did not return a valid display rotation.")
        }
        return value.asInt()
    }

    @Synchronized
    fun setDisplayRotation(rotation: Int, timeout: Duration) {
        readDeadlineNanos = System.nanoTime() + timeout.toNanos()
        rotationCall("Driver.setDisplayRotation", listOf(rotation), timeout)
    }

    private fun rotationCall(api: String, arguments: List<Any>, timeout: Duration): JsonNode =
        try { driverCall(api, arguments, timeout) } catch (_: EOFException) {
            // A mutation is never replayed after disconnect.
            throw HdcException("UITest closed the display-rotation connection.")
        }

    private fun hypium(method: String, receiver: String?, args: List<Any>, timeout: Duration): JsonNode = exchange(
        "callHypiumApi", mapOf("api" to method, "this" to receiver, "args" to args, "message_type" to "hypium"), timeout)

    private fun driverCall(api: String, arguments: List<Any>, timeout: Duration): JsonNode {
        val receiver = driverRef ?: hypium("Driver.create", null, emptyList(), timeout).takeIf(JsonNode::isTextual)?.asText()
            ?.takeIf(String::isNotBlank)?.also { driverRef = it } ?: throw HdcException("UITest returned no driver reference")
        return hypium(api, receiver, arguments, timeout)
    }

    /** Positive proof only. Never return a Component handle or a point that could be tapped later. */
    @Synchronized
    fun visibleId(id: String, width: Int, height: Int, timeout: Duration): IdLookup {
        readDeadlineNanos = System.nanoTime() + timeout.toNanos()
        val owned = mutableListOf<String>()
        fun remember(ref: JsonNode, type: String): String {
            val value = ref.textValue()?.takeIf { it.matches(Regex("$type#[0-9]{1,16}")) }
                ?: throw HdcException("UITest returned an invalid $type reference")
            owned.add(value)
            return value
        }
        try {
            val selector = remember(hypium("On.id", "On#seed", listOf(id), timeout), "On")
            try {
                val hits = driverCall("Driver.findComponents", listOf(selector), timeout)
                if (hits.isNull || hits.isArray && hits.isEmpty) return IdLookup.MISS
                if (!hits.isArray || hits.size() > 4096) throw HdcException("Invalid UITest component list")
                hits.forEach { remember(it, "Component") }
                if (hits.size() != 1) return IdLookup.AMBIGUOUS
                val component = owned.last()
                if (hypium("Component.getId", component, emptyList(), timeout).textValue() != id) return IdLookup.MISMATCH
                val bounds = hypium("Component.getBounds", component, emptyList(), timeout)
                fun edge(name: String) = bounds.path(name).takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt()
                val left = edge("left") ?: return IdLookup.OUTSIDE
                val top = edge("top") ?: return IdLookup.OUTSIDE
                val right = edge("right") ?: return IdLookup.OUTSIDE
                val bottom = edge("bottom") ?: return IdLookup.OUTSIDE
                if (edge("displayId") != 0 || left < 0 || top < 0 || right <= left || bottom <= top ||
                    right > width || bottom > height) return IdLookup.OUTSIDE
                return IdLookup.HIT
            } finally {
                // Never send references from a lost connection to a new daemon.
                if (connection != null) {
                    for (refs in owned.chunked(128)) {
                        if (!hypium("BackendObjectsCleaner", null, refs, timeout).isNull) {
                            throw HdcException("UITest did not confirm reference cleanup")
                        }
                    }
                }
            }
        } catch (error: Exception) {
            close()
            if (error is EOFException) throw HdcException("UITest closed the ID lookup connection", error)
            throw error
        }
    }

    private fun exchange(method: String, params: Map<String, Any?>, timeout: Duration): JsonNode {
        try {
            val socket = connection ?: Socket().also {
                connection = it
                it.connect(InetSocketAddress("127.0.0.1", port), remainingMillis())
                it.tcpNoDelay = true
                input = BufferedInputStream(object : FilterInputStream(it.getInputStream()) {
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        it.soTimeout = remainingMillis()
                        return super.read(bytes, offset, length)
                    }
                })
            }
            val id = (++sequence).toString()
            socket.getOutputStream().write(mapper.writeValueAsBytes(mapOf(
                "module" to "com.ohos.devicetest.hypiumApiHelper",
                "method" to method,
                "params" to params,
                "request_id" to id,
            )))
            val source = checkNotNull(input)
            val payload = receiveLayoutFrame(source)
            val result = mapper.readTree(payload)
            if (result == null || !result.isObject) throw HdcException("Invalid UITest layout RPC response")
            val responseId = result.get("request_id")
            if ((responseId != null && !responseId.isNull && responseId.asText() != id) ||
                result.get("exception")?.let { !it.isNull && !(it.isTextual && it.asText().isEmpty()) } == true
            ) throw HdcException("UITest layout RPC returned an error or a mismatched request ID")
            remainingMillis()
            return result.get("result") ?: throw HdcException("UITest RPC returned no result")
        } catch (error: Exception) {
            close()
            when (error) {
                is SocketTimeoutException -> throw HdcTimeoutException(timeout, "UITest layout RPC exceeded its read deadline")
                is EOFException -> throw error
                is ConnectException -> throw HdcException("Cannot connect to the configured UITest layout forward", error)
                is IOException -> throw HdcException("UITest layout RPC failed: ${error.message}", error)
                else -> throw error
            }
        }
    }

    private fun remainingMillis(): Int {
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Layout RPC interrupted")
        val nanos = readDeadlineNanos - System.nanoTime()
        if (nanos <= 0) throw SocketTimeoutException("Layout RPC deadline expired")
        return (nanos / 1_000_000).coerceAtLeast(1).toInt()
    }

    @Synchronized
    override fun close() {
        try { connection?.close() } catch (_: IOException) { /* Socket is no longer usable. */ }
        connection = null
        input = null
        driverRef = null
    }
}

internal enum class IdLookup { HIT, MISS, AMBIGUOUS, MISMATCH, OUTSIDE }

private const val MAX_FRAME = 8 * 1024 * 1024

/** The supported daemon can reply with a bare object or a big-endian length prefix. */
internal fun receiveLayoutFrame(input: BufferedInputStream): ByteArray {
    fun next(): Int = input.read().also { if (it < 0) throw EOFException("Incomplete UITest layout frame") }
    var first = next()
    while (first == 9 || first == 10 || first == 13 || first == 32) first = next()
    if (first != '{'.code) {
        val size = (first shl 24) or (next() shl 16) or (next() shl 8) or next()
        if (size !in 2..MAX_FRAME) throw IOException("Invalid UITest layout frame size")
        val frame = ByteArray(size)
        if (input.readNBytes(frame, 0, size) != size) throw EOFException("Incomplete UITest layout frame")
        return frame
    }
    val block = ByteArray(8192)
    val bytes = ByteArrayOutputStream(block.size)
    bytes.write(first)
    var depth = 1
    var quoted = false
    var escaped = false
    while (true) {
        // A single packet may contain the end of this object and the next reply.
        // Scan locally instead of synchronizing twice on every byte of a large tree.
        val room = minOf(block.size, MAX_FRAME - bytes.size())
        if (room == 0) throw IOException("UITest layout frame exceeds 8 MiB")
        input.mark(room)
        val count = input.read(block, 0, room)
        if (count <= 0) throw EOFException("Incomplete UITest layout frame")
        for (i in 0 until count) {
            val char = block[i].toInt()
            if (escaped) escaped = false
            else if (quoted && char == '\\'.code) escaped = true
            else if (char == '"'.code) quoted = !quoted
            else if (!quoted && char == '{'.code) depth++
            else if (!quoted && char == '}'.code && --depth == 0) {
                bytes.write(block, 0, i + 1)
                if (i + 1 != count) {
                    input.reset()
                    input.skipNBytes(i + 1L)
                }
                return bytes.toByteArray()
            }
        }
        bytes.write(block, 0, count)
    }
}
