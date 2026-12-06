package io.github.donquixote.drupalpsr4.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** In-memory files: absolute path → content. Directories are implied by file paths. */
private class FakeFiles(private val files: Map<String, String>) : FileAccess {
    override fun readText(path: String) = files[path]
    override fun isDirectory(path: String) = files.keys.any { it.startsWith("$path/") }
}

private const val R = "/p"
private const val MODULE_INFO = "name: Foo\ntype: module\ncore_version_requirement: ^10\n"

private fun repo(root: String, vararg files: String) = TrackedRepo(root, files.toList())

/** Builds a project where every listed file exists on disk; [tracked] subsets what git tracks. */
private class Fixture(val disk: Map<String, String>, trackedRels: List<String>, settings: RulesSettings = RulesSettings()) {
    val tree = TrackedTree(listOf(TrackedRepo(R, trackedRels)))
    var ctx = ProviderContext(tree, FakeFiles(disk), settings)

    fun desired() = Planner.desiredRoots(ctx).first.map { it.spec }.toSet()
    fun plan(actual: List<ActualRoot>, settings: RulesSettings = ctx.settings) =
        Planner.plan(actual, ProviderContext(tree, ctx.files, settings))
}

private fun fixture(vararg entries: Pair<String, String>, ignored: Set<String> = emptySet(), settings: RulesSettings = RulesSettings()): Fixture {
    val disk = entries.associate { (rel, content) -> "$R/$rel" to content }
    val tracked = entries.map { it.first }.filter { rel -> ignored.none { rel == it || rel.startsWith("$it/") } }
    return Fixture(disk, tracked, settings)
}

private fun src(path: String, prefix: String) = RootSpec("$R/$path", prefix, RootKind.SOURCE)
private fun test(path: String, prefix: String) = RootSpec("$R/$path", prefix, RootKind.TEST)
private fun actual(spec: RootSpec) = ActualRoot(spec, "p")

class PlannerTest {

    @Test
    fun drupalModuleMapsSrcAndTests() {
        val f = fixture(
            "web/modules/custom/foo/foo.info.yml" to MODULE_INFO,
            "web/modules/custom/foo/src/Foo.php" to "",
            "web/modules/custom/foo/tests/src/Unit/FooTest.php" to "",
        )
        assertEquals(
            setOf(
                src("web/modules/custom/foo/src", "Drupal\\foo\\"),
                test("web/modules/custom/foo/tests/src", "Drupal\\Tests\\foo\\"),
            ),
            f.desired(),
        )
    }

    @Test
    fun invalidNamesMissingTypeAndSkippedDirsAreIgnored() {
        val f = fixture(
            "a/foo-bar/foo-bar.info.yml" to MODULE_INFO,
            "a/foo-bar/src/X.php" to "",
            "b/notype/notype.info.yml" to "name: x\n",
            "b/notype/src/X.php" to "",
            "c/tests/fixtures/fx/fx.info.yml" to MODULE_INFO,
            "c/tests/fixtures/fx/src/X.php" to "",
            "d/.hidden/h/h.info.yml" to MODULE_INFO,
            "d/.hidden/h/src/X.php" to "",
            "e/config/cfg/cfg.info.yml" to MODULE_INFO,
            "e/config/cfg/src/X.php" to "",
        )
        assertEquals(emptySet<RootSpec>(), f.desired())
    }

    @Test
    fun testModulesAndTheConfigModuleAreMapped() {
        val f = fixture(
            "core/modules/config/config.info.yml" to MODULE_INFO,
            "core/modules/config/src/X.php" to "",
            "core/modules/system/tests/modules/tm/tm.info.yml" to MODULE_INFO,
            "core/modules/system/tests/modules/tm/src/X.php" to "",
        )
        assertEquals(
            setOf(
                src("core/modules/config/src", "Drupal\\config\\"),
                src("core/modules/system/tests/modules/tm/src", "Drupal\\tm\\"),
            ),
            f.desired(),
        )
    }

    @Test
    fun ignoredModuleIsNotMapped() {
        val f = fixture(
            "web/modules/contrib/bar/bar.info.yml" to MODULE_INFO,
            "web/modules/contrib/bar/src/X.php" to "",
            ignored = setOf("web/modules/contrib"),
        )
        assertEquals(emptySet<RootSpec>(), f.desired())
    }

    @Test
    fun srcThatIsOnlyIgnoredIsNotMapped() {
        val f = fixture(
            "m/foo/foo.info.yml" to MODULE_INFO,
            "m/foo/src/Generated.php" to "",
            ignored = setOf("m/foo/src"),
        )
        assertEquals(emptySet<RootSpec>(), f.desired())
    }

