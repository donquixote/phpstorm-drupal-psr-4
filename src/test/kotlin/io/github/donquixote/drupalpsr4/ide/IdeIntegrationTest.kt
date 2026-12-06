package io.github.donquixote.drupalpsr4.ide

import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PsiTestUtil
import io.github.donquixote.drupalpsr4.core.Change
import io.github.donquixote.drupalpsr4.core.DesiredRoot
import io.github.donquixote.drupalpsr4.core.FileSystemAccess
import io.github.donquixote.drupalpsr4.core.IgnoreProbe
import io.github.donquixote.drupalpsr4.core.Planner
import io.github.donquixote.drupalpsr4.core.ProviderContext
import io.github.donquixote.drupalpsr4.core.RootKind
import io.github.donquixote.drupalpsr4.core.RootSpec
import io.github.donquixote.drupalpsr4.core.RulesSettings
import io.github.donquixote.drupalpsr4.core.normalizePath
import java.io.File

class IdeIntegrationTest : HeavyPlatformTestCase() {
    private lateinit var dir: File
    private lateinit var base: String

    override fun setUp() {
        super.setUp()
        Psr4Settings.getInstance(project).state.reapply = Psr4Settings.ReapplyMode.NEVER
        dir = createTempDirectory()
        base = normalizePath(dir.path)
        write("composer.json", """{"autoload":{"psr-4":{"App\\":"app/"}}}""")
        write(".gitignore", "vendor/\n")
        write("app/App.php", "<?php")
        write("web/modules/custom/foo/foo.info.yml", "name: Foo\ntype: module\n")
        write("web/modules/custom/foo/src/Foo.php", "<?php")
        write("web/modules/custom/foo/tests/src/Unit/FooTest.php", "<?php")
        write("vendor/acme/lib/src/A.php", "<?php")
        val vdir = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir)!!
        PsiTestUtil.addContentRoot(module, vdir)
    }

    private fun write(rel: String, text: String) {
        File(dir, rel).apply { parentFile.mkdirs() }.writeText(text)
    }

    private fun git(vararg args: String) {
        val p = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", *args))
            .directory(dir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
    }

    fun testApplyReadAndPrefixFormat() {
        val src = RootSpec("$base/app", "App\\", RootKind.SOURCE)
        val tst = RootSpec("$base/app", "App\\", RootKind.TEST)
        WriteAction.runAndWait<Throwable> {
            assertEmpty(ProjectRoots.apply(project, listOf(Change.Add(DesiredRoot(src, "t", "t")))))
        }
        assertEquals(listOf(src), ProjectRoots.read(project).map { it.spec })
        val folder = com.intellij.openapi.roots.ModuleRootManager.getInstance(module).contentEntries
            .flatMap { it.sourceFolders.toList() }.single()
        assertEquals("App\\", folder.packagePrefix)

        val actual = ProjectRoots.read(project).single()
        WriteAction.runAndWait<Throwable> {
            assertEmpty(ProjectRoots.apply(project, listOf(Change.Update(actual, DesiredRoot(tst, "t", "t")))))
        }
        assertEquals(listOf(tst), ProjectRoots.read(project).map { it.spec })

        WriteAction.runAndWait<Throwable> {
            assertEmpty(ProjectRoots.apply(project, listOf(Change.Remove(ProjectRoots.read(project).single(), "t"))))
        }
        assertEmpty(ProjectRoots.read(project))
    }

    fun testGitTrackedFilesAndFullPlan() {
        git("init", "-q")
        git("add", "composer.json", ".gitignore", "app")
        git("commit", "-q", "-m", "init")
        // web/ stays untracked but not ignored: it must still count.
        // Empty directories: a new module's src/, a hand-made root, and an ignored one.
        write("web/modules/custom/bar/bar.info.yml", "name: Bar\ntype: module\n")
        File(dir, "web/modules/custom/bar/src").mkdirs()
        File(dir, "manual/empty").mkdirs()
        File(dir, "vendor/acme/empty").mkdirs()
        val vdir = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(dir)!!
        val result = GitTrackedFiles.load(project, listOf(vdir))
        assertEmpty(result.failures)
        val tree = result.tree
        assertEquals(true, tree.isTrackedDir("$base/web/modules/custom/foo/src"))
        assertEquals(false, tree.isTrackedDir("$base/vendor/acme/lib/src"))

        // Simulate PhpStorm's own damage, then plan.
        ModuleRootModificationUtil.updateModel(module) { model ->
            val entry = model.contentEntries.single()
            entry.addSourceFolder(VfsUtilCore.pathToUrl("$base/vendor/acme/lib/src"), false).packagePrefix = "Acme\\"
            entry.addSourceFolder(VfsUtilCore.pathToUrl("$base/web/modules/custom/foo/tests"), true)
            entry.addSourceFolder(VfsUtilCore.pathToUrl("$base/manual/empty"), false).packagePrefix = "Manual\\"
            entry.addSourceFolder(VfsUtilCore.pathToUrl("$base/vendor/acme/empty"), false).packagePrefix = "Empty\\"
        }
        val probe = IgnoreProbe { GitTrackedFiles.probeUnignored(project, tree, it) }
        assertEquals(
            setOf("$base/manual/empty"),
            probe.unignored(listOf("$base/manual/empty", "$base/vendor/acme/empty")),
        )
        val plan = Planner.plan(
            ProjectRoots.read(project), ProviderContext(tree, FileSystemAccess, RulesSettings()), probe = probe,
        )
        WriteAction.runAndWait<Throwable> { assertEmpty(ProjectRoots.apply(project, plan.changes)) }
        assertSameElements(
            ProjectRoots.read(project).map { it.spec },
            RootSpec("$base/app", "App\\", RootKind.SOURCE),
            RootSpec("$base/web/modules/custom/foo/src", "Drupal\\foo\\", RootKind.SOURCE),
            RootSpec("$base/web/modules/custom/foo/tests/src", "Drupal\\Tests\\foo\\", RootKind.TEST),
            RootSpec("$base/web/modules/custom/bar/src", "Drupal\\bar\\", RootKind.SOURCE),
            RootSpec("$base/manual/empty", "Manual\\", RootKind.SOURCE),
        )
    }

    fun testExternalChangesAreLoggedWithCallStack() {
        Psr4RootsMonitor.getInstance(project).takeSnapshot()
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.single().addSourceFolder(VfsUtilCore.pathToUrl("$base/app"), true)
        }
        val entry = Psr4ChangeLog.getInstance(project).entries().last()
        assertEquals(EntrySource.EXTERNAL, entry.source)
        assertEquals(setOf(RootSpec("$base/app", "", RootKind.TEST)), entry.added)
        assertTrue(entry.trigger.joinToString("\n"), entry.trigger.any { "IdeIntegrationTest" in it })
        // The PHP plugin's internal class must still be found by name.
        assertTrue(entry.title, Regex("""\[composer sync: (on|off|not set \(off\))]$""").containsMatchIn(entry.title))
    }

    fun testAskFirstChangesNothingUntilConfirmed() {
        val settings = Psr4Settings.getInstance(project)
        assertEquals(Psr4Settings.ReapplyMode.ASK, Psr4Settings.State().reapply)
        settings.state.reapply = Psr4Settings.ReapplyMode.ASK
        // The cleanup rule for missing directories would remove this mapping.
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.single().addSourceFolder(VfsUtilCore.pathToUrl("$base/gone"), false).packagePrefix = "Gone\\"
        }
        val reconciler = Psr4Reconciler.getInstance(project)

        // No write action happens in this mode, so blocking the EDT is safe here.
        kotlinx.coroutines.runBlocking { reconciler.runOnce(manual = false) }
        assertEquals(listOf("$base/gone"), ProjectRoots.read(project).map { it.spec.path })
        val asked = reconciler.confirmation
        assertNotNull(asked)
        assertTrue(asked!!.content, "1 change" in asked.content)

        // Later automatic runs don't ask again while the notification is open.
        kotlinx.coroutines.runBlocking { reconciler.runOnce(manual = false) }
        assertSame(asked, reconciler.confirmation)

        // "Not in this project" turns automatic reapplying off and closes the notification.
        reconciler.decline()
        assertEquals(Psr4Settings.ReapplyMode.NEVER, settings.state.reapply)
        assertTrue(asked.isExpired)
        assertNull(reconciler.confirmation)
        assertTrue(Psr4ChangeLog.getInstance(project).entries().last().lines.any { "Reapply automatically: off" in it })
    }

    fun testReapplyDelay() {
        val settings = Psr4Settings.getInstance(project)
        assertEquals(1500L, settings.reapplyDelayMs())
        assertTrue(Psr4Settings.describe(settings.state).first().endsWith("(delay 1500 ms)"))
        // Values edited by hand in .idea/drupalPsr4.xml are limited to the allowed range.
        settings.state.reapplyDelayMs = -5
        assertEquals(0L, settings.reapplyDelayMs())
        settings.state.reapplyDelayMs = 10_000_000
        assertEquals(60_000L, settings.reapplyDelayMs())
    }

    fun testLoggingSettings() {
        val state = Psr4Settings.getInstance(project).state
        val log = Psr4ChangeLog.getInstance(project)
        val file = Psr4ChangeLog.logFile()
        fun fileSize() = if (java.nio.file.Files.exists(file)) java.nio.file.Files.size(file) else 0L
        fun entry(title: String) = LogEntry(java.time.LocalDateTime.now(), EntrySource.INFO, title, emptyList())

        state.logToToolWindow = false
        state.logToFile = true
        val sizeBefore = fileSize()
        log.add(entry("file only"))
        assertTrue(log.entries().none { it.title == "file only" })
        assertTrue(fileSize() > sizeBefore)

        state.logToToolWindow = true
        state.logToFile = false
        val sizeBetween = fileSize()
        log.add(entry("tool window only"))
        assertTrue(log.entries().any { it.title == "tool window only" })
        assertEquals(sizeBetween, fileSize())

        // With both off, external changes are still detected, but nothing is recorded.
        state.logToToolWindow = false
        val count = log.entries().size
        Psr4RootsMonitor.getInstance(project).takeSnapshot()
        ModuleRootModificationUtil.updateModel(module) { model ->
            model.contentEntries.single().addSourceFolder(VfsUtilCore.pathToUrl("$base/app"), true)
        }
        assertEquals(count, log.entries().size)
        assertEquals(sizeBetween, fileSize())
    }

    fun testSettingsAreLoggedWhenChanged() {
        val settings = Psr4Settings.getInstance(project)
        val log = Psr4ChangeLog.getInstance(project)
        fun infoEntries() = log.entries().filter { it.source == EntrySource.INFO }

        // The startup activity may already have logged the settings; count from here.
        val before = infoEntries().size
        settings.logSettings("project opened")
        val first = infoEntries().last()
        assertEquals(before + 1, infoEntries().size)
        assertEquals("Settings (project opened)", first.title)
        assertTrue(first.lines.joinToString("\n"), first.lines.any { it.startsWith("PhpStorm composer sync: ") })

        settings.logSettings("settings changed", onlyIfChanged = true)
        assertEquals(before + 1, infoEntries().size)

        settings.state.cleanupMissing = false
        settings.logSettings("settings changed", onlyIfChanged = true)
        assertEquals(before + 2, infoEntries().size)
        assertTrue(infoEntries().last().lines.any { "missing directories off" in it })
    }
}
