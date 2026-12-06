package drupalpsr4.ide

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.options.BoundConfigurable
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.builder.toNullableProperty
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBFont
import drupalpsr4.core.TestsCleanup
import java.time.format.DateTimeFormatter

class ReapplyMappingsAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        Psr4Reconciler.getInstance(project).runNow("manual")
    }
}

class Psr4ToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val text = JBTextArea().apply {
            isEditable = false
            font = JBFont.create(java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12))
        }
        val changeLog = Psr4ChangeLog.getInstance(project)
        fun refresh() {
            text.text = render(project, changeLog.entries())
            text.caretPosition = text.document.length
        }

        val actions = DefaultActionGroup(
            ActionManager.getInstance().getAction("drupalpsr4.Reapply"),
            object : AnAction("Open Log File", "Open drupal-psr4.log with call stacks", AllIcons.Actions.MenuOpen), DumbAware {
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun actionPerformed(e: AnActionEvent) {
                    val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Psr4ChangeLog.logFile()) ?: return
                    OpenFileDescriptor(project, file).navigate(true)
                }
            },
            object : AnAction("Clear", "Clear this session's entries", AllIcons.Actions.GC), DumbAware {
                override fun getActionUpdateThread() = ActionUpdateThread.BGT
                override fun actionPerformed(e: AnActionEvent) = changeLog.clear()
            },
        )
        val panel = SimpleToolWindowPanel(true, true)
        val toolbar = ActionManager.getInstance().createActionToolbar("DrupalPsr4Log", actions, true)
        toolbar.targetComponent = panel
        panel.toolbar = toolbar.component
        panel.setContent(JBScrollPane(text))

        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        changeLog.addListener({ ApplicationManager.getApplication().invokeLater({ refresh() }, project.disposed) }, content)
        refresh()
    }

    private fun render(project: Project, entries: List<LogEntry>): String {
        val changeLog = Psr4ChangeLog.getInstance(project)
        val fileNote = if (changeLog.toFile) {
            "Call stacks are in ${Psr4ChangeLog.logFile()}\n"
        } else {
            "Writing to ${Psr4ChangeLog.logFile()} is off.\n"
        }
        val offNote = if (changeLog.toToolWindow) {
            ""
        } else {
            "Recording in this tool window is off (Settings → PHP → Drupal PSR-4 Mappings → Change Log).\n" +
                fileNote + (if (entries.isEmpty()) "" else "\n")
        }
        if (entries.isEmpty()) {
            return offNote.ifEmpty { "No root changes yet in this session.\nChanges to source/test roots are listed here. $fileNote" }
        }
        val time = DateTimeFormatter.ofPattern("HH:mm:ss")
        return buildString {
            append(offNote)
            for (e in entries) {
                append(e.time.format(time)).append("  ")
                append(
                    when (e.source) {
                        EntrySource.PLUGIN -> "PLUGIN    "
                        EntrySource.EXTERNAL -> "EXTERNAL  "
                        EntrySource.INFO -> "INFO      "
                        EntrySource.WARNING -> "WARNING   "
                    },
                )
                append(e.title)
                if (e.revertedCount > 0) append("  [reverted ${e.revertedCount}]")
                append('\n')
                e.lines.forEach { append("            ").append(it).append('\n') }
                if (e.trigger.isNotEmpty()) {
                    append("            Call stack (most specific frames):\n")
                    e.trigger.forEach { append("              at ").append(it).append('\n') }
                }
            }
        }
    }
}

class Psr4Configurable(private val project: Project) : BoundConfigurable("Drupal PSR-4 Mappings") {
    override fun createPanel() = panel {
        val s = Psr4Settings.getInstance(project).state
        lateinit var autoApply: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
        row {
            autoApply = checkBox("Reapply mappings automatically")
                .bindSelected(s::autoApply)
                .comment("After git operations, file changes, and whenever something else changes the roots.")
        }
        indent {
            row("Delay before reapplying:") {
                intTextField(Psr4Settings.REAPPLY_DELAY_RANGE)
                    .bindIntText(s::reapplyDelayMs)
                    .columns(6)
                    .gap(com.intellij.ui.dsl.builder.RightGap.SMALL)
                label("ms")
            }.enabledIf(autoApply.selected)
                .rowComment(
                    "Waits for further events, so that a burst of changes is handled in one run. " +
                        "Default ${Psr4Settings.DEFAULT_REAPPLY_DELAY_MS} ms.",
                )
        }
        group("Providers") {
            row { checkBox("Drupal extensions (src/ and tests/src/ of modules, themes, profiles)").bindSelected(s::drupalExtensions) }
            lateinit var core: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row { core = checkBox("Drupal core (lib/Drupal/* and tests/Drupal/*)").bindSelected(s::drupalCore) }
            indent {
                row { checkBox("Core recipe tests").bindSelected(s::drupalCoreRecipes) }.enabledIf(core.selected)
            }
            lateinit var composer: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row { composer = checkBox("composer.json files (not in vendor/, node_modules/, fixtures/)").bindSelected(s::composer) }
            indent {
                row { checkBox("Map autoload-dev as test roots").bindSelected(s::composerAutoloadDevAsTest) }.enabledIf(composer.selected)
                row { checkBox("Include PSR-0 entries").bindSelected(s::composerPsr0) }.enabledIf(composer.selected)
                row { checkBox("Include entries for the root namespace (empty prefix)").bindSelected(s::composerEmptyPrefix) }
                    .enabledIf(composer.selected)
            }
        }
        group("Cleanup of Other Roots") {
            row { checkBox("Remove roots in git-ignored directories").bindSelected(s::cleanupIgnored) }
            row { checkBox("Remove roots for directories that no longer exist").bindSelected(s::cleanupMissing) }
            row("Remove 'tests' roots mapped to the root namespace:") {
                comboBox(TestsCleanup.entries, textListCellRenderer { it?.label })
                    .bindItem(s::cleanupTests.toNullableProperty())
            }
        }
        group("Protected Roots") {
            row {
                textArea()
                    .rows(5)
                    .align(AlignX.FILL)
                    .bindText(
                        { s.protectedPaths.joinToString("\n") },
                        { v -> s.protectedPaths = v.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList() },
                    )
                    .comment("One directory per line, relative to the project directory. Roots on these directories are never changed or removed.")
            }
        }
        group("Change Log") {
            row {
                checkBox("Show changes in the PSR-4 Mappings tool window").bindSelected(s::logToToolWindow)
                    .comment("A list of this session's changes, with the most specific call stack frames.")
            }
            row {
                checkBox("Write changes to drupal-psr4.log").bindSelected(s::logToFile)
                    .comment("In the IDE log directory, with complete call stacks. If off, warnings go to the IDE's own log.")
            }
        }
    }

    override fun apply() {
        super.apply()
        Psr4Settings.getInstance(project).logSettings("settings changed", onlyIfChanged = true)
        Psr4ChangeLog.getInstance(project).settingsChanged()
        Psr4Reconciler.getInstance(project).runNow("settings changed")
    }
}
