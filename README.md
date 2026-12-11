# metro-codemod

Rewrites a kotlin-inject codebase so it builds with [Metro](https://github.com/ZacSweers/metro).

Metro's `interop { includeKotlinInject() }` makes the Metro compiler read kotlin-inject's annotations, so most code
compiles unchanged. It maps annotations only. The rules below cover the kotlin-inject patterns that the mapping
can't express, plus an optional last step to Metro's own annotations. Each rule is syntax-only, uses the Kotlin
compiler's PSI parser, and stops with an error rather than guessing when a case is ambiguous.

## Run

From the repository root, on a clean git tree:

```sh
./gradlew -p tools/metro-codemod run --args="../.. --rules unsupported-patterns,provides-return-type,unique-provides-names,assisted-factory,component-factory,abstract-provides,inject-function,typealias-qualifier"
git diff
```

- `--list` prints the rules.
- `--dry-run` reports the files each rule would change without writing.
- Without `--rules`, every rule runs, including `metro-native`.

Rules run in the order listed by `--list`. Running a rule twice changes nothing the second time. The two check rules
run first and stop before anything is written, listing every occurrence at once.

Needs JDK 21 (Metro's Gradle plugin also needs it).

## Stages

1. **Toolchain.** Kotlin 2.3.20 or newer (this repo: 2.5.0) and the versions it pulls in. Done by hand.
2. **Interop.** Apply the Metro Gradle plugin with `interop { includeKotlinInject() }`, remove the kotlin-inject KSP
   processor, then run every rule except `metro-native`. kotlin-inject's annotations and runtime stay.
   If the code has `suspend` `@Provides`, also set `metro.enableSuspendProviders=true`.
3. **Native, optional.** Run `metro-native`, then remove the kotlin-inject runtime dependency and
   `includeKotlinInject()`.

Each stage builds and runs on its own, so a large codebase can stop after stage 2.

## Rules

| Rule | kotlin-inject pattern | Rewrite | Why Metro needs it |
|---|---|---|---|
| `unsupported-patterns` | `@Inject object X`; `@Inject inner class X` | Check only: stops and lists them | Metro can't inject objects or bind them implicitly, and its compiler (1.6.1) crashes on injected inner classes. Which graphs should provide an object is a whole-graph decision. |
| `provides-return-type` | `@Provides fun foo() = Foo()` | Adds `: Foo` where the expression alone determines the type: literals, `1.toByte()`-style conversions, primitive array builders, `arrayOf` of strings, and `X(...)` (optionally `.also`/`.apply`) for a class `X` declared once in the tree. Stops and lists the rest | Metro requires explicit types on `@Provides`. IntelliJ's "Specify type explicitly" can fix what's listed. |
| `unique-provides-names` | Several `@Provides` with one name in a class, e.g. kotlin-inject's README idiom `val Foo.bind: IFoo @Provides get() = this` repeated per receiver | Appends the receiver (or type): `bindFoo`, `bindBar`. Stops if the name is used anywhere else, or a declaration is `open`/`override` | Metro requires unique names. With `@Provides` on the getter, Metro 1.6.1 doesn't report the clash: the declarations silently collapse into one and bindings or set entries disappear. |
| `assisted-factory` | `@Inject class P(@Assisted nav: Navigator)` requested as `(Navigator) -> P` | `@AssistedInject` plus a nested `@AssistedFactory fun interface Factory { operator fun invoke(nav: Navigator): P }`; the function type becomes `P.Factory` | Metro treats a class as assisted only with `@AssistedInject`, and doesn't read function types as factories. Without this, Metro 1.6.1 crashes with an internal compiler error. `invoke` keeps call sites unchanged. |
| `component-factory` | `@Component abstract class C(@get:Provides val app: App, @Component val parent: P)`, `@Component interface C`, the KSP-generated `C.create(...)`, and `@KmpComponentCreate expect fun` | Roots get a `@DependencyGraph.Factory`; children become a `@GraphExtension` with a factory exposed on the parent; `create(...)` call sites are kept; `@KmpComponentCreate` functions become ordinary functions calling the factory | Metro graphs can't have constructors. Details below. |
| `abstract-provides` | Body-less `@get:Provides val activity: Activity` in a component interface | Plain accessor; an `override` with a body in an implementing class or interface gets `@Provides` | Metro requires `@Provides` declarations to have bodies, and doesn't inherit `@Provides` the way kotlin-inject (0.6.2+) does. |
| `inject-function` | `typealias F = () -> R` plus `@Inject fun F(deps): R`, including assisted composables: `typealias F = @Composable (nav: Navigator) -> Unit` plus `@Inject @Composable fun F(@Assisted nav: Navigator, dep: Dep)` | `@Inject class F(dep) { operator fun invoke(nav): R }`, keeping annotations and defaults | Metro reads `() -> R` as "provider of R". Left alone, this can compile into a provider cycle that only fails at runtime. kotlin-inject 0.6 and earlier didn't need `@Assisted` here (trailing parameters matching the alias were assisted); that form is handled too. |
| `typealias-qualifier` | `typealias TmdbShowDataSource = ShowDataSource` used as a binding key | `@Qualifier annotation class TmdbShowDataSource` with the same name, and `@TmdbShowDataSource ShowDataSource` where it's injected or provided | Metro expands typealiases, so distinct aliases of one type become duplicate bindings. |
| `metro-native` | `me.tatarka.inject.annotations.*` | `dev.zacsweers.metro.*`; `@Component` becomes `@DependencyGraph` | Lets the kotlin-inject runtime and the interop setting go. |

### `component-factory` in detail

- **Inputs.** `@Provides` constructor parameters, and `override` ones (in kotlin-inject an override of a `@Provides`
  member provides too), become plain bindings on the factory. Any other parameter was only a value the component held,
  not a binding. Metro requires every factory parameter to be a binding, so it gets a qualifier private to it,
  `@Named("<Component>.<parameter>")`, and can't be injected anywhere by accident. A `val` stays readable as an
  abstract member with the same qualifier.
- **Parents.** `@Component val parent: P` becomes a graph extension of `P`. `child.parent` stays readable when `P` is
  a root graph. When `P` is itself an extension, Metro can't supply it, so that accessor is dropped.
- **create().** A root's companion implements its factory (Metro generates that), so `C.create(...)` keeps working,
  including from Swift. Otherwise a `create(...)` shim with the original parameters is generated: in the companion,
  or as `KClass<C>.create(...)` at top level. Shims keep defaults, the class's `@OptIn`, backticked names, and
  kotlin-inject's extra overload that skips defaults placed before required parameters.

## Not handled (the run stops and names the file)

- `@IntoMap`: kotlin-inject returns a `Pair`, Metro uses map keys.
- `@Component val parent: P` where `P` isn't a component but an interface or abstract class with several
  implementations (kotlin-inject's README testing pattern). In Metro that's an `@Includes` factory parameter.
- kotlin-inject 0.8's `@AssistedFactory` interfaces, when the class also has a nested `Factory`.
- `@Provides` returning a function type (`() -> String`, `suspend () -> T`). Metro rejects it with a clear error.
- Function injection whose alias has a receiver type, or whose parameter types don't match the assisted parameters.
- Generic assisted classes, components with several parent components, and two assisted classes or aliases that
  share a simple name.
- Wildcard or aliased kotlin-inject imports in the `metro-native` step.
- kotlin-inject-anvil is untested. Metro's `includeAnvilForKotlinInject()` interop covers its annotations.

## Behaviour that changes, to review

These compile and then behave differently; no syntax rule can find them reliably.

- **Cycles broken with `() -> T` or `Lazy<T>`.** In `class Bar(val foo: () -> Foo)` where `Foo` needs `Bar`,
  kotlin-inject's `foo()` returns a `Foo` holding the `Bar` being built. Metro's provider builds a new `Foo` with a new
  `Bar`. Scope one side if the identity matters.

- **Metro 1.6.1 drops same-named providers when `@Provides` is on the getter.** `unique-provides-names` renames
  them first. The repro is three `val X.bind: Thing @Provides @IntoSet get() = this` in one graph: the set holds one
  entry instead of three, with no error.

## Verified on

- **Tivi, latest (kotlin-inject 0.7.2).** Sources rewritten by the codemod plus Spotless only. Desktop, Android
  (qa debug, standard release) and iOS compile; `jvmTest` passes; the Android app launches and its screens render
  on an emulator. That holds both at the interop stage and after `metro-native`. After `metro-native`, the iOS app
  also launches on a simulator and shows Discover, with its graphs created from Swift. A clean rerun from the
  toolchain commit reproduces every committed source file byte for byte.
- **Tivi history.** `corpus.sh` runs every rule over seven snapshots spanning kotlin-inject 0.6.1 (February 2023) to
  0.7.2 (November 2024). Six convert with no unsupported pattern, no kotlin-inject import left, and no change on a
  second run. The oldest (February 2023, partway through Tivi's move from Hilt) stops at one declaration,
  `@Provides fun provideAuthState(...) = runBlocking { ... }`, whose type has to be added by hand; its Hilt modules
  are left alone. These snapshots are rewritten only, not compiled: they need their own historical toolchains.
- **kotlin-inject's own integration tests (v0.9.0).** `kotlin-inject-suite/run.sh` converts each of the 25 feature
  tests, compiles it with Metro, and runs kotlin-inject's assertions against the result:
  - 12 pass end to end.
  - 9 stop in the codemod at a listed pattern: `@Inject object` (4 cases, all through one shared file),
    `@Inject inner class`, `@IntoMap`, a receiver function alias, kotlin-inject 0.8's `@AssistedFactory`, and a
    parent that is an abstract class rather than a component.
  - 3 are rejected by Metro with a clear error: `@Provides` returning `() -> T` or `suspend () -> T`, and a
    grandchild reading `parent` where the parent is itself an extension.
  - 1 compiles and behaves differently: dependency cycles (see "Behaviour that changes").

```sh
tools/metro-codemod/corpus.sh                       # Tivi history, default snapshot list
tools/metro-codemod/corpus.sh v0.9.0                # or specific refs
tools/metro-codemod/kotlin-inject-suite/run.sh      # kotlin-inject's integration tests
```

## Limits of the approach

The rules are syntax-only. An annotation counts only when the file imports it from kotlin-inject or Metro (or
writes it fully qualified), so Dagger or Hilt code alongside is left alone. Beyond that, rules match by simple name
and package, never by resolved type, so the Metro compile
afterwards is part of the check: it validates the whole graph. Review the diff. Metro's graph validation doesn't
prove runtime behaviour, so also run the app.
