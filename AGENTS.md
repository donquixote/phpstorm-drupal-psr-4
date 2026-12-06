# Notes for coding agents

This file only holds what is not written down elsewhere.
Read these first:

- [SPEC.md](SPEC.md): the required behaviour.
  It is the source of truth for what the plugin does.
- [README.md](README.md): what users see,
  build and test commands (*Building*),
  and where the code lives (*Code layout*).

## Working rules

- **Change SPEC.md together with the behaviour.**
  If a change alters what the plugin does,
  update SPEC.md in the same change,
  and README.md if users would notice it.
  Don't copy spec text into this file or into code comments;
  refer to it instead.
- **Cleanup rules only target mappings that come back on their own.**
  Only add or widen a cleanup rule for mappings
  that PhpStorm (or something else) recreates automatically and repeatedly,
  as shown by the plugin's change log (`EXTERNAL` entries).
  A mapping created once by a user action,
  such as running another plugin's "detect roots" action, is user data.
  Leave it alone, even if it looks wrong.
- **Keep `io.github.donquixote.drupalpsr4.core` free of IDE APIs.**
  It may use Gson (bundled with the platform) but nothing from `com.intellij.*`,
  so the rules can be tested with plain unit tests.
  PhpStorm integration belongs in `io.github.donquixote.drupalpsr4.ide`.
- **Never change the plugin ID.**
  The ID in `plugin.xml`, `io.github.donquixote.drupalpsr4`,
  identifies the plugin on the JetBrains Marketplace,
  and updates only reach users while it stays the same.
- **Add tests with rule changes.**
  Rule logic is tested in `src/test/kotlin/io/github/donquixote/drupalpsr4/core/PlannerTest.kt`,
  and IDE wiring in `src/test/kotlin/io/github/donquixote/drupalpsr4/ide/IdeIntegrationTest.kt`.

## Writing style

- **Full sentences, like a teacher or a newscaster.**
  Write descriptions in the settings page, the tool window and the documentation
  as complete sentences with a subject,
  even when the subject feels redundant
  ("The plugin maps …", "This rule removes …").
  Avoid note-style fragments such as "After git operations, file changes, …".
  Labels of checkboxes, fields and sections stay short, like names;
  their details go into the description below them.
- **Colons.**
  After a colon that introduces a list or an explanation that is not a full sentence,
  continue in lowercase.
  If the part after the colon would be a full sentence,
  write two sentences instead of joining them with a colon.
- **Line breaks in Markdown files.**
  Break lines at sentence and clause boundaries (semantic line breaks),
  not at a fixed width in the middle of a phrase.
  Keep the two-space indent on continuation lines of list items,
  and don't start a line with something Markdown reads as syntax,
  such as `- `, `# ` or `1. `.
- **Line breaks in settings descriptions.**
  Comments on the settings page render simple HTML.
  Put each idea on its own line with `<br>`
  (the `lines(...)` helper in `Psr4Ui.kt`),
  and write lists as one `•` line per item.

## Environment

- Gradle needs JDK 21 on the `PATH` or in `JAVA_HOME`;
  it does not download one.
- `./gradlew test` may report the tests as `UP-TO-DATE` and reuse the last result.
  Use `./gradlew test --rerun` to force a new run.
- `RealCheckoutTest` is skipped unless `PSR4_CHECKOUT` points to a git working tree,
  such as a Drupal site.
  It then prints the roots the providers would produce,
  to stdout or to the file named in `PSR4_REPORT`.
  Use it to check rule changes against real code.
- Compatibility claims (since-build 253, verified IDE versions)
  live in SPEC.md and `build.gradle.kts`.
  If you change one, change the other and run `./gradlew verifyPlugin`.
