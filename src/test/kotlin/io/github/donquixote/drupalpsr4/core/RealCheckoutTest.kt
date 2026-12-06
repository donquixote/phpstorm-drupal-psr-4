package io.github.donquixote.drupalpsr4.core

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Prints the desired roots for a real checkout. Skipped unless the environment variable
 * `PSR4_CHECKOUT` points to a git working tree; the report goes to `PSR4_REPORT` or stdout.
 */
class RealCheckoutTest {
    @Test
    fun report() {
        val dir = System.getenv("PSR4_CHECKOUT")
        assumeTrue("PSR4_CHECKOUT not set", !dir.isNullOrEmpty())
        val root = File(dir!!).canonicalFile
        val process = ProcessBuilder("git", "ls-files", "-z", "--cached", "--others", "--exclude-standard")
            .directory(root).start()
        val files = process.inputStream.bufferedReader().readText().split('\u0000')
        check(process.waitFor() == 0)
        val ctx = ProviderContext(TrackedTree(listOf(TrackedRepo(root.path, files))), FileSystemAccess, RulesSettings())
        val (desired, warnings) = Planner.desiredRoots(ctx)
        val report = buildString {
            appendLine("${desired.size} roots, ${warnings.size} warnings")
            warnings.forEach { appendLine("WARNING $it") }
            desired.groupBy { it.provider }.forEach { (provider, roots) ->
                appendLine("== $provider: ${roots.size}")
                roots.forEach { appendLine("${it.spec.path.removePrefix(root.path + "/")} [${it.spec.kind}] ${it.spec.prefix}") }
            }
        }
        System.getenv("PSR4_REPORT")?.let { File(it).writeText(report) } ?: print(report)
    }
}
