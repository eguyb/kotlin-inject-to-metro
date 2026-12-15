# kotlin-inject-to-metro

Rewrites a kotlin-inject codebase so it builds with [Metro](https://github.com/ZacSweers/metro).

Metro's `interop { includeKotlinInject() }` makes the Metro compiler read kotlin-inject's annotations, so most code
compiles unchanged. It maps annotations only. The rules below cover the kotlin-inject patterns that the mapping
can't express, plus an optional last step to Metro's own annotations. Each rule is syntax-only, uses the Kotlin
compiler's PSI parser, and stops with an error rather than guessing when a case is ambiguous.

## Install

Needs JDK 21.

```sh
git clone https://github.com/eguyb/kotlin-inject-to-metro.git
cd kotlin-inject-to-metro
./gradlew installDist
```

The `metro-codemod` command is then at `build/install/metro-codemod/bin/metro-codemod`.

## Run

```sh
metro-codemod <source-root> [--rules id,id] [--dry-run] [--list] [--rename-existing-factory <Name>]
```

- `<source-root>` is the repository to rewrite. Every `.kt` file under it is read, except in directories named
  `build`, `.git`, `.gradle`, `.idea` or `node_modules`.
- `--list` prints the rules.
- `--dry-run` reports the files each rule would change without writing.
- Without `--rules`, every rule runs, including `metro-native`.
- `--rename-existing-factory <Name>`: `assisted-factory` generates a nested `Factory`. When an assisted class already
  declares one (Circuit's `Presenter.Factory` implementations often do), that class and every reference to it are
  renamed to `<Name>` first. Without the option, the run stops and lists those classes.

Rules run in the order listed by `--list`. Running a rule twice changes nothing the second time. The two check rules
run first and stop before anything is written, listing every occurrence at once.

## Migrating a codebase

Each stage builds and runs on its own, so a large codebase can stop after stage 2. Do each stage on a branch from a
clean tree, so `git diff` shows exactly what changed.

1. **Toolchain.** Move to Kotlin 2.3.20 or newer and the versions it pulls in (KSP, Compose, AGP). Build, test and
   commit with DI unchanged.

2. **Interop.**
   - Apply Metro's Gradle plugin (`dev.zacsweers.metro`) wherever the kotlin-inject KSP processor was applied, with
     the kotlin-inject interop on:

     ```kotlin
     metro {
       interop { includeKotlinInject() }
     }
     ```

     On Gradle 8, a convention plugin in `build-logic` can't read the Metro plugin's Kotlin 2.2 metadata. Configure it
     there with `extensions.getByName("metro").withGroovyBuilder { "interop" { "includeKotlinInject"() } }`.
   - Remove the kotlin-inject KSP processor (and kotlin-inject-anvil's, if used). Keep the kotlin-inject runtime.
   - If the code has `suspend` `@Provides`, add `metro.enableSuspendProviders=true` to `gradle.properties`.
   - Run every rule except `metro-native`:

     ```sh
     metro-codemod /path/to/repo --rules unsupported-patterns,provides-return-type,inject-non-class,type-qualifier,unique-provides-names,assisted-factory,map-keys,component-factory,abstract-provides,inject-function,typealias-qualifier
     ```

     If it stops, it lists every declaration it can't convert (see "Not handled" below). Change those, then rerun.
   - Run the project's formatter, build every target, run the tests and the app. Metro validates the whole graph at
     compile time, so most mistakes show up as build errors that name the binding.
   - Review the diff, including "Behaviour that changes" below, then commit.

3. **Native, optional.** Run `metro-codemod /path/to/repo --rules metro-native`, then remove the kotlin-inject runtime
   dependency and `includeKotlinInject()`. Build, test and commit.

To find unsupported patterns before starting, run the codemod over a few past commits of the repository with
`corpus.sh` (below). It rewrites copies and leaves the repository alone.

## Rules

| Rule | kotlin-inject pattern | Rewrite | Why Metro needs it |
|---|---|---|---|
| `unsupported-patterns` | `@Inject object X`; `@Inject inner class X` | Check only: stops and lists them | Metro can't inject objects or bind them implicitly, and its compiler (1.6.1) crashes on injected inner classes. Which graphs should provide an object is a whole-graph decision. |
| `provides-return-type` | `@Provides fun foo() = Foo()` | Adds `: Foo` where the expression alone determines the type: literals, `1.toByte()`-style conversions, primitive array builders, `arrayOf` of strings, and `X(...)` (optionally `.also`/`.apply`) for a class `X` declared once in the tree. A lambda passed to a `fun interface` constructor, `Receiver { a, b -> ... }`, gets `: Receiver`. Stops and lists the rest | Metro requires explicit types on `@Provides`. IntelliJ's "Specify type explicitly" can fix what's listed. |
| `inject-non-class` | `@Inject interface X`; `@Inject object X` never used as a type | Removes the `@Inject` | Metro rejects `@Inject` on interfaces and objects. kotlin-inject ignores it on an interface, and an object nothing names as a type can't be requested. Objects used as a type are left to `unsupported-patterns`. |
| `type-qualifier` | A qualifier on a type: `@Provides fun parser(): @TestoQr Parser` | Moves it onto the declaration: `@TestoQr @Provides fun parser(): Parser`; `@get:Provides val p: @Q T` becomes `@get:Q @get:Provides val p: T`. Stops on a qualifier nested in a type (`Lazy<@Q T>`) or one whose `@Target` doesn't allow the declaration | Metro reads qualifiers only on declarations, so the binding loses its qualifier and requests for `@TestoQr Parser` fail. |
| `unique-provides-names` | Several `@Provides` with one name in a class, e.g. kotlin-inject's README idiom `val Foo.bind: IFoo @Provides get() = this` repeated per receiver | Appends the receiver (or type): `bindFoo`, `bindBar`. Stops if the name is used anywhere else, or a declaration is `open`/`override` | Metro requires unique names. With `@Provides` on the getter, Metro 1.6.1 doesn't report the clash: the declarations silently collapse into one and bindings or set entries disappear. |
| `assisted-factory` | `@Inject class P(@Assisted nav: Navigator)` requested as `(Navigator) -> P` | `@AssistedInject` plus a nested `@AssistedFactory fun interface Factory { operator fun invoke(nav: Navigator): P }`; the function type becomes `P.Factory`, and a provided function value becomes `factory::invoke`. Imports only the function type needed are removed | Metro treats a class as assisted only with `@AssistedInject`, and doesn't read function types as factories. Without this, Metro 1.6.1 crashes with an internal compiler error. `invoke` keeps call sites unchanged. |
| `map-keys` | `@IntoMap @Provides fun camera(d: D): Pair<Permission, PermissionDelegate> = CAMERA to d` | `@IntoMap @PermissionKey(CAMERA) @Provides fun camera(d: D): PermissionDelegate = d`. `KClass<*>`, `String` and `Int` keys use Metro's `ClassKey`, `StringKey`, `IntKey`; any other key type gets a generated `@MapKey annotation class` (`KClass<out X>` gives `XClassKey`) next to the providers, or in `commonMain` when they span source sets. Stops when the body isn't `key to value` or `Pair(key, value)`, or the key can't be an annotation argument | Metro takes map keys from annotations and doesn't read `Pair` providers. |
| `component-factory` | `@Component abstract class C(@get:Provides val app: App, @Component val parent: P)`, `@Component interface C`, the KSP-generated `C.create(...)`, and `@KmpComponentCreate expect fun` | Roots get a `@DependencyGraph.Factory`; children become a `@GraphExtension` with a factory exposed on the parent; `create(...)` call sites are kept; `@KmpComponentCreate` functions become ordinary functions calling the factory | Metro graphs can't have constructors. Details below. |
| `abstract-provides` | Body-less `@get:Provides val activity: Activity` in a component interface | Plain accessor; an `override` with a body in an implementing class or interface gets `@Provides` | Metro requires `@Provides` declarations to have bodies, and doesn't inherit `@Provides` the way kotlin-inject (0.6.2+) does. |
| `inject-function` | `typealias F = () -> R` plus `@Inject fun F(deps): R`, including assisted composables: `typealias F = @Composable (nav: Navigator) -> Unit` plus `@Inject @Composable fun F(@Assisted nav: Navigator, dep: Dep)` | `@Inject class F(dep) { operator fun invoke(nav): R }`, keeping annotations and defaults | Metro reads `() -> R` as "provider of R". Left alone, this can compile into a provider cycle that only fails at runtime. kotlin-inject 0.6 and earlier didn't need `@Assisted` here (trailing parameters matching the alias were assisted); that form is handled too. |
| `typealias-qualifier` | `typealias TmdbShowDataSource = ShowDataSource` used as a binding key | `@Qualifier annotation class TmdbShowDataSource` with the same name, and `@TmdbShowDataSource ShowDataSource` where it's injected or provided, importing the target type (or its outer class, for `Settings.Factory`) | Metro expands typealiases, so distinct aliases of one type become duplicate bindings. |
| `metro-native` | `me.tatarka.inject.annotations.*` | `dev.zacsweers.metro.*`; `@Component` becomes `@DependencyGraph` | Lets the kotlin-inject runtime and the interop setting go. |

### `component-factory` in detail

- **Inputs.** `@Provides` constructor parameters, and `override` ones (in kotlin-inject an override of a `@Provides`
  member provides too), become plain bindings on the factory. Any other parameter was only a value the component held,
  not a binding. Metro requires every factory parameter to be a binding, so it gets a qualifier private to it,
  `@Named("<Component>.<parameter>")`, and can't be injected anywhere by accident. A `val` stays readable as an
  abstract member with the same qualifier.
- **Line length.** Generated factory functions, shims and members are wrapped at 140 characters, ktlint's default:
  the body moves to the next line first, then parameters and arguments go one per line, then their annotations.
- **Parents.** `@Component val parent: P` becomes a graph extension of `P`. `child.parent` stays readable when `P` is
  a root graph. When `P` is itself an extension, Metro can't supply it, so that accessor is dropped.
- **create().** A root's companion implements its factory (Metro generates that), so `C.create(...)` keeps working,
  including from Swift. Otherwise a `create(...)` shim with the original parameters is generated: in the companion,
  or as `KClass<C>.create(...)` at top level. Shims keep defaults, the class's `@OptIn`, backticked names, and
  kotlin-inject's extra overload that skips defaults placed before required parameters.

## Not handled (the run stops and names the file)

- `@IntoMap` providers whose body isn't `key to value` or `Pair(key, value)`, or whose key isn't a constant, a class
  literal or a name.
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

- **[Tivi](https://github.com/chrisbanes/tivi), latest (kotlin-inject 0.7.2).** The migrated app is on the
  [`metro` branch of eguyb/tivi](https://github.com/eguyb/tivi/tree/metro), with a commit for each stage. Sources
  are rewritten by the codemod plus Spotless only. Desktop, Android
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
./corpus.sh <git repo> <ref> [ref ...]      # rewrite copies of past commits; checks clean exit and idempotence
kotlin-inject-suite/run.sh [TestName ...]   # kotlin-inject's integration tests
```

## Limits of the approach

The rules are syntax-only. An annotation counts only when the file imports it from kotlin-inject or Metro (or
writes it fully qualified), so Dagger or Hilt code alongside is left alone. Beyond that, rules match by simple name
and package, never by resolved type, so the Metro compile
afterwards is part of the check: it validates the whole graph. Review the diff. Metro's graph validation doesn't
prove runtime behaviour, so also run the app.
