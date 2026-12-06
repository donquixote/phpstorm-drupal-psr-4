package io.github.donquixote.drupalpsr4.ide

import com.intellij.dvcs.repo.VcsRepositoryMappingListener
import com.intellij.openapi.application.readAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootEvent
import com.intellij.openapi.roots.ModuleRootListener
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileContentChangeEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFilePropertyChangeEvent
import io.github.donquixote.drupalpsr4.core.isAncestorOrSelf
import io.github.donquixote.drupalpsr4.core.normalizePath
import git4idea.repo.GitRepository
import git4idea.repo.GitRepositoryChangeListener
import git4idea.repo.GitRepositoryManager

class Psr4StartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        readAction { Psr4RootsMonitor.getInstance(project).takeSnapshot() }
        Psr4Settings.getInstance(project).logSettings("project opened")
        Psr4Reconciler.getInstance(project).request("project opened")
    }
}

class Psr4RootsListener(private val project: Project) : ModuleRootListener {
    override fun rootsChanged(event: ModuleRootEvent) {
        Psr4RootsMonitor.getInstance(project).onRootsChanged()
    }
}

class Psr4GitListener(private val project: Project) : GitRepositoryChangeListener {
    override fun repositoryChanged(repository: GitRepository) {
        Psr4Reconciler.getInstance(project).request("git change in ${repository.root.name}")
    }
}

class Psr4VcsMappingListener(private val project: Project) : VcsRepositoryMappingListener {
    override fun mappingChanged() {
        Psr4Reconciler.getInstance(project).request("git repositories loaded or changed")
    }
}

/** Reacts to added, removed, moved or renamed files, and to edits of files that affect the rules. */
class Psr4FileListener(private val project: Project) : BulkFileListener {
    override fun after(events: List<VFileEvent>) {
        if (project.isDisposed) return
        val roots = buildList {
            project.basePath?.let { add(normalizePath(it)) }
            GitRepositoryManager.getInstance(project).repositories.forEach { add(normalizePath(it.root.path)) }
        }
        if (roots.isEmpty()) return
        val relevant = events.firstOrNull { e -> isRelevant(e) && roots.any { isAncestorOrSelf(it, e.path) } }
        if (relevant != null) {
            Psr4Reconciler.getInstance(project).request("file change: ${relevant.path.substringAfterLast('/')}")
        }
    }

    private fun isRelevant(e: VFileEvent): Boolean {
        val path = e.path
        if ("/.idea/" in path) return false
        if ("/.git/" in path) return path.endsWith("/.git/info/exclude")
        val name = path.substringAfterLast('/')
        return when (e) {
            is VFileContentChangeEvent -> name in WATCHED_NAMES || name.endsWith(".info.yml") || name == "recipe.yml"
            is VFilePropertyChangeEvent -> e.isRename
            else -> true // create, delete, move, copy
        }
    }

    private companion object {
        val WATCHED_NAMES = setOf("composer.json", ".gitignore", "Drupal.php")
    }
}
