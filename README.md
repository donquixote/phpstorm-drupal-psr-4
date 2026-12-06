# Drupal PSR-4 Mappings (PhpStorm plugin)

Keeps PhpStorm's namespace roots (source and test roots with a package prefix)
in line with a set of rules,
and restores them whenever PhpStorm or anything else changes them.
See [SPEC.md](SPEC.md) for the full rules.

- Drupal extensions:
  `src/` → `Drupal\<name>\`,
  `tests/src/` → `Drupal\Tests\<name>\` (test root).
- Drupal core:
  `lib/Drupal/<X>/` → `Drupal\<X>\`,
  `tests/Drupal/<X>/` → `Drupal\<X>\` (test root),
  optionally core recipe tests.
- `composer.json` autoload entries of files tracked by git
  (never `vendor/composer/autoload*`).
- Only code that git would track is mapped.
- Optional cleanup:
  roots in git-ignored code,
  `tests` directories mapped to the root namespace,
  roots for directories that no longer exist.
- Every change to the roots is logged,
  with the call stack of whatever made it.

## Using it

- In a new project, the plugin asks before it changes anything.
  When it would change the mappings for the first time,
  a notification offers to apply the changes and keep them up to date,
  to show the changes first,
  or to leave this project alone.
- *Tools → Reapply PSR-4 Mappings* runs the rules immediately.
- *Settings → PHP → Drupal PSR-4 Mappings* sets automatic reapplying (ask first, yes or no)
  and its delay (default 1500 ms),
  providers, cleanup rules
  and the two outputs of the change log (tool window and log file),
  and holds the list of protected mappings.
  Settings are stored in `.idea/drupalPsr4.xml`.
- The *PSR-4 Mappings* tool window lists the changes of this session:
  - `PLUGIN`: changes the plugin made, with the rule behind each one.
  - `EXTERNAL`: changes made by something else,
    with the most specific call stack frames,
    how many of them the plugin reverted,
    and whether PhpStorm's composer sync option was on at the time.
  - `INFO`: the plugin's settings and the composer sync option,
    when the project opens and when you change the settings.
- The full log with complete call stacks is `drupal-psr4.log` in the IDE log directory
  (*Help → Show Log in Files*, or the tool window's *Open Log File* button).

If the plugin keeps reverting the same change (8 times within a minute),
it pauses automatic runs for 10 minutes and logs a warning.

### Known automatic root changes

- `com.jetbrains.php.roots.PhpDetectPsrRootsOnProjectOpen`
  runs namespace root detection in the background on every project open
  (PhpStorm 2026.1).
- *Settings → PHP → Composer → Synchronize IDE settings with composer.json*
  turns `autoload` entries of `composer.json` into roots
  (`PhpPsrComposerConfig`).
- PHPUnit's composer sync marks the `tests` directories from the PHPUnit configuration
  as test roots mapped to the root namespace,
  on project open and when the main `composer.json` changes,
  if it requires `phpunit/phpunit`.
  It does this even when the composer sync option above is off,
  and also for directories that don't exist
  (`PhpUnitComposerConfig` → `PhpUnitDirectoriesManager.updateDirectories`;
  seen in PhpStorm 2026.3).
  The cleanup rules for `tests` directories and missing directories remove these roots.

## Building

Requires JDK 21 (Gradle downloads everything else).
Built against PhpStorm 2026.1.4, compatible with 2025.3 and later.

```sh
./gradlew test          # unit tests and tests inside a PhpStorm instance
./gradlew buildPlugin   # build/distributions/drupal-psr-4-<version>.zip
./gradlew runIde        # start a PhpStorm sandbox with the plugin
./gradlew verifyPlugin  # JetBrains Plugin Verifier against several versions
```

Install the zip via *Settings → Plugins → ⚙ → Install Plugin from Disk…*.

## Code layout

- `io.github.donquixote.drupalpsr4.core`: the rules, without IDE dependencies.
  - `TrackedTree`: files git would track, per registered repository.
  - `Providers`: Drupal extensions, Drupal core, composer.json.
  - `Planner`: compares desired and actual roots, produces changes.
- `io.github.donquixote.drupalpsr4.ide`: PhpStorm integration.
  - `Psr4Reconciler`: batches triggers, runs git, plans and applies.
  - `Psr4RootsMonitor`: snapshots roots and logs external changes.
  - `ProjectRoots`: reads and writes source folders in the project model.
  - `GitTrackedFiles`: `git ls-files --cached --others --exclude-standard`.
  - `Listeners`: startup, roots, git, VCS mapping and file listeners.
  - `Psr4Ui`: action, tool window, settings page.
