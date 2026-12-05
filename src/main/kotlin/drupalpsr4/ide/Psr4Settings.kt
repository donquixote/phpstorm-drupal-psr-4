package drupalpsr4.ide

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import drupalpsr4.core.RulesSettings
import drupalpsr4.core.TestsCleanup
import drupalpsr4.core.joinPath

/** Per-project settings, stored in `.idea/drupalPsr4.xml`. */
@Service(Service.Level.PROJECT)
@State(name = "DrupalPsr4Settings", storages = [Storage("drupalPsr4.xml")])
class Psr4Settings(private val project: Project) : PersistentStateComponent<Psr4Settings.State> {

    class State {
        var autoApply: Boolean = true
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

    companion object {
        fun getInstance(project: Project): Psr4Settings = project.getService(Psr4Settings::class.java)
    }
}
