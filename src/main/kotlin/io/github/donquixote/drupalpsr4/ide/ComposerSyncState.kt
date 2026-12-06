package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project

/**
 * Reads PhpStorm's *Settings → PHP → Composer → Synchronize IDE settings with composer.json* option, for the log.
 *
 * The option lives in `ComposerDataService`, which the PHP plugin marks as internal and deprecated. It is looked up
 * by name so that the plugin keeps working if the class moves; any failure gives `unknown`.
 */
object ComposerSyncState {
    private val LOG = logger<ComposerSyncState>()
    private const val SERVICE = "com.jetbrains.php.composer.ComposerDataService"

    fun describe(project: Project): String = try {
        val cls = Class.forName(SERVICE, true, ComposerSyncState::class.java.classLoader)
        val service = cls.getMethod("getInstance", Project::class.java).invoke(null, project)
        when (val state = cls.getMethod("getSynchronizationState").invoke(service)?.toString()) {
            "SYNCHRONIZE" -> "on"
            "DONT_SYNCHRONIZE" -> "off"
            // PhpStorm has not asked yet; it only synchronizes in state SYNCHRONIZE.
            "NOT_INITIALIZED" -> "not set (off)"
            null -> "unknown"
            else -> state
        }
    } catch (e: Exception) {
        LOG.debug("Cannot read the composer synchronization state", e)
        "unknown"
    } catch (e: LinkageError) {
        LOG.debug("Cannot read the composer synchronization state", e)
        "unknown"
    }
}
