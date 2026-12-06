package io.github.donquixote.drupalpsr4.core

/** Whether a root is a source root or a test source root. */
enum class RootKind { SOURCE, TEST }

/**
 * A namespace root: a directory mapped to a namespace prefix.
 *
 * [path] is absolute, uses `/` separators and has no trailing slash.
 * [prefix] is normalized with [normalizePrefix].
 */
data class RootSpec(val path: String, val prefix: String, val kind: RootKind) {
    override fun toString(): String =
        "$path [${kind.name.lowercase()}] ${prefix.ifEmpty { "(root namespace)" }}"
}

/**
 * A root that a provider wants to exist.
 *
 * [implied] roots are already covered by an ancestor root with a matching prefix. They are not added,
 * but an existing root on that directory with a different prefix or kind is corrected.
 */
data class DesiredRoot(val spec: RootSpec, val provider: String, val reason: String, val implied: Boolean = false)

/** A root that currently exists in the project model. */
data class ActualRoot(val spec: RootSpec, val module: String)

/** Rule settings, independent of the IDE. */
data class RulesSettings(
    val drupalExtensions: Boolean = true,
    val drupalCore: Boolean = true,
    val drupalCoreRecipes: Boolean = true,
    val composer: Boolean = true,
    val composerAutoloadDevAsTest: Boolean = true,
    val composerPsr0: Boolean = true,
    val composerEmptyPrefix: Boolean = false,
    val cleanupIgnored: Boolean = true,
    val cleanupTests: TestsCleanup = TestsCleanup.DRUPAL_EXTENSIONS,
    val cleanupMissing: Boolean = true,
    /** Absolute paths of roots that are never changed or removed. */
    val protectedPaths: Set<String> = emptySet(),
)

enum class TestsCleanup(val label: String) {
    OFF("Off"),
    DRUPAL_EXTENSIONS("Only inside Drupal extensions"),
    ALL("Everywhere"),
}

/** Read access to the file system, abstracted for tests. */
interface FileAccess {
    fun readText(path: String): String?
    fun isDirectory(path: String): Boolean
}

object FileSystemAccess : FileAccess {
    override fun readText(path: String): String? = try {
        java.io.File(path).takeIf { it.isFile && it.length() < 4_000_000 }?.readText()
    } catch (_: java.io.IOException) {
        null
    }

    override fun isDirectory(path: String): Boolean = java.io.File(path).isDirectory
}

/** Mirrors Drupal's ExtensionDiscovery::PHP_FUNCTION_PATTERN (bytes 0x80-0xff become any non-ASCII char). */
private val PHP_LABEL = Regex("^[a-zA-Z_\\u0080-\\uFFFF][a-zA-Z0-9_\\u0080-\\uFFFF]*$")

fun isValidPhpLabel(s: String): Boolean = PHP_LABEL.matches(s)

/** Strips a leading backslash and ensures a trailing backslash (except for the root namespace). */
fun normalizePrefix(prefix: String): String {
    val p = prefix.trim().trim('\\')
    return if (p.isEmpty()) "" else "$p\\"
}

/** Normalizes a path to `/` separators without a trailing slash, resolving `.` and `..`. */
fun normalizePath(path: String): String {
    val unified = path.replace('\\', '/')
    val absolute = unified.startsWith("/")
    val out = ArrayDeque<String>()
    for (seg in unified.split('/')) {
        when (seg) {
            "", "." -> {}
            ".." -> if (out.isNotEmpty() && out.last() != "..") out.removeLast() else if (!absolute) out.addLast("..")
            else -> out.addLast(seg)
        }
    }
    val joined = out.joinToString("/")
    // Keep Windows drive paths ("C:/x") as they are; prefix "/" for Unix absolute paths.
    return if (absolute) "/$joined" else joined
}

fun joinPath(base: String, rel: String): String = normalizePath(if (rel.isEmpty()) base else "$base/$rel")

fun isAncestorOrSelf(ancestor: String, path: String): Boolean =
    path == ancestor || path.startsWith(if (ancestor.endsWith("/")) ancestor else "$ancestor/")
