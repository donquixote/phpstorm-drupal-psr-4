# Drupal PSR-4 Mappings: specification

A PhpStorm plugin that keeps the project's namespace roots
(source and test roots with a *package prefix*)
in line with a set of rules,
and repairs them whenever PhpStorm (or anything else) changes them.

## Problem

PhpStorm stores PSR-4 mappings as source/test roots with a package prefix
in the project `.iml` file.
Several IDE features rewrite these roots on their own,
for example Composer sync
and the automatic detection that marks every `tests` directory
as a test root mapped to the root namespace.
PhpStorm uses one setting for both "this directory contains tests"
and "this is a PSR-4 root",
so these automatic changes damage the namespace mappings.

The plugin does not try to prevent or predict these changes.
It watches the result, logs what changed, and re-applies its rules.

## Requirements

- Works in a project with no Drupal code,
  or with Drupal and non-Drupal code mixed.
- Only code that git would track is mapped:
  files tracked by git,
  or untracked but not ignored (`.gitignore`, `.git/info/exclude`, global excludes).
  Force-added files count as tracked.
- Target PhpStorm 2025.3 and later (since-build 253).
  Built against 2026.1.4;
  the Plugin Verifier reports it compatible with 2025.3, 2026.1.4 and 2026.3.

## Tracked files

For each git repository registered in PhpStorm
(*Settings → Version Control → Directory Mappings*),
the plugin runs `git ls-files --cached --others --exclude-standard`.

- A directory counts as tracked if it contains at least one tracked file.
- A directory without such files (empty, or only ignored files)
  counts as tracked if a new file in it would not be ignored.
  This is checked with `git check-ignore` on an imaginary file,
  only for the directories the rules ask about,
  so that e.g. the empty `src/` of a new module is mapped
  before its first class is created.
  If git cannot answer, such a directory is neither mapped nor cleaned up.
- A nested clone counts only if PhpStorm has it registered as a git root.
  Its files are then listed by its own repository,
  even if the outer repository ignores its directory.
- Files outside every registered repository are not considered by the providers,
  and the cleanup rules leave them alone.

## Providers

Each provider turns tracked files into *desired roots*
`(directory, namespace prefix, source|test)`.
Each provider can be switched on or off.

### Drupal extensions

For each tracked `<name>.info.yml` file:

- `<name>` must match Drupal's
  `/^[a-zA-Z_\x80-\xff][a-zA-Z0-9_\x80-\xff]*$/`.
- The file must contain a top-level `type:` key.
- The extension directory must not be inside a directory
  that Drupal's own extension discovery skips:
  hidden directories,
  `src`, `lib`, `vendor`, `assets`, `css`, `files`, `images`, `js`, `misc`,
  `templates`, `includes`, `fixtures`, `Drupal`,
  `config` (but `modules/config` itself is allowed),
  `node_modules`, `bower_components`.
  Unlike Drupal, `tests` is not skipped, so test modules are mapped.

Mappings:

