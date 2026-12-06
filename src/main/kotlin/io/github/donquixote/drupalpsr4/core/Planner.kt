package io.github.donquixote.drupalpsr4.core

sealed interface Change {
    data class Add(val root: DesiredRoot) : Change
    data class Update(val actual: ActualRoot, val root: DesiredRoot) : Change
    data class Remove(val actual: ActualRoot, val reason: String) : Change
}

data class Plan(
    val changes: List<Change>,
    val warnings: List<String>,
    val desired: List<DesiredRoot>,
)

object Planner {
    fun desiredRoots(ctx: ProviderContext, providers: List<RootProvider> = ALL_PROVIDERS): Pair<List<DesiredRoot>, List<String>> {
        val byPath = LinkedHashMap<String, DesiredRoot>()
        val warnings = mutableListOf<String>()
        for (provider in providers) {
            if (!provider.isEnabled(ctx.settings)) continue
            for (root in provider.provide(ctx).map { it.copy(provider = provider.id) }) {
                val existing = byPath[root.spec.path]
                when {
                    existing == null -> byPath[root.spec.path] = root
                    // Same namespace, only source vs. test differs: keep the first without a warning.
                    existing.spec.prefix != root.spec.prefix -> warnings +=
                        "Conflict for ${root.spec.path}: ${existing.provider} wants '${existing.spec.prefix}' " +
                        "(${existing.spec.kind.name.lowercase()}), ${root.provider} wants '${root.spec.prefix}' " +
                        "(${root.spec.kind.name.lowercase()}) from ${root.reason}. Keeping the first."
                }
            }
        }
        return markImplied(byPath) to warnings
    }

    /** Marks roots whose nearest ancestor root (same kind) already maps them to the same namespace. */
    private fun markImplied(byPath: Map<String, DesiredRoot>): List<DesiredRoot> = byPath.values.map { root ->
        var parent = root.spec.path.substringBeforeLast('/', "")
        var rel = root.spec.path.substringAfterLast('/')
        while (parent.isNotEmpty()) {
            val ancestor = byPath[parent]
            if (ancestor != null) {
                val implied = ancestor.spec.kind == root.spec.kind &&
                    ancestor.spec.prefix.isNotEmpty() &&
                    ancestor.spec.prefix + rel.replace('/', '\\') + "\\" == root.spec.prefix
                return@map if (implied) root.copy(implied = true) else root
            }
            rel = parent.substringAfterLast('/') + "/" + rel
            parent = parent.substringBeforeLast('/', "")
        }
        root
    }

    /**
     * Plans the changes. Directories without listed files (empty, or with only ignored files) are resolved
     * with [probe] in a second pass; without a probe they count as ignored.
     */
    fun plan(
        actual: List<ActualRoot>,
        ctx: ProviderContext,
        providers: List<RootProvider> = ALL_PROVIDERS,
        probe: IgnoreProbe? = null,
    ): Plan {
        val first = planOnce(actual, ctx, providers)
        if (probe == null || ctx.probeRequests.isEmpty()) return first
        val questions = ctx.probeRequests.toList()
        val answer = probe.unignored(questions)
        val next = if (answer == null) ctx.withProbeResults(emptySet(), questions.toSet())
        else ctx.withProbeResults(answer, emptySet())
        if (answer != null && answer.isEmpty()) return first
        return planOnce(actual, next, providers)
    }

    private fun planOnce(actual: List<ActualRoot>, ctx: ProviderContext, providers: List<RootProvider>): Plan {
        val (desired, providerWarnings) = desiredRoots(ctx, providers)
        val warnings = providerWarnings.toMutableList()
        val settings = ctx.settings
        val desiredByPath = desired.associateBy { it.spec.path }
        val actualByPath = actual.groupBy { it.spec.path }
        val changes = mutableListOf<Change>()

        // Corrections and additions.
        for (root in desired) {
            val existing = actualByPath[root.spec.path].orEmpty()
            when {
                existing.any { it.spec == root.spec } -> {}
                existing.isEmpty() && root.implied -> {}
                root.spec.path in settings.protectedPaths -> {
                    if (existing.isEmpty()) changes += Change.Add(root)
                    else warnings += "Protected root ${existing.first().spec} differs from ${root.spec} (${root.reason})."
                }
                existing.isEmpty() -> changes += Change.Add(root)
                else -> changes += Change.Update(existing.first(), root)
            }
        }

        // Cleanup of roots no provider produces.
        val extensionDirs = if (settings.cleanupTests == TestsCleanup.DRUPAL_EXTENSIONS) {
            DrupalExtensions.find(ctx.tree, ctx.files).map { it.dir }
        } else emptyList()
        for (root in actual) {
            val path = root.spec.path
            if (path in desiredByPath || path in settings.protectedPaths) continue
            val reason = cleanupReason(root, ctx, extensionDirs) ?: continue
            changes += Change.Remove(root, reason)
        }
        return Plan(changes, warnings, desired)
    }

    private fun cleanupReason(root: ActualRoot, ctx: ProviderContext, extensionDirs: List<String>): String? {
        val s = ctx.settings
        val path = root.spec.path
        if (s.cleanupMissing && !ctx.files.isDirectory(path)) return "directory does not exist"
        if (s.cleanupIgnored && ctx.isUnignoredDir(path) == false) return ctx.tree.untrackedReason(path)
        if (root.spec.prefix.isEmpty() && path.substringAfterLast('/') == "tests") {
            when (s.cleanupTests) {
                TestsCleanup.OFF -> {}
                TestsCleanup.ALL -> return "'tests' directory mapped to the root namespace"
                TestsCleanup.DRUPAL_EXTENSIONS ->
                    extensionDirs.firstOrNull { isAncestorOrSelf(it, path) }?.let {
                        return "'tests' directory mapped to the root namespace inside Drupal extension $it"
                    }
            }
        }
        return null
    }
}
