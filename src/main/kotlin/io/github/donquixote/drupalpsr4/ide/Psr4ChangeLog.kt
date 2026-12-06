package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.util.EventDispatcher
import io.github.donquixote.drupalpsr4.core.RootSpec
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.EventListener
import java.util.concurrent.CopyOnWriteArrayList

enum class EntrySource { PLUGIN, EXTERNAL, INFO, WARNING }

class LogEntry(
    val time: LocalDateTime,
    val source: EntrySource,
    val title: String,
    val lines: List<String>,
    /** Root changes of an external entry: roots added and removed. */
    val added: Set<RootSpec> = emptySet(),
    val removed: Set<RootSpec> = emptySet(),
    /** Frames that most likely identify the trigger (external changes only). */
    val trigger: List<String> = emptyList(),
) {
    @Volatile
    var revertedCount: Int = 0
}

/** Session log of root changes, shown in the tool window and written to `drupal-psr4.log`. */
@Service(Service.Level.PROJECT)
class Psr4ChangeLog(private val project: Project) {
    fun interface Listener : EventListener {
        fun changed()
    }

    private val entries = CopyOnWriteArrayList<LogEntry>()
    private val dispatcher = EventDispatcher.create(Listener::class.java)

    fun entries(): List<LogEntry> = entries

    fun addListener(listener: Listener, parent: com.intellij.openapi.Disposable) =
        dispatcher.addListener(listener, parent)

    fun clear() {
        entries.clear()
        dispatcher.multicaster.changed()
    }

    private val settings get() = Psr4Settings.getInstance(project).state

    /** Whether entries are kept for the tool window (setting *logToToolWindow*). */
    val toToolWindow: Boolean get() = settings.logToToolWindow

    /** Whether entries are written to [logFile] (setting *logToFile*). */
    val toFile: Boolean get() = settings.logToFile

    /** Whether entries are recorded anywhere; callers can skip preparing an entry otherwise. */
    val isRecording: Boolean get() = toToolWindow || toFile

    /** Records [entry] where the settings allow. [fullStack] is only used for the log file. */
    fun add(entry: LogEntry, fullStack: String? = null) {
        if (toFile) {
            writeToFile(entry, fullStack)
        } else if (entry.source == EntrySource.WARNING) {
            // Warnings must not get lost when the plugin's own log file is off.
            LOG.warn("[${project.name}] ${entry.title}")
        }
        if (toToolWindow) {
            entries += entry
            while (entries.size > MAX_ENTRIES) entries.removeAt(0)
            dispatcher.multicaster.changed()
        }
    }

    /** Lets the tool window show whether it is recording, after the settings changed. */
    fun settingsChanged() = dispatcher.multicaster.changed()

    /**
     * Marks recent external entries as reverted when the plugin removed a root they added,
     * or re-added a root they removed.
     */
    fun markReverted(pluginRemoved: Collection<RootSpec>, pluginAdded: Collection<RootSpec>) {
        val cutoff = LocalDateTime.now().minusMinutes(2)
        var changed = false
        for (e in entries.reversed()) {
            if (e.source != EntrySource.EXTERNAL || e.time.isBefore(cutoff)) continue
            val n = pluginRemoved.count { it in e.added } + pluginAdded.count { it in e.removed }
            if (n > 0) {
                e.revertedCount += n
                changed = true
            }
        }
        if (changed) dispatcher.multicaster.changed()
    }

    private fun writeToFile(entry: LogEntry, fullStack: String?) {
        val text = buildString {
            append(entry.time.format(TIME)).append(" [").append(project.name).append("] ")
            append(entry.source.name).append(": ").append(entry.title).append('\n')
            entry.lines.forEach { append("    ").append(it).append('\n') }
            if (fullStack != null) {
                append("    Stack trace:\n")
                fullStack.lineSequence().filter { it.isNotBlank() }.forEach { append("      ").append(it).append('\n') }
            }
        }
        try {
            synchronized(FILE_LOCK) {
                val file = logFile()
                if (Files.exists(file) && Files.size(file) > MAX_FILE_BYTES) {
                    Files.move(file, file.resolveSibling("$FILE_NAME.1"), StandardCopyOption.REPLACE_EXISTING)
                }
                Files.writeString(file, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            }
        } catch (e: Exception) {
            LOG.warn("Cannot write ${logFile()}", e)
        }
    }

    companion object {
        private val LOG = logger<Psr4ChangeLog>()
        private const val MAX_ENTRIES = 500
        private const val MAX_FILE_BYTES = 5L * 1024 * 1024
        private const val FILE_NAME = "drupal-psr4.log"
        private val FILE_LOCK = Any()
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

        fun logFile(): Path = PathManager.getLogDir().resolve(FILE_NAME)

        fun getInstance(project: Project): Psr4ChangeLog = project.getService(Psr4ChangeLog::class.java)
    }
}
