package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ContentEntry
import com.intellij.openapi.roots.ModifiableRootModel
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.SourceFolder
import com.intellij.openapi.vfs.VfsUtilCore
import io.github.donquixote.drupalpsr4.core.ActualRoot
import io.github.donquixote.drupalpsr4.core.Change
import io.github.donquixote.drupalpsr4.core.RootKind
import io.github.donquixote.drupalpsr4.core.RootSpec
import io.github.donquixote.drupalpsr4.core.isAncestorOrSelf
import io.github.donquixote.drupalpsr4.core.normalizePath
import io.github.donquixote.drupalpsr4.core.normalizePrefix
import org.jetbrains.jps.model.java.JavaSourceRootType

/** Reads and modifies source/test roots in the project model. */
object ProjectRoots {

    /** All source and test roots. Requires read access. */
    fun read(project: Project): List<ActualRoot> = ModuleManager.getInstance(project).modules.flatMap { module ->
        ModuleRootManager.getInstance(module).contentEntries.flatMap { entry ->
            entry.sourceFolders.mapNotNull { folder -> spec(folder)?.let { ActualRoot(it, module.name) } }
        }
    }

    private fun kind(folder: SourceFolder): RootKind? = when (folder.rootType) {
        JavaSourceRootType.SOURCE -> RootKind.SOURCE
        JavaSourceRootType.TEST_SOURCE -> RootKind.TEST
        else -> null
    }

    private fun spec(folder: SourceFolder): RootSpec? {
        val kind = kind(folder) ?: return null
        return RootSpec(urlPath(folder.url), normalizePrefix(folder.packagePrefix), kind)
    }

    private fun urlPath(url: String) = normalizePath(VfsUtilCore.urlToPath(url))

    /**
     * Applies [changes] in one commit per module. Requires a write action.
     *
     * @return problems that prevented individual changes.
     */
    fun apply(project: Project, changes: List<Change>): List<String> {
        val problems = mutableListOf<String>()
        val models = LinkedHashMap<Module, ModifiableRootModel>()
        fun model(module: Module) = models.getOrPut(module) { ModuleRootManager.getInstance(module).modifiableModel }
        val moduleManager = ModuleManager.getInstance(project)

        fun find(actual: ActualRoot): Pair<ContentEntry, SourceFolder>? {
            val module = moduleManager.findModuleByName(actual.module) ?: return null
            for (entry in model(module).contentEntries) {
                for (folder in entry.sourceFolders) {
                    if (spec(folder) == actual.spec) return entry to folder
                }
            }
            return null
        }

        fun add(spec: RootSpec): Boolean {
            // The innermost content entry that contains the directory.
            val candidates = moduleManager.modules.flatMap { m ->
                ModuleRootManager.getInstance(m).contentEntries.map { m to urlPath(it.url) }
            }.filter { (_, contentPath) -> isAncestorOrSelf(contentPath, spec.path) }
            val (module, contentPath) = candidates.maxByOrNull { it.second.length } ?: return false
            val entry = model(module).contentEntries.firstOrNull { urlPath(it.url) == contentPath } ?: return false
            val folder = entry.addSourceFolder(VfsUtilCore.pathToUrl(spec.path), spec.kind == RootKind.TEST)
            folder.packagePrefix = spec.prefix
            return true
        }

        for (change in changes) {
            when (change) {
                is Change.Remove -> {
                    val (entry, folder) = find(change.actual)
                        ?: run { problems += "Root to remove no longer exists: ${change.actual.spec}"; null }
                        ?: continue
                    entry.removeSourceFolder(folder)
                }
                is Change.Update -> {
                    val (entry, folder) = find(change.actual)
                        ?: run { problems += "Root to update no longer exists: ${change.actual.spec}"; null }
                        ?: continue
                    if (change.actual.spec.kind == change.root.spec.kind) {
                        folder.packagePrefix = change.root.spec.prefix
                    } else {
                        entry.removeSourceFolder(folder)
                        entry.addSourceFolder(folder.url, change.root.spec.kind == RootKind.TEST)
                            .packagePrefix = change.root.spec.prefix
                    }
                }
                is Change.Add -> if (!add(change.root.spec)) {
                    problems += "No content root contains ${change.root.spec.path}"
                }
            }
        }
        for (model in models.values) {
            if (model.isChanged) model.commit() else model.dispose()
        }
        return problems
    }

    /** [path] relative to the project directory, for display. */
    fun display(project: Project, path: String): String {
        val base = project.basePath?.let(::normalizePath) ?: return path
        return when {
            path == base -> "."
            path.startsWith("$base/") -> path.substring(base.length + 1)
            else -> path
        }
    }

    fun display(project: Project, spec: RootSpec): String =
        "${display(project, spec.path)} → ${spec.prefix.ifEmpty { "(root namespace)" }}" +
            if (spec.kind == RootKind.TEST) " [test]" else ""
}
