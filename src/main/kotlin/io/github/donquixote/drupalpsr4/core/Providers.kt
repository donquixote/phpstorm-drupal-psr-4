package io.github.donquixote.drupalpsr4.core

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

class ProviderContext(
    val tree: TrackedTree,
    val files: FileAccess,
    val settings: RulesSettings,
    /** Directories without listed files in which a new file would not be git-ignored (see [IgnoreProbe]). */
    val unignoredDirs: Set<String> = emptySet(),
    /** Directories whose ignore status could not be determined. */
    val unknownDirs: Set<String> = emptySet(),
) {
    /** Directories without listed files that the rules asked about: the questions for [IgnoreProbe]. */
    val probeRequests: MutableSet<String> = LinkedHashSet()

    /**
     * True if git would track a new file in the existing directory [path]: it contains tracked or untracked,
     * non-ignored files, or it has none but a new file would not be ignored. Null if unknown, or outside all
     * repositories. Directories without listed files are recorded in [probeRequests].
     */
    fun isUnignoredDir(path: String): Boolean? {
        when (tree.isTrackedDir(path)) {
            null -> return null
            true -> return true
            false -> {}
        }
        if (path in unignoredDirs) return true
        if (path in unknownDirs) return null
        // Inside an untracked nested clone the outer repository cannot answer; such clones do not count.
        if (!tree.isInOpaqueDir(path)) probeRequests += path
        return false
    }

    fun withProbeResults(unignored: Set<String>, unknown: Set<String>) =
        ProviderContext(tree, files, settings, unignoredDirs + unignored, unknownDirs + unknown)
}

/** Asks git whether a new file in each directory would be ignored. */
fun interface IgnoreProbe {
    /** The directories in which a new file would not be ignored, or null if git could not answer. */
    fun unignored(dirs: Collection<String>): Set<String>?
}

/** Produces desired roots from tracked files. */
interface RootProvider {
    val id: String
    fun isEnabled(settings: RulesSettings): Boolean
    fun provide(ctx: ProviderContext): List<DesiredRoot>
}

val ALL_PROVIDERS: List<RootProvider> = listOf(DrupalExtensionProvider, DrupalCoreProvider, ComposerProvider)

// ---------------------------------------------------------------------------------------------------------------
// Drupal extensions
// ---------------------------------------------------------------------------------------------------------------

data class DrupalExtension(val name: String, val dir: String, val type: String)

object DrupalExtensions {
    /** Directory names that Drupal's RecursiveExtensionFilterCallback skips, plus the default ignore list. */
    private val SKIPPED_DIRS = setOf(
        "src", "lib", "vendor", "assets", "css", "files", "images", "js", "misc", "templates", "includes",
        "fixtures", "Drupal", "node_modules", "bower_components",
    )
    private val TYPE_LINE = Regex("""(?m)^type\s*:\s*['"]?(\w+)""")
    private const val SUFFIX = ".info.yml"

    fun find(tree: TrackedTree, files: FileAccess): List<DrupalExtension> = tree.files()
        .filter { (_, rel) -> rel.endsWith(SUFFIX) }
        .mapNotNull { (repo, rel) ->
            val slash = rel.lastIndexOf('/')
            val name = rel.substring(slash + 1).removeSuffix(SUFFIX)
            val dirRel = if (slash < 0) "" else rel.substring(0, slash)
            if (!isValidPhpLabel(name) || isInSkippedDir(dirRel)) return@mapNotNull null
            val text = files.readText(repo.absolute(rel)) ?: return@mapNotNull null
            val type = TYPE_LINE.find(text)?.groupValues?.get(1) ?: return@mapNotNull null
            DrupalExtension(name, repo.absolute(dirRel), type)
        }
        .toList()

    internal fun isInSkippedDir(dirRel: String): Boolean {
        if (dirRel.isEmpty()) return false
        val segments = dirRel.split('/')
        return segments.withIndex().any { (i, seg) ->
            seg.startsWith(".") || seg in SKIPPED_DIRS ||
                (seg == "config" && segments.getOrNull(i - 1) != "modules")
        }
    }
}

object DrupalExtensionProvider : RootProvider {
    override val id = "Drupal extensions"
    override fun isEnabled(settings: RulesSettings) = settings.drupalExtensions

    override fun provide(ctx: ProviderContext): List<DesiredRoot> =
        DrupalExtensions.find(ctx.tree, ctx.files).sortedBy { it.dir }.flatMap { ext ->
            val why = "${ext.type} '${ext.name}' (${ext.dir}/${ext.name}.info.yml)"
            listOfNotNull(
                trackedRoot(ctx, "${ext.dir}/src", "Drupal\\${ext.name}\\", RootKind.SOURCE, why),
                trackedRoot(ctx, "${ext.dir}/tests/src", "Drupal\\Tests\\${ext.name}\\", RootKind.TEST, why),
            )
        }
}

// ---------------------------------------------------------------------------------------------------------------
// Drupal core
// ---------------------------------------------------------------------------------------------------------------

object DrupalCoreProvider : RootProvider {
    override val id = "Drupal core"
    override fun isEnabled(settings: RulesSettings) = settings.drupalCore

    private val NAMESPACE_DECL = Regex("""(?m)^\s*namespace\s+[A-Za-z_\\]""")
    private val CLASS_DRUPAL = Regex("""(?m)^\s*(?:(?:final|abstract|readonly)\s+)*class\s+Drupal\b""")

    fun isDrupalClassFile(text: String): Boolean =
        !NAMESPACE_DECL.containsMatchIn(text) && CLASS_DRUPAL.containsMatchIn(text)

