package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import io.github.donquixote.drupalpsr4.core.RootSpec
import java.time.LocalDateTime

/**
 * Keeps a snapshot of the source/test roots and logs every change made by something other than this plugin,
 * with the call stack that made it.
 */
@Service(Service.Level.PROJECT)
class Psr4RootsMonitor(private val project: Project) {
    private var snapshot: Set<RootSpec>? = null

    /** Takes the initial snapshot. Requires read access. */
    fun takeSnapshot() {
        val now = ProjectRoots.read(project).map { it.spec }.toSet()
        synchronized(this) { if (snapshot == null) snapshot = now }
    }

    /** Called from the roots listener, inside the write action that changed the roots. */
    fun onRootsChanged() {
        if (project.isDisposed) return
        val now = ProjectRoots.read(project).map { it.spec }.toSet()
        val before = synchronized(this) { snapshot.also { snapshot = now } } ?: return
        val added = now - before
        val removed = before - now
        if (added.isEmpty() && removed.isEmpty()) return
        val reconciler = Psr4Reconciler.getInstance(project)
        if (reconciler.applying) return
        val changeLog = Psr4ChangeLog.getInstance(project)
        if (!changeLog.isRecording) {
            reconciler.request("roots changed externally")
            return
        }

        val stack = Throwable().stackTrace
        val trigger = likelyTrigger(stack)
        val lines = removed.sortedBy { it.path }.map { "- ${ProjectRoots.display(project, it)}" } +
            added.sortedBy { it.path }.map { "+ ${ProjectRoots.display(project, it)}" }
        changeLog.add(
            LogEntry(
                LocalDateTime.now(), EntrySource.EXTERNAL,
                "Roots changed by ${trigger.firstOrNull()?.let(::shortFrame) ?: "unknown"} " +
                    "(${removed.size} removed, ${added.size} added) " +
                    "[composer sync: ${ComposerSyncState.describe(project)}]",
                lines, added, removed, trigger,
            ),
            fullStack = if (changeLog.toFile) {
                "Thread: ${Thread.currentThread().name}\n" + stack.joinToString("\n") { "at $it" }
            } else {
                null
            },
        )
        reconciler.request("roots changed externally")
    }

    companion object {
        /** Frames from these packages are plumbing, not the code that decided to change roots. */
        private val PLUMBING = listOf(
            "java.", "javax.", "jdk.", "sun.", "kotlin.", "kotlinx.",
            "io.github.donquixote.drupalpsr4.ide.Psr4RootsMonitor", "io.github.donquixote.drupalpsr4.ide.Psr4RootsListener", "com.intellij.platform.locking.",
            "com.intellij.util.", "com.intellij.openapi.application.", "com.intellij.openapi.progress.",
            "com.intellij.openapi.roots.", "com.intellij.openapi.module.", "com.intellij.workspaceModel.",
            "com.intellij.platform.workspace.", "com.intellij.platform.backend.workspace.",
            "com.intellij.platform.ide.bootstrap.", "com.intellij.ide.IdeEventQueue", "com.intellij.openapi.vfs.",
            "com.intellij.platform.diagnostic.", "com.intellij.concurrency.", "com.intellij.openapi.command.",
            "com.intellij.platform.util.coroutines.", "com.intellij.ide.plugins.", "com.intellij.serviceContainer.",
            "com.intellij.platform.instanceContainer.",
        )

        /**
         * The project model notifies roots listeners from inside the commit that changed the roots. Frames above
         * the first frame of that machinery are other listeners handling the same event (for example
         * `PolyContextDiscoveryInfo$1.rootsChanged`), so they are not the code that changed the roots.
         */
        private val ROOTS_DISPATCH = listOf("com.intellij.openapi.roots.", "com.intellij.workspaceModel.")

        fun likelyTrigger(stack: Array<StackTraceElement>): List<String> = stack.asSequence()
            .drop(stack.indexOfFirst { f -> ROOTS_DISPATCH.any { f.className.startsWith(it) } }.coerceAtLeast(0))
            .filter { f -> PLUMBING.none { f.className.startsWith(it) } }
            .map { it.toString() }
            .distinct()
            .take(8)
            .toList()

        /** `com.jetbrains.php.roots.Foo$bar$1.invokeSuspend(Foo.kt:12)` → `Foo$bar$1.invokeSuspend`. */
        fun shortFrame(frame: String): String {
            val method = frame.substringBefore('(')
            val parts = method.split('.')
            return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else method
        }

        fun getInstance(project: Project): Psr4RootsMonitor = project.getService(Psr4RootsMonitor::class.java)
    }
}
