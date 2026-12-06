package io.github.donquixote.drupalpsr4.core

/**
 * The files git would track in one repository: tracked files plus untracked files that are not ignored.
 *
 * @param root absolute path of the working tree root.
 * @param relativeFiles paths relative to [root], as printed by `git ls-files`.
 *   Entries ending in `/` (untracked nested repositories) are skipped: their content is unknown.
 */
class TrackedRepo(root: String, relativeFiles: Collection<String>) {
    val root: String = normalizePath(root)
    val files: Set<String>
    /** Relative directories that contain at least one file; `""` is the root itself. */
    val dirs: Set<String>
    private val children: Map<String, Set<String>>
    /** Relative paths of untracked, non-ignored nested repositories (listed by git as `dir/`). */
    val opaqueDirs: Set<String>

    init {
        val f = HashSet<String>(relativeFiles.size * 2)
        val d = HashSet<String>()
        val o = HashSet<String>()
        d.add("")
        for (raw in relativeFiles) {
            if (raw.endsWith("/")) o.add(raw.trimEnd('/'))
            if (raw.isEmpty() || raw.endsWith("/")) continue
            f.add(raw)
            var idx = raw.lastIndexOf('/')
            while (idx > 0) {
                val dir = raw.substring(0, idx)
                if (!d.add(dir)) break
                idx = dir.lastIndexOf('/')
            }
        }
        val c = HashMap<String, MutableSet<String>>()
        for (dir in d) {
            if (dir.isEmpty()) continue
            val slash = dir.lastIndexOf('/')
            val parent = if (slash < 0) "" else dir.substring(0, slash)
            c.getOrPut(parent) { HashSet() }.add(dir.substring(slash + 1))
        }
        files = f
        dirs = d
        opaqueDirs = o
        children = c
    }

    fun relative(path: String): String? = when {
        path == root -> ""
        path.startsWith("$root/") -> path.substring(root.length + 1)
        else -> null
    }

    fun absolute(rel: String): String = if (rel.isEmpty()) root else "$root/$rel"

    /** Names of tracked subdirectories of the relative directory [rel]. */
    fun childDirs(rel: String): Set<String> = children[rel].orEmpty()
}

/** All registered repositories. Nested repositories take precedence over the repositories around them. */
class TrackedTree(repos: List<TrackedRepo>) {
    val repos: List<TrackedRepo> = repos.sortedByDescending { it.root.length }

    /** The innermost repository containing [path], or null if no repository does. */
    fun repoFor(path: String): TrackedRepo? = repos.firstOrNull { it.relative(path) != null }

    /**
     * True if [path] is a directory with tracked content, false if it is inside a repository but has none
     * (ignored or empty), null if it is outside all repositories.
     */
    fun isTrackedDir(path: String): Boolean? {
        val repo = repoFor(path) ?: return null
        return repo.relative(path)!! in repo.dirs
    }

    /**
     * Why [path] has no tracked content, for a path where [isTrackedDir] is false: either it is inside an
     * untracked nested git repository that is not registered in the IDE, or it is git-ignored or empty.
     */
    fun untrackedReason(path: String): String {
        val repo = repoFor(path) ?: return "outside all git repositories"
        val rel = repo.relative(path)!!
        val nested = repo.opaqueDirs.firstOrNull { rel == it || rel.startsWith("$it/") }
        return if (nested != null) {
            "inside nested git repository ${repo.absolute(nested)}, which is not registered in the IDE"
        } else {
            "git-ignored"
        }
    }

    /** True if [path] is inside an untracked nested git repository that is not registered. */
    fun isInOpaqueDir(path: String): Boolean {
        val repo = repoFor(path) ?: return false
        val rel = repo.relative(path)!!
        return repo.opaqueDirs.any { rel == it || rel.startsWith("$it/") }
    }

    fun isTrackedFile(path: String): Boolean {
        val repo = repoFor(path) ?: return false
        return repo.relative(path)!! in repo.files
    }

    /** Absolute names of tracked subdirectories of [path]. */
    fun childDirs(path: String): Set<String> {
        val repo = repoFor(path) ?: return emptySet()
        return repo.childDirs(repo.relative(path)!!)
    }

    /**
     * Tracked files whose own repository is the innermost one containing them, as (repo, relative path).
     * Files of an outer repository that lie inside a nested registered repository are skipped.
     */
    fun files(): Sequence<Pair<TrackedRepo, String>> = repos.asSequence().flatMap { repo ->
        val nested = repos.filter { it !== repo && it.root.startsWith(repo.root + "/") }
        repo.files.asSequence()
            .filter { rel -> nested.isEmpty() || nested.none { isAncestorOrSelf(it.root, repo.absolute(rel)) } }
            .map { repo to it }
    }
}