    /** Absolute paths of Drupal core directories: those with a tracked `lib/Drupal.php` declaring `\Drupal`. */
    fun findCoreDirs(tree: TrackedTree, files: FileAccess): List<String> = tree.files()
        .filter { (_, rel) -> rel == "lib/Drupal.php" || rel.endsWith("/lib/Drupal.php") }
        .filter { (repo, rel) -> files.readText(repo.absolute(rel))?.let(::isDrupalClassFile) == true }
        .map { (repo, rel) -> repo.absolute(rel.removeSuffix("lib/Drupal.php").removeSuffix("/")) }
        .sorted()
        .toList()

    override fun provide(ctx: ProviderContext): List<DesiredRoot> = findCoreDirs(ctx.tree, ctx.files).flatMap { core ->
        val why = "Drupal core ($core/lib/Drupal.php)"
        val result = mutableListOf<DesiredRoot>()
        for (x in ctx.tree.childDirs("$core/lib/Drupal").sorted()) {
            if (isValidPhpLabel(x)) {
                trackedRoot(ctx, "$core/lib/Drupal/$x", "Drupal\\$x\\", RootKind.SOURCE, why)?.let(result::add)
            }
        }
        for (x in ctx.tree.childDirs("$core/tests/Drupal").sorted()) {
            if (isValidPhpLabel(x)) {
                trackedRoot(ctx, "$core/tests/Drupal/$x", "Drupal\\$x\\", RootKind.TEST, why)?.let(result::add)
            }
        }
        if (ctx.settings.drupalCoreRecipes) {
            for (r in ctx.tree.childDirs("$core/recipes").sorted()) {
                if (isValidPhpLabel(r) && ctx.tree.isTrackedFile("$core/recipes/$r/recipe.yml")) {
                    trackedRoot(
                        ctx, "$core/recipes/$r/tests/src/Functional",
                        "Drupal\\FunctionalTests\\Recipe\\Core\\$r\\", RootKind.TEST, "core recipe '$r'",
                    )?.let(result::add)
                }
            }
        }
        result
    }
}

// ---------------------------------------------------------------------------------------------------------------
// composer.json
// ---------------------------------------------------------------------------------------------------------------

object ComposerProvider : RootProvider {
    override val id = "composer.json"
    override fun isEnabled(settings: RulesSettings) = settings.composer

    private val SKIPPED_DIRS = setOf("vendor", "node_modules", "fixtures")

    override fun provide(ctx: ProviderContext): List<DesiredRoot> = ctx.tree.files()
        .filter { (_, rel) -> rel == "composer.json" || rel.endsWith("/composer.json") }
        .filter { (_, rel) -> rel.split('/').dropLast(1).none { it in SKIPPED_DIRS || it.startsWith(".") } }
        .map { (repo, rel) -> repo.absolute(rel) }
        .sorted()
        .flatMap { file -> fromComposerJson(ctx, file) }
        .toList()

    private fun fromComposerJson(ctx: ProviderContext, file: String): List<DesiredRoot> {
        val text = ctx.files.readText(file) ?: return emptyList()
        val json = try {
            JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val dir = file.removeSuffix("/composer.json")
        val result = mutableListOf<DesiredRoot>()
        for ((section, kind) in listOf(
            "autoload" to RootKind.SOURCE,
            "autoload-dev" to if (ctx.settings.composerAutoloadDevAsTest) RootKind.TEST else RootKind.SOURCE,
        )) {
            val autoload = json.objectOrNull(section) ?: continue
            for ((prefix, paths) in autoload.objectOrNull("psr-4").entries()) {
                val ns = normalizePrefix(prefix)
                if (ns.isEmpty() && !ctx.settings.composerEmptyPrefix) continue
                for (p in paths.stringList()) {
                    trackedRoot(ctx, joinPath(dir, p), ns, kind, "$file $section.psr-4")?.let(result::add)
                }
            }
            if (!ctx.settings.composerPsr0) continue
            for ((prefix, paths) in autoload.objectOrNull("psr-0").entries()) {
                // PEAR-style prefixes ("Foo_") cannot be expressed as a namespace root.
                if (prefix.isNotEmpty() && !prefix.endsWith("\\")) continue
                val ns = normalizePrefix(prefix)
                if (ns.isEmpty() && !ctx.settings.composerEmptyPrefix) continue
                val sub = ns.trimEnd('\\').replace('\\', '/')
                for (p in paths.stringList()) {
                    trackedRoot(ctx, joinPath(joinPath(dir, p), sub), ns, kind, "$file $section.psr-0")
                        ?.let(result::add)
                }
            }
        }
        return result
    }

    private fun JsonObject.objectOrNull(key: String): JsonObject? =
        get(key)?.takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject?.entries(): Set<Map.Entry<String, JsonElement>> = this?.entrySet().orEmpty()

    private fun JsonElement.stringList(): List<String> = when {
        isJsonPrimitive && asJsonPrimitive.isString -> listOf(asString)
        isJsonArray -> asJsonArray.filter { it.isJsonPrimitive && it.asJsonPrimitive.isString }.map { it.asString }
        else -> emptyList()
    }
}

// ---------------------------------------------------------------------------------------------------------------

/** A desired root for [path], if it is an existing directory where git would track new files. */
private fun trackedRoot(ctx: ProviderContext, path: String, prefix: String, kind: RootKind, why: String): DesiredRoot? {
    val p = normalizePath(path)
    if (!ctx.files.isDirectory(p) || ctx.isUnignoredDir(p) != true) return null
    return DesiredRoot(RootSpec(p, normalizePrefix(prefix), kind), "", why)
}
