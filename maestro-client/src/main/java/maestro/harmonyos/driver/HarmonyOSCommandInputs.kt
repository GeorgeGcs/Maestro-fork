package maestro.harmonyos.driver

import maestro.KeyCode
import maestro.Point
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** Shared input checks for offline inspection and execution. They never open a device. */
object HarmonyOSCommandInputs {
    @JvmSynthetic
    fun launchArgument(key: String, value: Any): List<String> {
        requireIdentifier(key, "Launch argument name")
        return when (value) {
            is String -> {
                require('\u0000' !in value && !value.startsWith('-')) {
                    "aa string launch arguments cannot contain NUL or start with '-'"
                }
                if (value.isEmpty()) listOf("--psn", key) else listOf("--ps", key, value)
            }
            is Boolean -> listOf("--pb", key, value.toString())
            is Byte, is Short, is Int, is Long -> {
                val number = (value as Number).toLong()
                require(number in 0..Int.MAX_VALUE.toLong()) { "aa integer launch arguments must be between 0 and ${Int.MAX_VALUE}" }
                listOf("--pi", key, number.toString())
            }
            else -> unsupported("launch arguments of type ${value.javaClass.simpleName}")
        }
    }

    @JvmSynthetic
    fun checkEraseCount(charactersToErase: Int) {
        require(charactersToErase in 0..10000) { "eraseText requires a count between 0 and 10000" }
    }

    @JvmSynthetic
    fun checkSwipeDuration(durationMs: Long) {
        require(durationMs > 0) { "Swipe duration must be positive" }
    }

    @JvmSynthetic
    fun checkSwipeEndpoints(start: Point, end: Point) {
        require(start != end) { "Swipe endpoints must differ" }
    }

    @JvmSynthetic
    fun keyEvent(code: KeyCode): String = when (code) {
        KeyCode.BACK -> "Back"
        KeyCode.HOME -> "Home"
        KeyCode.POWER -> "Power"
        // https://github.com/openharmony/docs/blob/master/en/application-dev/reference/apis-input-kit/js-apis-keycode.md
        KeyCode.ENTER -> "2054"
        KeyCode.BACKSPACE -> "2055"
        KeyCode.TAB -> "2049"
        KeyCode.ESCAPE -> "2070"
        KeyCode.VOLUME_UP -> "16"
        KeyCode.VOLUME_DOWN -> "17"
        else -> unsupported("pressKey ${code.description}")
    }

    val permissionName = Regex("ohos[.]permission[.][A-Z][A-Z0-9_]*")
    val permissionValues: List<String> = java.util.List.of("allow", "deny")

    @JvmSynthetic
    fun permission(permissions: Map<String, String>): Map.Entry<String, String> {
        val permission = permissions.entries.singleOrNull()
            ?: unsupported("changing multiple permissions at once")
        if (!permission.key.matches(permissionName) || permission.value !in permissionValues) {
            unsupported("permissions other than an explicit HarmonyOS permission with allow or deny")
        }
        return permission
    }

    @JvmSynthetic
    fun openLinkArguments(link: String, autoVerify: Boolean, browser: Boolean): List<String> {
        if (autoVerify) unsupported("openLink autoVerify")
        val uri = try { URI(link) } catch (_: URISyntaxException) {
            throw IllegalArgumentException("openLink requires a valid absolute URI.")
        }
        require(uri.isAbsolute && link.length <= 4096 && link.none(Char::isISOControl)) {
            "openLink requires a valid absolute URI of at most 4096 characters."
        }
        val web = uri.scheme.equals("http", true) || uri.scheme.equals("https", true)
        require(!browser || web) { "openLink browser mode requires an HTTP or HTTPS URL." }
        if (web) require(uri.host != null) { "openLink HTTP and HTTPS URLs require a host." }
        return listOf("aa", "start") + (if (web) listOf("-A", "ohos.want.action.viewData") else emptyList()) +
            listOf("-U", uri.toASCIIString())
    }

    @JvmSynthetic
    fun checkMediaCount(count: Int) {
        require(count <= 32) { "addMedia supports at most 32 files per command." }
    }

    @JvmSynthetic
    fun mediaCandidates(files: List<Path>): List<Pair<Path, Long>> {
        checkMediaCount(files.size)
        val supported = setOf("png", "jpg", "jpeg", "gif", "webp", "heic", "mp4", "mov")
        val candidates = files.map { source ->
            val name = source.fileName?.toString().orEmpty()
            require(name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,180}")) &&
                name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) in supported) {
                "addMedia requires a supported image/video file with a simple filename."
            }
            require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) { "addMedia requires an existing local file." }
            source.toAbsolutePath().normalize() to Files.size(source)
        }
        require(candidates.all { (_, size) -> size in 1..(128L * 1024 * 1024) } &&
            candidates.sumOf { it.second } <= 128L * 1024 * 1024) { "addMedia input must be nonempty and total at most 128 MiB." }
        require(candidates.map { it.first.fileName.toString().lowercase(java.util.Locale.ROOT) }.distinct().size == candidates.size) {
            "addMedia filenames must be distinct."
        }
        return candidates
    }

    internal fun unsupported(operation: String): Nothing =
        throw UnsupportedOperationException("HarmonyOS driver does not support $operation yet")
}
