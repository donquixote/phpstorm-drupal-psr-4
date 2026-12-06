package io.github.donquixote.drupalpsr4.ide

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.edtWriteAction
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.wm.ToolWindowManager
import io.github.donquixote.drupalpsr4.ide.Psr4Settings.ReapplyMode
import io.github.donquixote.drupalpsr4.core.Change
import io.github.donquixote.drupalpsr4.core.FileSystemAccess
import io.github.donquixote.drupalpsr4.core.IgnoreProbe
import io.github.donquixote.drupalpsr4.core.Plan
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

    /** The open notification that asks whether to apply the mappings, see [ReapplyMode.ASK]. */
    @Volatile
    internal var confirmation: Notification? = null
        private set

    /** Schedules a run, unless automatic reapplying is off. */
    fun request(reason: String) {
        if (Psr4Settings.getInstance(project).state.reapply == ReapplyMode.NEVER) return
        reasons += reason
        requests.tryEmit(Unit)
    }

    /**
     * Runs now, without the delay. A [manual] run applies its changes whatever the reapply mode is; otherwise the
     * run follows the mode, like an automatic run.
     */
    fun runNow(reason: String, manual: Boolean = true) {
        reasons += reason
        if (manual) pausedUntil = 0
        cs.launch {
            try {
                run(manual)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                LOG.warn("Reconciling PSR-4 roots failed", e)
                log(EntrySource.WARNING, "Reapplying failed: ${e.message}", emptyList())
            }
        }
    }

    /** Applies the mappings now, and from now on after every change. Called from the confirmation notification. */
    fun confirm() {
        setMode(ReapplyMode.ALWAYS)
        runNow("confirmed in the notification")
    }

    /** Turns automatic reapplying off for this project. Called from the confirmation notification. */
    fun decline() {
        setMode(ReapplyMode.NEVER)
    }

    private fun setMode(mode: ReapplyMode) {
        confirmation?.expire()
        confirmation = null
        val settings = Psr4Settings.getInstance(project)
        settings.state.reapply = mode
        settings.logSettings("answer to the confirmation", onlyIfChanged = true)
    }

    /** Lists the changes that a run would make, without applying them, and opens the tool window. */
    fun preview() {
        cs.launch {
            mutex.withLock {
                val (plan, repoCount) = plan() ?: return@withLock
                if (plan.changes.isEmpty()) {
                    log(
                        EntrySource.INFO, "Mappings are up to date",
                        listOf("${plan.desired.size} mappings from $repoCount git repositories."),
                    )
                } else {
                    log(EntrySource.INFO, "Proposed ${count(plan.changes.size)}, not applied yet", plan.changes.map { describe(it) })
                }
            }
            ApplicationManager.getApplication().invokeLater(
                { ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.activate(null) },
                project.disposed,
            )
        }
    }

    /** Runs the providers and the planner. Returns null if the git repositories are not loaded yet. */
    private suspend fun plan(): Pair<Plan, Int>? {
        if (GitRepositoryManager.getInstance(project).repositories.isEmpty() &&
            ProjectLevelVcsManager.getInstance(project).hasActiveVcss()
        ) {
            return null
        }
        val git = withContext(Dispatchers.IO) { GitTrackedFiles.load(project) }
        git.failures.forEach { warnOnce(it) }
        val ctx = ProviderContext(git.tree, FileSystemAccess, Psr4Settings.getInstance(project).rules())
        val actual = readAction { ProjectRoots.read(project) }
        val probe = IgnoreProbe { dirs -> GitTrackedFiles.probeUnignored(project, git.tree, dirs) }
        val plan = withContext(Dispatchers.IO) { Planner.plan(actual, ctx, probe = probe) }
        plan.warnings.forEach { warnOnce(it) }
        return plan to git.tree.repos.size
    }

    /** Runs once and waits for the result; for tests. */
    internal suspend fun runOnce(manual: Boolean) = run(manual)

    private suspend fun run(manual: Boolean) = mutex.withLock {
        val why = generateSequence { reasons.poll() }.distinct().toList().joinToString(", ").ifEmpty { "requested" }
        val mode = Psr4Settings.getInstance(project).state.reapply
        if (!manual && (mode == ReapplyMode.NEVER || System.currentTimeMillis() < pausedUntil)) return@withLock

        val planned = plan()
        if (planned == null) {
            // Repositories are not loaded yet; the mapping listener triggers another run.
            if (manual) log(EntrySource.INFO, "Git repositories are not loaded yet; try again shortly.", emptyList())
            return@withLock
        }
        val (plan, repoCount) = planned

        if (plan.changes.isEmpty()) {
            if (manual) {
                log(
                    EntrySource.INFO, "Mappings are up to date ($why)",
                    listOf("${plan.desired.size} mappings from $repoCount git repositories."),
                )
            }
            return@withLock
        }

        if (!manual && mode == ReapplyMode.ASK) {
            askOnce(plan.changes.size)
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

    /** Shows the confirmation notification, unless one is still open in this session. */
    private fun askOnce(changeCount: Int) {
        if (confirmation?.isExpired == false) return
        val notification = NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP)
            .createNotification(
                "Drupal PSR-4 Mappings",
                "The plugin would make ${count(changeCount)} to the directory mappings of this project. " +
                    "It does not change anything until you agree.",
                NotificationType.INFORMATION,
            )
            .addAction(NotificationAction.createSimpleExpiring("Apply and keep up to date") { confirm() })
            .addAction(NotificationAction.createSimple("Show changes") { preview() })
            .addAction(NotificationAction.createSimpleExpiring("Not in this project") { decline() })
        confirmation = notification
        log(
            EntrySource.INFO, "Waiting for confirmation (${count(changeCount)})",
            listOf("Automatic reapplying is set to 'ask first'; the notification lets you apply or decline."),
        )
        notification.notify(project)
    }

    private fun count(n: Int) = if (n == 1) "1 change" else "$n changes"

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
        const val NOTIFICATION_GROUP = "Drupal PSR-4 Mappings"
        const val TOOL_WINDOW_ID = "PSR-4 Mappings"

        fun getInstance(project: Project): Psr4Reconciler = project.getService(Psr4Reconciler::class.java)
    }
}
