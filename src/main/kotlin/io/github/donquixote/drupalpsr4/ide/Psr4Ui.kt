package io.github.donquixote.drupalpsr4.ide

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
import com.intellij.ui.dsl.builder.bind
import com.intellij.ui.dsl.builder.bindIntText
import com.intellij.ui.dsl.builder.bindItem
import com.intellij.ui.dsl.builder.columns
import com.intellij.ui.dsl.builder.bindSelected
import com.intellij.ui.dsl.builder.bindText
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.dsl.builder.rows
import com.intellij.ui.dsl.builder.selected
import com.intellij.ui.dsl.builder.toNullableProperty
import com.intellij.ui.layout.not
import com.intellij.ui.dsl.listCellRenderer.textListCellRenderer
import com.intellij.util.ui.JBFont
import io.github.donquixote.drupalpsr4.core.TestsCleanup
import io.github.donquixote.drupalpsr4.ide.Psr4Settings.ReapplyMode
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
    /** Joins the parts of a description with line breaks; comments on the settings page render simple HTML. */
    private fun lines(vararg parts: String) = parts.joinToString("<br>")

    override fun createPanel() = panel {
        val s = Psr4Settings.getInstance(project).state
        row {
            comment(
                lines(
                    "This plugin maps directories to PHP namespaces, following the PSR-4 standard. " +
                        "PhpStorm stores each mapping as a source or test folder with a namespace prefix, " +
                        "which you can see under Settings → Directories.",
                    "The plugin only maps code that git would track: " +
                        "files that are committed, and new files that git does not ignore.",
                ),
            )
        }
        lateinit var never: com.intellij.ui.dsl.builder.Cell<javax.swing.JRadioButton>
        buttonsGroup("Reapply mappings automatically:") {
            row { radioButton("Ask first", ReapplyMode.ASK) }
            row { radioButton("Yes", ReapplyMode.ALWAYS) }
            row { never = radioButton("No", ReapplyMode.NEVER) }
            row {
                comment(
                    lines(
                        "The plugin can reapply its mappings after git operations, after file changes, " +
                            "and whenever something else changes the mappings.",
                        "With Ask first, the plugin does not change anything on its own. " +
                            "When it would change the mappings, it shows a notification instead. " +
                            "The notification lets you apply the changes, look at them first, " +
                            "or turn automatic reapplying off for this project.",
                        "When you click OK or Apply on this page, the plugin checks the mappings at once " +
                            "and follows the option above.",
                        "You can also apply the mappings yourself at any time:",
                        "• choose Tools → Reapply PSR-4 Mappings, or",
                        "• click the same button in the PSR-4 Mappings tool window.",
                    ),
                )
            }
        }.bind(s::reapply)
        indent {
            row("Delay before reapplying:") {
                intTextField(Psr4Settings.REAPPLY_DELAY_RANGE)
                    .bindIntText(s::reapplyDelayMs)
                    .columns(6)
                    .gap(com.intellij.ui.dsl.builder.RightGap.SMALL)
                label("ms")
            }.enabledIf(never.selected.not())
                .rowComment(
                    lines(
                        "The plugin waits this long for further events, so that it handles a burst of changes " +
                            "in a single run.",
                        "The default is ${Psr4Settings.DEFAULT_REAPPLY_DELAY_MS} ms.",
                    ),
                )
        }
        group("Providers") {
            row {
                comment(
                    lines(
                        "Each provider is a source of mappings that the plugin creates. " +
                            "The plugin never maps directories that git ignores.",
                        "If two providers map the same directory in different ways, " +
                            "the provider that comes first in this list wins.",
                    ),
                )
            }
            row {
                checkBox("Drupal extensions")
                    .bindSelected(s::drupalExtensions)
                    .comment("The plugin maps the src/ and tests/src/ directories of every module, theme and profile.")
            }
            lateinit var core: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row {
                core = checkBox("Drupal core")
                    .bindSelected(s::drupalCore)
                    .comment("The plugin maps the directories in lib/Drupal/ and tests/Drupal/ of Drupal core.")
            }
            indent {
                row {
                    checkBox("Core recipe tests")
                        .bindSelected(s::drupalCoreRecipes)
                        .comment("The plugin maps the test directories of the recipes that ship with Drupal core.")
                }.enabledIf(core.selected)
            }
            lateinit var composer: com.intellij.ui.dsl.builder.Cell<javax.swing.JCheckBox>
            row {
                composer = checkBox("composer.json files")
                    .bindSelected(s::composer)
                    .comment(
                        lines(
                            "The plugin maps the autoload and autoload-dev entries of each composer.json file.",
                            "It skips composer.json files inside vendor/, node_modules/, fixtures/ " +
                                "and hidden directories, even when git tracks them. " +
                                "For example, the test fixtures in Drupal core declare packages " +
                                "that do not really exist.",
                        ),
                    )
            }
            indent {
                row {
                    checkBox("Map autoload-dev entries as test folders")
                        .bindSelected(s::composerAutoloadDevAsTest)
                        .comment("If this option is off, the plugin maps autoload-dev entries as source folders.")
                }.enabledIf(composer.selected)
                row {
                    checkBox("Include PSR-0 entries")
                        .bindSelected(s::composerPsr0)
                        .comment("The plugin converts each PSR-0 entry into the equivalent PSR-4 mapping.")
                }.enabledIf(composer.selected)
                row {
                    checkBox("Include entries for the root namespace")
                        .bindSelected(s::composerEmptyPrefix)
                        .comment(
                            lines(
                                "These entries have an empty prefix, such as \"psr-4\": {\"\": \"src/\"}, " +
                                    "and map a whole directory to the root namespace.",
                                "The plugin skips them unless this option is on.",
                            ),
                        )
                }.enabledIf(composer.selected)
            }
        }
        group("Cleanup of Other Mappings") {
            row {
                comment(
                    lines(
                        "These rules apply to mappings that no provider creates. " +
                            "PhpStorm adds most of these mappings itself, for example when it synchronizes " +
                            "with composer.json or with the PHPUnit configuration.",
                        "The rules also remove mappings that you created by hand, " +
                            "unless you list them under Protected Mappings.",
                    ),
                )
            }
            row {
                checkBox("Remove mappings of directories that git ignores")
                    .bindSelected(s::cleanupIgnored)
                    .comment(
                        "This rule removes mappings in vendor/ and in any other directory that git ignores, " +
                            "for example a build/ directory that contains a copy of Drupal core.",
                    )
            }
            row {
                checkBox("Remove mappings of directories that no longer exist")
                    .bindSelected(s::cleanupMissing)
                    .comment(
                        "PhpStorm sometimes adds mappings for directories that do not exist, " +
                            "and it keeps the mappings of directories that were deleted.",
                    )
            }
            row("Remove mappings of 'tests' directories to the root namespace:") {
                comboBox(TestsCleanup.entries, textListCellRenderer { it?.label })
                    .bindItem(s::cleanupTests.toNullableProperty())
            }.rowComment(
                lines(
                    "PhpStorm marks tests/ directories as test folders without a namespace prefix, " +
                        "which maps them to the root namespace.",
                    "This option decides where the plugin removes such mappings.",
                ),
            )
        }
        group("Protected Mappings") {
            row {
                textArea()
                    .rows(5)
                    .align(AlignX.FILL)
                    .bindText(
                        { s.protectedPaths.joinToString("\n") },
                        { v -> s.protectedPaths = v.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList() },
                    )
                    .comment(
                        lines(
                            "The plugin never changes or removes the mappings of the directories listed here.",
                            "Enter one directory per line, relative to the project directory " +
                                "and without a leading slash, for example web/modules/custom/foo/src.",
                            "Each line protects only the mapping of that exact directory, " +
                                "not the mappings of its subdirectories. Wildcards such as * are not supported.",
                        ),
                    )
            }
        }
        group("Change Log") {
            row {
                comment(
                    lines(
                        "The change log records every change to the mappings. " +
                            "It includes the changes that this plugin makes, and the changes that PhpStorm " +
                            "or other plugins make, together with the code that made them.",
                        "The log helps you find out what keeps changing your mappings.",
                    ),
                )
            }
            row {
                checkBox("Show changes in the PSR-4 Mappings tool window")
                    .bindSelected(s::logToToolWindow)
                    .comment(
                        "The tool window lists the changes of the current session, " +
                            "with the most relevant lines of each call stack.",
                    )
            }
            row {
                checkBox("Write changes to drupal-psr4.log")
                    .bindSelected(s::logToFile)
                    .comment(
                        lines(
                            "The file is in the IDE log directory and contains the complete call stacks.",
                            "If this option is off, the plugin writes its warnings to the IDE's own log instead.",
                        ),
                    )
            }
        }
    }

    override fun apply() {
        super.apply()
        Psr4Settings.getInstance(project).logSettings("settings changed", onlyIfChanged = true)
        Psr4ChangeLog.getInstance(project).settingsChanged()
        Psr4Reconciler.getInstance(project).runNow("settings changed", manual = false)
    }
}
