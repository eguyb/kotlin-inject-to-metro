# metro-codemod

Rewrites a kotlin-inject codebase so it builds with [Metro](https://github.com/ZacSweers/metro).

Metro's `interop { includeKotlinInject() }` makes the Metro compiler read kotlin-inject's annotations, so most code
compiles unchanged. It maps annotations only. The rules below cover the kotlin-inject patterns that the mapping
can't express, plus an optional last step to Metro's own annotations. Each rule is syntax-only, uses the Kotlin
compiler's PSI parser, and stops with an error rather than guessing when a case is ambiguous.

## Run

From the repository root, on a clean git tree:

```sh
./gradlew -p tools/metro-codemod run --args="../.. --rules assisted-factory,component-factory,abstract-provides,inject-function,typealias-qualifier"
git diff
```

- `--list` prints the rules.
- `--dry-run` reports the files each rule would change without writing.
- Without `--rules`, every rule runs, including `metro-native`.

Rules run in the order listed by `--list`. Running a rule twice changes nothing the second time.

Needs JDK 21 (Metro's Gradle plugin also needs it).

## Stages

1. **Toolchain.** Kotlin 2.3.20 or newer (this repo: 2.5.0) and the versions it pulls in. Done by hand.
2. **Interop.** Apply the Metro Gradle plugin with `interop { includeKotlinInject() }`, remove the kotlin-inject KSP
   processor, then run every rule except `metro-native`. kotlin-inject's annotations and runtime stay.
3. **Native, optional.** Run `metro-native`, then remove the kotlin-inject runtime dependency and
   `includeKotlinInject()`.

Each stage builds and runs on its own, so a large codebase can stop after stage 2.

## Rules

| Rule | kotlin-inject pattern | Rewrite | Why Metro needs it |
|---|---|---|---|
| `assisted-factory` | `@Inject class P(@Assisted nav: Navigator)` requested as `(Navigator) -> P` | `@AssistedInject` plus a nested `@AssistedFactory fun interface Factory { operator fun invoke(nav: Navigator): P }`; the function type becomes `P.Factory` | Metro treats a class as assisted only with `@AssistedInject`, and doesn't read function types as factories. Without this, Metro 1.6.1 crashes with an internal compiler error. `invoke` keeps call sites unchanged. |
| `component-factory` | `@Component abstract class C(@get:Provides val app: App, @Component val parent: P)` and the KSP-generated `C.create(...)` | Roots get a `@DependencyGraph.Factory`; children become a `@GraphExtension` with a factory exposed on the parent; `create(...)` call sites are kept | Metro graphs can't have constructors. Metro makes a root's companion implement its factory, so `C.create(...)` keeps working, including from Swift. |
| `abstract-provides` | Body-less `@get:Provides val activity: Activity` in a component interface | Plain accessor | Metro requires `@Provides` declarations to have bodies; the value now arrives as a factory parameter. |
| `inject-function` | `typealias F = () -> R` plus `@Inject fun F(deps): R` | `@Inject class F(deps) { operator fun invoke(): R }` | Metro reads `() -> R` as "provider of R". Left alone, this can compile into a provider cycle that only fails at runtime. |
| `typealias-qualifier` | `typealias TmdbShowDataSource = ShowDataSource` used as a binding key | `@Qualifier annotation class TmdbShowDataSource` with the same name, and `@TmdbShowDataSource ShowDataSource` where it's injected or provided | Metro expands typealiases, so distinct aliases of one type become duplicate bindings. |
| `metro-native` | `me.tatarka.inject.annotations.*` | `dev.zacsweers.metro.*`; `@Component` becomes `@DependencyGraph` | Lets the kotlin-inject runtime and the interop setting go. |

## Not handled (the run stops and names the file)

- `@IntoMap`: kotlin-inject returns a `Pair`, Metro uses map keys.
- Assisted function injection: a typealias with parameters plus `@Inject fun`.
- Generic assisted classes, components with several parent components, and two assisted classes or aliases that
  share a simple name.
- Wildcard or aliased kotlin-inject imports in the `metro-native` step.
- kotlin-inject-anvil is untested. Metro's `includeAnvilForKotlinInject()` interop covers its annotations.

## Limits of the approach

The rules are syntax-only. They match by simple name and package, never by resolved type, so the Metro compile
afterwards is part of the check: it validates the whole graph. Review the diff. Metro's graph validation doesn't
prove runtime behaviour, so also run the app.
