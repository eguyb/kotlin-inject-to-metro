# kotlin-inject-to-metro

A codemod that rewrites a kotlin-inject codebase so it builds with Metro. `README.md` covers what each rule does
and what isn't handled; read it first. This file covers working on the codemod itself.

## Rules for any change

- **Every change to a target codebase goes through a rule.** Don't hand-edit DI annotations in the code being
  migrated, even to get past one failure. The point is a migration that a team can rerun on a newer commit and get
  the same result. If a pattern can't be converted safely, the rule stops and lists every occurrence; a person
  changes those and reruns.
- **Syntax only.** Rules read the Kotlin compiler's PSI (`kotlin-compiler-embeddable`) and never resolve types. When
  a rewrite would need type information, stop with a `CodemodException` that names the file and line instead of
  guessing.
- **Annotations count only when they come from kotlin-inject or Metro.** Use `isDi("Provides")` (in
  `AssistedFactoryRule.kt`), which checks the file's imports or a fully qualified name. Matching by simple name
  would also rewrite Dagger or Hilt code in a mixed codebase.
- **Idempotent and deterministic.** Running a rule twice changes nothing the second time, and the same input always
  gives byte-identical output. `assertRewrites` checks idempotence in every test.
- **Don't file issues on Metro or kotlin-inject** without asking the repository owner first.

## Layout

- `src/main/kotlin/codemod/Core.kt`: `SourceFile` (path, text, parsed `KtFile`), `Edit` (a text splice by offset),
  `Changes`/`FileChange` (edits plus imports to add or drop), the `Rule` interface, `Sources.load` (the file walk)
  and `Applier`.
- `src/main/kotlin/codemod/Main.kt`: the command line and the rule order. Order matters: the two check rules run
  first so nothing is written when they stop, and `metro-native` runs last.
- `src/main/kotlin/codemod/rules/`: one file per rule. A rule reads every source and records edits; `Main` then
  applies them, writes the files (unless `--dry-run`) and hands the result to the next rule. So when a later rule
  stops, the earlier rules' changes are already on disk. Rerunning is safe because every rule is idempotent, or
  reset the target with git.
- `src/test/kotlin/codemod/`: golden tests per rule, and `CorpusFindingsTest.kt` for cases found in real code.
  `runRule` and `assertRewrites` in `RuleTesting.kt` run a rule over in-memory files.
- `kotlin-inject-suite/`: converts kotlin-inject's own integration tests, compiles them with Metro, and runs their
  assertions.
- `corpus.sh`: runs every rule over past commits of any git repository, on copies.

## Build and test

Needs JDK 21. On the owner's Mac:
`export JAVA_HOME=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`.

```sh
./gradlew test                       # unit tests; quiet output means they passed
./gradlew installDist                # builds build/install/metro-codemod/bin/metro-codemod
kotlin-inject-suite/run.sh           # all 25 kotlin-inject cases; KI_DIR=<checkout> skips the clone
kotlin-inject-suite/run.sh ScopeTest # one case
./corpus.sh <git repo> <ref> ...     # history check
```

Don't rebuild (`installDist`) while `run.sh` or `corpus.sh` is running: they use the installed binary.

## Baselines

Compare against these after any change, so a regression shows up:

- `./gradlew test`: all pass.
- `kotlin-inject-suite/run.sh` against kotlin-inject v0.9.0: 12 PASS, 9 CODEMOD, 3 COMPILE, 1 TESTFAIL
  (`RecursiveTest`; see "Behaviour that changes" in the README).
- `./corpus.sh <tivi checkout> 3b86d9682 v0.9.0 v0.9.7 v1.0.0-rc01 v1.0.0-rc03 v1.0.0 a0c62c2c7`
  (https://github.com/chrisbanes/tivi): 6 ok; `3b86d9682` stops at `provideAuthState`, whose type can't be read from
  its expression.

## Debugging a failure

1. **Find where it fails.** `run.sh` prints one line per case and a temp folder holding the converted sources and
   `logs/<Test>.gradle.log`. On a real codebase, run with `--dry-run` first: a stop lists every occurrence at once.
2. **Decide whose it is.**
   - CODEMOD: the codemod stopped on purpose. The message names the pattern; see "Not handled" in the README.
   - COMPILE: read the Metro error. If the converted code is what Metro should accept, check the known Metro issues
     below; otherwise it's a rule bug.
   - TESTFAIL: compiles but behaves differently. Compare with kotlin-inject's semantics before changing a rule.
3. **Reproduce in a unit test.** Put the smallest input that fails in `CorpusFindingsTest.kt` (or the rule's own test)
   with the expected output, using real kotlin-inject imports so `isDi` matches. Fix the rule until it passes.
4. **Check the baselines**, then update the README if a pattern moved between "Not handled" and handled.

To confirm a suspected Metro bug, reproduce it with Metro's own annotations only (no kotlin-inject interop) in a
scratch Gradle project; that shows the codemod isn't involved.

## Known Metro issues (1.6.1)

- `@Provides` on a getter, several in one class with the same name: they silently collapse into one, so bindings or
  set entries disappear. `unique-provides-names` renames them first.
- `@Inject inner class`: the compiler crashes (`IrGenerationExtensionException`, wrong `newInstance` argument count).
  `unsupported-patterns` stops on it.
- `@Provides` can't return `() -> T` or `suspend () -> T`; Metro reads those as providers. Clear compile error.
- Kotlin Swift Export: the companion objects Metro generates for provider factory classes get a public constructor
  (`compiler/.../ir/transformers/BindingContainerTransformer.kt`, `addDefaultConstructor()` without
  `visibility = PRIVATE`), and Swift Export emits Swift that doesn't compile ("'init()' has already been
  overridden"). Unrelated to the codemod. Workaround: keep graphs and binding containers `internal`.
- Fixed in 1.6.1: with 1.5.0, `generateContributionHints` crashed incremental builds ("Unknown file").
