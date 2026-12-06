package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.application.edtWriteAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import io.github.donquixote.drupalpsr4.core.Change
import io.github.donquixote.drupalpsr4.core.FileSystemAccess
import io.github.donquixote.drupalpsr4.core.IgnoreProbe
import io.github.donquixote.drupalpsr4.core.Planner
import io.github.donquixote.drupalpsr4.core.ProviderContext
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentLinkedQueue

/** Computes the desired roots and applies the difference. Requests are batched with a short delay. */
@Service(Service.Level.PROJECT)
class Psr4Reconciler(private val project: Project, private val cs: CoroutineScope) {

    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val reasons = ConcurrentLinkedQueue<String>()
    private val mutex = Mutex()
    private val reportedWarnings = HashSet<String>()
    private val recentApplies = ArrayDeque<Long>()

    /** True while the plugin itself commits root changes; read by [Psr4RootsMonitor]. */
    @Volatile
    var applying: Boolean = false
        private set

    @Volatile
    private var pausedUntil: Long = 0

    init {
        @OptIn(FlowPreview::class)
        cs.launch {
            // The delay is read for every request, so a changed setting applies right away.
            requests.debounce { Psr4Settings.getInstance(project).reapplyDelayMs() }.collect {
                try {
                    run(manual = false)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LOG.warn("Reconciling PSR-4 roots failed", e)
                }
            }
        }
    }

    /** Schedules a run, unless automatic reapplying is off. */
    fun request(reason: String) {
        if (!Psr4Settings.getInstance(project).state.autoApply) return
        reasons += reason
        requests.tryEmit(Unit)
    }

    /** Runs now, even if automatic reapplying is off. */
    fun runNow(reason: String) {
        reasons += reason
        pausedUntil = 0
        cs.launch {
            try {
                run(manual = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Reconciling PSR-4 roots failed", e)
                log(EntrySource.WARNING, "Reapplying failed: ${e.message}", emptyList())
            }
        }
    }

    private suspend fun run(manual: Boolean) = mutex.withLock {
        val why = generateSequence { reasons.poll() }.distinct().toList().joinToString(", ").ifEmpty { "requested" }
        val settings = Psr4Settings.getInstance(project)
        if (!manual && (!settings.state.autoApply || System.currentTimeMillis() < pausedUntil)) return@withLock

        if (GitRepositoryManager.getInstance(project).repositories.isEmpty() &&
            ProjectLevelVcsManager.getInstance(project).hasActiveVcss()
        ) {
            // Repositories are not loaded yet; the mapping listener triggers another run.
            if (manual) log(EntrySource.INFO, "Git repositories are not loaded yet; try again shortly.", emptyList())
            return@withLock
        }

        val git = withContext(Dispatchers.IO) { GitTrackedFiles.load(project) }
        git.failures.forEach { warnOnce(it) }
        val ctx = ProviderContext(git.tree, FileSystemAccess, settings.rules())
        val actual = readAction { ProjectRoots.read(project) }
        val probe = IgnoreProbe { dirs -> GitTrackedFiles.probeUnignored(project, git.tree, dirs) }
        val plan = withContext(Dispatchers.IO) { Planner.plan(actual, ctx, probe = probe) }
        plan.warnings.forEach { warnOnce(it) }

        if (plan.changes.isEmpty()) {
            if (manual) {
                log(
                    EntrySource.INFO, "Mappings are up to date ($why)",
                    listOf("${plan.desired.size} mappings from ${git.tree.repos.size} git repositories."),
                )
            }
            return@withLock
        }

        val problems = edtWriteAction {
            applying = true
            try {
                ProjectRoots.apply(project, plan.changes)
            } finally {
                applying = false
            }
        }

        val lines = plan.changes.map { describe(it) } + problems.map { "! $it" }
        log(EntrySource.PLUGIN, "Applied ${plan.changes.size} change(s) ($why)", lines)
        val removed = plan.changes.mapNotNull {
            when (it) {
                is Change.Remove -> it.actual.spec
                is Change.Update -> it.actual.spec
                else -> null
            }
        }
        val added = plan.changes.mapNotNull {
            when (it) {
                is Change.Add -> it.root.spec
                is Change.Update -> it.root.spec
                else -> null
            }
        }
        Psr4ChangeLog.getInstance(project).markReverted(removed, added)

        if (!manual) guardAgainstLoops()
    }

    /** Stops automatic runs for a while if the plugin keeps fighting with another feature. */
    private fun guardAgainstLoops() {
        val now = System.currentTimeMillis()
        recentApplies.addLast(now)
        while (recentApplies.isNotEmpty() && recentApplies.first() < now - LOOP_WINDOW_MS) recentApplies.removeFirst()
        if (recentApplies.size >= LOOP_MAX_APPLIES) {
            recentApplies.clear()
            pausedUntil = now + LOOP_PAUSE_MS
            log(
                EntrySource.WARNING,
                "Paused automatic reapplying for ${LOOP_PAUSE_MS / 60_000} minutes",
                listOf(
                    "The mappings were changed back $LOOP_MAX_APPLIES times within ${LOOP_WINDOW_MS / 1000}s.",
                    "Another feature seems to keep changing them; see the external changes above.",
                ),
            )
        }
    }

    private fun describe(change: Change): String = when (change) {
        is Change.Add -> "+ ${ProjectRoots.display(project, change.root.spec)}   (${change.root.provider}: ${change.root.reason})"
        is Change.Update -> "~ ${ProjectRoots.display(project, change.actual.spec)}  ⇒  " +
            "${ProjectRoots.display(project, change.root.spec)}   (${change.root.provider}: ${change.root.reason})"
        is Change.Remove -> "- ${ProjectRoots.display(project, change.actual.spec)}   (${change.reason})"
    }

    private fun warnOnce(message: String) {
        if (synchronized(reportedWarnings) { reportedWarnings.add(message) }) {
            log(EntrySource.WARNING, message, emptyList())
        }
    }

    private fun log(source: EntrySource, title: String, lines: List<String>) {
        Psr4ChangeLog.getInstance(project).add(LogEntry(LocalDateTime.now(), source, title, lines))
    }

    companion object {
        private val LOG = logger<Psr4Reconciler>()
        private const val LOOP_WINDOW_MS = 60_000L
        private const val LOOP_MAX_APPLIES = 8
        private const val LOOP_PAUSE_MS = 10 * 60_000L

        fun getInstance(project: Project): Psr4Reconciler = project.getService(Psr4Reconciler::class.java)
    }
}
