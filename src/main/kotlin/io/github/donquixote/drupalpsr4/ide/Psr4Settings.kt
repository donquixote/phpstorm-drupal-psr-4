package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import io.github.donquixote.drupalpsr4.core.RulesSettings
import io.github.donquixote.drupalpsr4.core.TestsCleanup
import io.github.donquixote.drupalpsr4.core.joinPath
import java.time.LocalDateTime

/** Per-project settings, stored in `.idea/drupalPsr4.xml`. */
@Service(Service.Level.PROJECT)
@State(name = "DrupalPsr4Settings", storages = [Storage("drupalPsr4.xml")])
class Psr4Settings(private val project: Project) : PersistentStateComponent<Psr4Settings.State> {

    /** Whether automatic runs apply their changes. Manual runs always apply them. */
    enum class ReapplyMode(val label: String) {
        /** Automatic runs don't change anything; they ask once per session, with a notification, instead. */
        ASK("ask first"),
        ALWAYS("on"),
        NEVER("off"),
    }

    class State {
        /** New projects start with [ReapplyMode.ASK], so that installing the plugin changes nothing unasked. */
        var reapply: ReapplyMode = ReapplyMode.ASK
        /** How long automatic runs wait for further events, so that a burst of changes is handled in one run. */
        var reapplyDelayMs: Int = DEFAULT_REAPPLY_DELAY_MS
        var drupalExtensions: Boolean = true
        var drupalCore: Boolean = true
        var drupalCoreRecipes: Boolean = true
        var composer: Boolean = true
        var composerAutoloadDevAsTest: Boolean = true
        var composerPsr0: Boolean = true
        var composerEmptyPrefix: Boolean = false
        var cleanupIgnored: Boolean = true
        var cleanupTests: TestsCleanup = TestsCleanup.DRUPAL_EXTENSIONS
        var cleanupMissing: Boolean = true
        /** Paths relative to the project directory (or absolute), one root each. */
        var protectedPaths: MutableList<String> = mutableListOf()
        /** Record changes in the session list of the *PSR-4 Mappings* tool window. */
        var logToToolWindow: Boolean = true
        /** Write changes, with call stacks, to `drupal-psr4.log` in the IDE log directory. */
        var logToFile: Boolean = true
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        this.state = state
    }

    fun rules(): RulesSettings {
        val s = state
        val base = project.basePath
        return RulesSettings(
            drupalExtensions = s.drupalExtensions,
            drupalCore = s.drupalCore,
            drupalCoreRecipes = s.drupalCoreRecipes,
            composer = s.composer,
            composerAutoloadDevAsTest = s.composerAutoloadDevAsTest,
            composerPsr0 = s.composerPsr0,
            composerEmptyPrefix = s.composerEmptyPrefix,
            cleanupIgnored = s.cleanupIgnored,
            cleanupTests = s.cleanupTests,
            cleanupMissing = s.cleanupMissing,
            protectedPaths = s.protectedPaths.map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { p ->
                when {
                    p.startsWith("/") || Regex("^[A-Za-z]:[/\\\\]").containsMatchIn(p) -> joinPath(p, "")
                    base != null -> joinPath(base, p)
                    else -> null
                }
            }.toSet(),
        )
    }

    /** The lines of the last settings entry written to the change log. */
    @Volatile
    private var lastLogged: List<String>? = null

    /**
     * Writes the settings, and PhpStorm's composer sync option, to the change log, so that later entries can be
     * read in context. With [onlyIfChanged], nothing is written if they match the last entry.
     */
    fun logSettings(reason: String, onlyIfChanged: Boolean = false) {
        val lines = describe(state) + "PhpStorm composer sync: ${ComposerSyncState.describe(project)}"
        if (onlyIfChanged && lines == lastLogged) return
        lastLogged = lines
        Psr4ChangeLog.getInstance(project).add(LogEntry(LocalDateTime.now(), EntrySource.INFO, "Settings ($reason)", lines))
    }

    /** The delay of automatic runs, limited to [REAPPLY_DELAY_RANGE] in case the stored value was edited by hand. */
    fun reapplyDelayMs(): Long = state.reapplyDelayMs.coerceIn(REAPPLY_DELAY_RANGE).toLong()

    companion object {
        const val DEFAULT_REAPPLY_DELAY_MS = 1500
        val REAPPLY_DELAY_RANGE = 0..60_000

        fun getInstance(project: Project): Psr4Settings = project.getService(Psr4Settings::class.java)

        private fun onOff(b: Boolean) = if (b) "on" else "off"

        /** The plugin's settings as log lines. */
        fun describe(s: State): List<String> = listOf(
            "Reapply automatically: ${s.reapply.label} (delay ${s.reapplyDelayMs.coerceIn(REAPPLY_DELAY_RANGE)} ms)",
            "Providers: Drupal extensions ${onOff(s.drupalExtensions)}; " +
                "Drupal core ${onOff(s.drupalCore)} (recipe tests ${onOff(s.drupalCoreRecipes)}); " +
                "composer.json ${onOff(s.composer)} (autoload-dev as test ${onOff(s.composerAutoloadDevAsTest)}, " +
                "PSR-0 ${onOff(s.composerPsr0)}, root namespace ${onOff(s.composerEmptyPrefix)})",
            "Cleanup: git-ignored ${onOff(s.cleanupIgnored)}; missing directories ${onOff(s.cleanupMissing)}; " +
                "'tests' directories mapped to the root namespace: ${s.cleanupTests.label}",
            "Protected mappings: " +
                s.protectedPaths.map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("none") }.joinToString(", "),
            "Change log: tool window ${onOff(s.logToToolWindow)}; log file ${onOff(s.logToFile)}",
        )
    }
}
