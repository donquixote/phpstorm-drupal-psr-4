package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import io.github.donquixote.drupalpsr4.core.TrackedRepo
import io.github.donquixote.drupalpsr4.core.TrackedTree
import git4idea.commands.Git
import git4idea.commands.GitCommand
import git4idea.commands.GitLineHandler
import git4idea.repo.GitRepositoryManager

/** Lists the files git would track in each git repository registered in the project. */
object GitTrackedFiles {
    private val LOG = logger<GitTrackedFiles>()

    class Result(val tree: TrackedTree, val failures: List<String>)

    /** Runs git; must not be called on the EDT. */
    fun load(
        project: Project,
        roots: List<VirtualFile> = GitRepositoryManager.getInstance(project).repositories.map { it.root },
    ): Result {
        val failures = mutableListOf<String>()
        val repos = roots.mapNotNull { root ->
            val handler = GitLineHandler(project, root, GitCommand.LS_FILES)
            handler.setSilent(true)
            handler.setStdoutSuppressed(true)
            handler.addParameters("-z", "--cached", "--others", "--exclude-standard")
            val result = Git.getInstance().runCommand(handler)
            if (!result.success()) {
                // An unknown repository is skipped, never treated as empty: that would mark everything as ignored.
                val msg = "git ls-files failed in ${root.path}: ${result.errorOutputAsJoinedString}"
                LOG.warn(msg)
                failures += msg
                null
            } else {
                val files = result.output.joinToString("\n").split('\u0000').map { it.trim('\n') }
                TrackedRepo(root.path, files)
            }
        }
        return Result(TrackedTree(repos), failures)
    }

    /** Name of the imaginary file whose ignore status stands for its directory. */
    private const val PROBE_FILE = "drupal-psr4-probe.php"

    /**
     * The directories in [dirs] in which a new file would not be git-ignored, or null if git failed.
     * Runs git; must not be called on the EDT.
     */
    fun probeUnignored(project: Project, tree: TrackedTree, dirs: Collection<String>): Set<String>? {
        val result = HashSet<String>()
        val byRepo = dirs.groupBy { tree.repoFor(it) }
        for ((repo, repoDirs) in byRepo) {
            if (repo == null) continue
            val root = LocalFileSystem.getInstance().findFileByPath(repo.root) ?: return null
            for (chunk in repoDirs.chunked(200)) {
                val probes = chunk.associateBy { "${repo.relative(it)!!}/$PROBE_FILE".removePrefix("/") }
                val handler = GitLineHandler(project, root, GitCommand.CHECK_IGNORE)
                handler.setSilent(true)
                handler.setStdoutSuppressed(true)
                handler.addParameters("--")
                handler.addParameters(probes.keys.toList())
                val r = Git.getInstance().runCommand(handler)
                // Exit code 1 means that none of the paths is ignored.
                if (r.exitCode != 0 && r.exitCode != 1) {
                    LOG.warn("git check-ignore failed in ${repo.root}: ${r.errorOutputAsJoinedString}")
                    return null
                }
                val ignored = r.output.map { it.trim() }.toSet()
                probes.forEach { (probe, dir) -> if (probe !in ignored) result += dir }
            }
        }
        return result
    }
}