    @Test
    fun drupalCore() {
        val f = fixture(
            "core/lib/Drupal.php" to "<?php\n\nuse Foo\\Bar;\n\nclass Drupal {\n}\n",
            "core/lib/Drupal/Core/X.php" to "",
            "core/lib/Drupal/Component/Y.php" to "",
            "core/lib/Drupal/bad-name/Z.php" to "",
            "core/tests/Drupal/Tests/T.php" to "",
            "core/tests/Drupal/KernelTests/K.php" to "",
            "core/recipes/standard/recipe.yml" to "",
            "core/recipes/standard/tests/src/Functional/StandardTest.php" to "",
            "core/recipes/norecipe/tests/src/Functional/T.php" to "",
        )
        assertEquals(
            setOf(
                src("core/lib/Drupal/Core", "Drupal\\Core\\"),
                src("core/lib/Drupal/Component", "Drupal\\Component\\"),
                test("core/tests/Drupal/Tests", "Drupal\\Tests\\"),
                test("core/tests/Drupal/KernelTests", "Drupal\\KernelTests\\"),
                test("core/recipes/standard/tests/src/Functional", "Drupal\\FunctionalTests\\Recipe\\Core\\standard\\"),
            ),
            f.desired(),
        )
    }

    @Test
    fun namespacedDrupalClassIsNotCore() {
        val f = fixture(
            "x/lib/Drupal.php" to "<?php\nnamespace Acme;\nclass Drupal {}\n",
            "x/lib/Drupal/Core/X.php" to "",
        )
        assertEquals(emptySet<RootSpec>(), f.desired())
    }

    @Test
    fun composerJson() {
        val f = fixture(
            "composer.json" to """
                {
                  "autoload": {
                    "psr-4": { "App\\": "src/", "Multi\\": ["a", "b/"], "": "fallback/" },
                    "psr-0": { "Old\\Lib\\": "legacy/", "Pear_": "pear/" }
                  },
                  "autoload-dev": { "psr-4": { "App\\Tests\\": "tests/" } }
                }
            """.trimIndent(),
            "src/A.php" to "",
            "a/A.php" to "",
            "b/B.php" to "",
            "fallback/F.php" to "",
            "legacy/Old/Lib/L.php" to "",
            "pear/Pear/P.php" to "",
            "tests/T.php" to "",
            "vendor/x/y/composer.json" to """{"autoload":{"psr-4":{"Y\\":"src"}}}""",
            "vendor/x/y/src/Y.php" to "",
            "tests/fixtures/z/composer.json" to """{"autoload":{"psr-4":{"Z\\":"src"}}}""",
            "tests/fixtures/z/src/Z.php" to "",
        )
        assertEquals(
            setOf(
                src("src", "App\\"),
                src("a", "Multi\\"),
                src("b", "Multi\\"),
                src("legacy/Old/Lib", "Old\\Lib\\"),
                test("tests", "App\\Tests\\"),
            ),
            f.desired(),
        )
    }

    @Test
    fun providerOrderResolvesConflicts() {
        val f = fixture(
            "m/foo/foo.info.yml" to MODULE_INFO,
            "m/foo/src/X.php" to "",
            "m/foo/composer.json" to """{"autoload":{"psr-4":{"Wrong\\":"src/"}}}""",
        )
        val (desired, warnings) = Planner.desiredRoots(f.ctx)
        assertEquals(listOf(src("m/foo/src", "Drupal\\foo\\")), desired.map { it.spec })
        assertEquals(1, warnings.size)
    }