| Directory      | Prefix                   | Kind   |
|----------------|--------------------------|--------|
| `src/`         | `Drupal\<name>\`         | source |
| `tests/src/`   | `Drupal\Tests\<name>\`   | test   |

### Drupal core

For each tracked `lib/Drupal.php` that declares `class Drupal` in the root namespace,
the core directory is the parent of `lib/`:

| Directory                                   | Prefix                                       | Kind   |
|---------------------------------------------|----------------------------------------------|--------|
| `lib/Drupal/<X>/`                           | `Drupal\<X>\`                                | source |
| `tests/Drupal/<X>/`                         | `Drupal\<X>\`                                | test   |
| `recipes/<R>/tests/src/Functional/` (opt.)  | `Drupal\FunctionalTests\Recipe\Core\<R>\`   | test   |

`<X>` and `<R>` must be valid namespace parts.
Recipes require a tracked `recipes/<R>/recipe.yml`.

### composer.json

For each tracked `composer.json`
that is not inside a `vendor`, `node_modules` or `fixtures` directory.
Generated files in `vendor/composer/autoload*` are never read.

- `autoload.psr-4` gives source roots;
  `autoload-dev.psr-4` gives test roots
  (setting; otherwise source roots).
- `psr-0` (setting, on by default):
  `"Foo\\Bar\\": "src/"` gives root `src/Foo/Bar/` with prefix `Foo\Bar\`.
  Prefixes that don't end in `\` (PEAR-style `Foo_`) are skipped.
- Entries with an empty prefix map a directory to the root namespace.
  They are skipped unless enabled in the settings.
- Only tracked directories are mapped.

### Conflicts

If providers assign different prefixes or kinds to the same directory,
the first provider in order wins
(Drupal extensions, Drupal core, composer.json).
A warning is logged only if the prefixes differ.

### Implied roots

A root whose nearest ancestor root (of the same kind)
already maps it to the same namespace is *implied*,
e.g. `lib/Drupal/Component/Utility` → `Drupal\Component\Utility\`
below `lib/Drupal/Component` → `Drupal\Component\`.
Implied roots are not added,
but an existing root on that directory with a different prefix or kind is corrected.

## Cleanup rules

Applied to existing source/test roots that no provider produces.
Each rule can be switched on or off.

- **Git-ignored code** (on by default):
  remove roots in a directory inside a registered git repository
  where git would not track a new file (see *Tracked files*).
  This covers `vendor/`,
  and also e.g. `web/core/` or `web/modules/contrib/` when they are ignored.
  The contents of untracked nested clones not registered in PhpStorm
  are treated the same way.
  The log says which case applies.
- **`tests` directories mapped to the root namespace**:
  remove roots on a directory named `tests` with an empty prefix.
  Options: off, only inside Drupal extensions (default), everywhere.
- **Missing directories** (on by default):
  remove roots whose directory no longer exists.

A root on a directory that a provider maps,
but with a different prefix or kind, is corrected.

**Protected paths**:
roots listed here (relative to the project directory) are never changed or removed.
The project model does not record who created a root,
so this is how hand-made mappings are kept.
Each entry matches exactly one directory.
Subdirectories are not included, and wildcards are not supported.

## Triggers

The plugin reconciles after a delay that batches events
(setting, 0–60000 ms, default 1500 ms; a manual run starts at once):

- after the project opens and git repositories are loaded;
- after any git repository change (checkout, merge, rebase, pull, …);
- after files are created, deleted, moved or renamed in the project,
  and after changes to `composer.json`, `*.info.yml`, `.gitignore` and `lib/Drupal.php`;
- after the project roots change for any other reason;
- on demand, via *Tools → Reapply PSR-4 Mappings*.

Changes made by the plugin itself do not trigger another run.

### Reapply mode

A setting decides what automatic runs do with the changes they find:

- **Ask first** (the default):
  the run changes nothing.
  If it would change the mappings,
  the plugin shows a notification that stays until the user answers it,
  and records an `INFO` entry in the change log.
  It shows at most one such notification at a time.
  The notification offers three actions:
  - *Apply and keep up to date* switches the mode to *Yes* and starts a run at once.
  - *Show changes* lists the changes in the change log without applying them,
    and opens the tool window.
  - *Not in this project* switches the mode to *No*.
- **Yes**: the run applies its changes.
- **No**: the plugin does not run automatically.

A project without stored settings starts with *Ask first*,
so installing the plugin changes nothing without the user's consent.
Manual runs (*Tools → Reapply PSR-4 Mappings* and the tool window button)
apply their changes in every mode.
Applying the settings page starts a run at once,
and that run follows the mode like an automatic run.

## Change log

Every change to source/test roots is recorded with a before/after diff:

- changes by the plugin itself;
- changes by anything else,
  with the call stack at the time of the change, to help find the trigger.
  Frames of other roots listeners handling the same event
  are not reported as the trigger.
  Each entry also records PhpStorm's
  *Synchronize IDE settings with composer.json* option at that moment
  (`on`, `off`, `not set (off)`,
  or `unknown` if PhpStorm's internal class cannot be found).
  Changes the plugin then reverts are marked.

The plugin's settings and PhpStorm's composer sync option are also recorded
when the project opens,
and again when the settings page is applied with a different result.

Output, each switched on or off by its own setting (both on by default):

- a *PSR-4 Mappings* tool window listing this session's entries;
- a rotating file `drupal-psr4.log` in the IDE log directory
  (*Help → Show Log in Files*), including call stacks.
  When it is off, warnings go to the IDE's own log instead.

Turning both off does not change how the plugin detects and reverts changes;
only the recording is skipped.

## Settings

*Settings → PHP → Drupal PSR-4 Mappings*,
stored per project in `.idea/drupalPsr4.xml`.
