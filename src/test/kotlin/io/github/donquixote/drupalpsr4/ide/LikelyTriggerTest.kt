package io.github.donquixote.drupalpsr4.ide

import org.junit.Assert.assertEquals
import org.junit.Test

class LikelyTriggerTest {
    private fun frame(cls: String, method: String) = StackTraceElement(cls, method, "X.kt", 1)

    /** Shortened from a real log entry: another roots listener sits between ours and the commit. */
    @Test
    fun otherListenersAboveTheCommitAreSkipped() {
        val stack = arrayOf(
            frame("io.github.donquixote.drupalpsr4.ide.Psr4RootsMonitor", "onRootsChanged"),
            frame("io.github.donquixote.drupalpsr4.ide.Psr4RootsListener", "rootsChanged"),
            frame("com.intellij.polySymbols.context.impl.PolyContextDiscoveryInfo\$1", "rootsChanged"),
            frame("com.intellij.openapi.roots.impl.ProjectRootManagerComponent", "fireRootsChangedEvent"),
            frame("com.intellij.workspaceModel.ide.impl.WorkspaceModelImpl", "updateProjectModel"),
            frame("com.jetbrains.php.roots.PhpPsrNamespaceRootDetector", "addSourceRoots"),
            frame("com.jetbrains.php.phpunit.PhpUnitDirectoriesManager", "updateDirectories"),
        )
        val trigger = Psr4RootsMonitor.likelyTrigger(stack)
        assertEquals("PhpPsrNamespaceRootDetector.addSourceRoots", Psr4RootsMonitor.shortFrame(trigger.first()))
        assertEquals(2, trigger.size)
    }

    @Test
    fun withoutDispatchFramesTheWholeStackIsUsed() {
        val stack = arrayOf(
            frame("io.github.donquixote.drupalpsr4.ide.Psr4RootsMonitor", "onRootsChanged"),
            frame("com.example.Foo", "bar"),
        )
        assertEquals(listOf("com.example.Foo.bar(X.kt:1)"), Psr4RootsMonitor.likelyTrigger(stack))
    }
}