    @Test
    fun planAddsUpdatesAndCleansUp() {
        val f = fixture(
            "web/modules/custom/foo/foo.info.yml" to MODULE_INFO,
            "web/modules/custom/foo/src/X.php" to "",
            "web/modules/custom/foo/tests/src/T.php" to "",
            "web/modules/custom/foo/tests/fixtures/f.txt" to "",
            "web/modules/contrib/bar/src/X.php" to "",
            "vendor/acme/lib/src/A.php" to "",
            "other/tests/T.php" to "",
            "mine/Hand.php" to "",
            ignored = setOf("vendor", "web/modules/contrib"),
        )
        val wrongTests = test("web/modules/custom/foo/tests", "")
        val otherTests = test("other/tests", "")
        val vendor = src("vendor/acme/lib/src", "Acme\\")
        val contrib = src("web/modules/contrib/bar/src", "Drupal\\bar\\")
        val wrongPrefix = src("web/modules/custom/foo/src", "foo\\")
        val gone = src("deleted/src", "Gone\\")
        val handMade = src("mine", "Mine\\")
        val actual = listOf(wrongTests, otherTests, vendor, contrib, wrongPrefix, gone, handMade).map(::actual)

        val plan = f.plan(actual)
        val adds = plan.changes.filterIsInstance<Change.Add>().map { it.root.spec }.toSet()
        val updates = plan.changes.filterIsInstance<Change.Update>().map { it.actual.spec to it.root.spec }.toSet()
        val removes = plan.changes.filterIsInstance<Change.Remove>().map { it.actual.spec }.toSet()

        assertEquals(setOf(test("web/modules/custom/foo/tests/src", "Drupal\\Tests\\foo\\")), adds)
        assertEquals(setOf(wrongPrefix to src("web/modules/custom/foo/src", "Drupal\\foo\\")), updates)
        // otherTests is outside a Drupal extension; handMade is tracked and not a 'tests' dir.
        assertEquals(setOf(wrongTests, vendor, contrib, gone), removes)

        val all = f.plan(actual, f.ctx.settings.copy(cleanupTests = TestsCleanup.ALL))
        assertTrue(all.changes.any { it is Change.Remove && it.actual.spec == otherTests })

        val off = f.plan(
            actual,
            f.ctx.settings.copy(cleanupIgnored = false, cleanupMissing = false, cleanupTests = TestsCleanup.OFF),
        )
        assertTrue(off.changes.none { it is Change.Remove })
    }

    @Test
    fun kindOnlyConflictsAreSilentAndNestedRootsAreImplied() {
        val f = fixture(
            "core/lib/Drupal.php" to "<?php\nclass Drupal {}\n",
            "core/lib/Drupal/Component/Utility/U.php" to "",
            "core/lib/Drupal/Component/Utility/composer.json" to """{"autoload":{"psr-4":{"Drupal\\Component\\Utility\\":""}}}""",
            "core/tests/Drupal/Tests/T.php" to "",
            "core/tests/composer.json" to """{"autoload":{"psr-4":{"Drupal\\Tests\\":"Drupal/Tests"}}}""",
        )
        val (desired, warnings) = Planner.desiredRoots(f.ctx)
        assertEquals(emptyList<String>(), warnings)
        val utility = desired.single { it.spec.path.endsWith("/Utility") }
        assertTrue(utility.implied)
        assertFalse(desired.single { it.spec.path.endsWith("/lib/Drupal/Component") }.implied)
        assertEquals(RootKind.TEST, desired.single { it.spec.path.endsWith("/tests/Drupal/Tests") }.spec.kind)

        // An implied root is not added, but a wrong prefix on that directory is corrected.
        val base = listOf(
            actual(src("core/lib/Drupal/Component", "Drupal\\Component\\")),
            actual(test("core/tests/Drupal/Tests", "Drupal\\Tests\\")),
        )
        assertTrue(f.plan(base).changes.isEmpty())
        val wrong = actual(src("core/lib/Drupal/Component/Utility", "Utility\\"))
        val plan = f.plan(base + wrong)
        assertEquals(listOf(Change.Update(wrong, utility)), plan.changes)
    }

    @Test
    fun planIsIdempotent() {
        val f = fixture(
            "m/foo/foo.info.yml" to MODULE_INFO,
            "m/foo/src/X.php" to "",
        )
        val plan = f.plan(listOf(actual(src("m/foo/src", "Drupal\\foo\\"))))
        assertTrue(plan.changes.isEmpty())
    }

    @Test
    fun protectedRootsAreLeftAlone() {
        val f = fixture(
            "m/foo/foo.info.yml" to MODULE_INFO,
            "m/foo/src/X.php" to "",
            "vendor/v/src/V.php" to "",
            ignored = setOf("vendor"),
        )
        val custom = src("m/foo/src", "Custom\\")
        val vendor = src("vendor/v/src", "V\\")
        val settings = f.ctx.settings.copy(protectedPaths = setOf(custom.path, vendor.path))
        val plan = f.plan(listOf(actual(custom), actual(vendor)), settings)
        assertTrue(plan.changes.isEmpty())
        assertEquals(1, plan.warnings.size)
    }

    @Test
    fun rootsOutsideRepositoriesAreNotTreatedAsIgnored() {
        val tree = TrackedTree(listOf(repo("/p/inner", "a.php")))
        assertNull(tree.isTrackedDir("/elsewhere/src"))
        assertFalse(tree.isTrackedDir("/p/inner/ignored")!!)
        assertTrue(tree.isTrackedDir("/p/inner")!!)
    }

    @Test
    fun nestedRepositoryWins() {
        // The outer repository ignores web/modules/contrib, the nested clone tracks its own files.
        val tree = TrackedTree(
            listOf(
                repo("/p", "composer.json", "web/index.php"),
                repo("/p/web/modules/contrib/foo", "foo.info.yml", "src/Foo.php"),
            ),
        )
        val disk = mapOf(
            "/p/web/modules/contrib/foo/foo.info.yml" to MODULE_INFO,
            "/p/web/modules/contrib/foo/src/Foo.php" to "",
            "/p/composer.json" to "{}",
        )
        val ctx = ProviderContext(tree, FakeFiles(disk), RulesSettings())
        assertEquals(
            listOf(RootSpec("/p/web/modules/contrib/foo/src", "Drupal\\foo\\", RootKind.SOURCE)),
            Planner.desiredRoots(ctx).first.map { it.spec },
        )
        assertEquals(true, tree.isTrackedDir("/p/web/modules/contrib/foo/src"))
        assertEquals(false, tree.isTrackedDir("/p/web/modules/contrib/other"))
    }

    @Test
    fun untrackedButNotIgnoredCountsAsTrackedAndReasonsAreSpecific() {
        // git ls-files --others --exclude-standard lists untracked files that are not ignored; they count.
        val tree = TrackedTree(listOf(repo("/p", "m/foo/src/New.php", "clone/")))
        assertEquals(true, tree.isTrackedDir("/p/m/foo/src"))
        assertEquals(false, tree.isTrackedDir("/p/clone/src"))
        assertTrue(tree.untrackedReason("/p/clone/src").startsWith("inside nested git repository /p/clone"))
        assertEquals("git-ignored", tree.untrackedReason("/p/vendor/x"))
    }

    @Test
    fun emptyDirectoriesAreResolvedWithTheProbe() {
        val disk = mapOf(
            "$R/m/foo/foo.info.yml" to MODULE_INFO,
            "$R/m/bar/bar.info.yml" to MODULE_INFO,
            "$R/clone/x/x.info.yml" to MODULE_INFO,
        )
        val emptyDirs = setOf("$R/m/foo/src", "$R/m/bar/src", "$R/hand", "$R/clone/x/src")
        val files = object : FileAccess {
            override fun readText(path: String) = disk[path]
            override fun isDirectory(path: String) = path in emptyDirs || disk.keys.any { it.startsWith("$path/") }
        }
        val tree = TrackedTree(listOf(TrackedRepo(R, listOf("m/foo/foo.info.yml", "m/bar/bar.info.yml", "clone/"))))
        val ctx = ProviderContext(tree, files, RulesSettings())
        val hand = actual(src("hand", "Hand\\"))
        var asked: Collection<String> = emptyList()
        // m/bar/src is "ignored", everything else would be tracked.
        val probe = IgnoreProbe { dirs -> asked = dirs; dirs.filter { it != "$R/m/bar/src" }.toSet() }

        val plan = Planner.plan(listOf(hand), ctx, probe = probe)
        assertEquals(setOf("$R/m/foo/src", "$R/m/bar/src", "$R/hand"), asked.toSet())
        assertEquals(listOf(Change.Add(DesiredRoot(src("m/foo/src", "Drupal\\foo\\"), "Drupal extensions",
            "module 'foo' ($R/m/foo/foo.info.yml)"))), plan.changes)

        // Without a probe, or when git fails: nothing is added, and the hand-made root stays when git fails.
        val noProbe = Planner.plan(listOf(hand), ProviderContext(tree, files, RulesSettings()))
        assertEquals(listOf(Change.Remove(hand, "git-ignored")), noProbe.changes)
        val failed = Planner.plan(listOf(hand), ProviderContext(tree, files, RulesSettings())) { null }
        assertTrue(failed.changes.isEmpty())
    }

    @Test
    fun helpers() {
        assertEquals("Drupal\\foo\\", normalizePrefix("\\Drupal\\foo"))
        assertEquals("", normalizePrefix("\\"))
        assertEquals("/a/c", normalizePath("/a/b/../c/./"))
        assertEquals("/a/b", joinPath("/a", "./b/"))
        assertTrue(isValidPhpLabel("foo_bar2"))
        assertFalse(isValidPhpLabel("2foo"))
        assertFalse(isValidPhpLabel("foo-bar"))
        val repo = repo("/r", "a/b/c.txt", "a/d.txt", "e.txt", "nested/")
        assertEquals(setOf("a"), repo.childDirs(""))
        assertEquals(setOf("b"), repo.childDirs("a"))
        assertEquals(setOf("", "a", "a/b"), repo.dirs)
    }
}
