package codemod

import codemod.rules.TypealiasQualifierRule
import kotlin.test.Test

class TypealiasQualifierRuleTest {
  @Test
  fun `provided aliases become qualifiers, model aliases are untouched`() {
    assertRewrites(
      TypealiasQualifierRule(),
      mapOf(
        "data/shows/ShowsBinds.kt" to """
          package app.data.shows

          import me.tatarka.inject.annotations.Provides

          interface ShowsBinds {
            @AppScope
            @Provides
            fun bindTmdb(bind: TmdbImpl): TmdbShowDataSource = bind
          }

          /** Docs survive. */
          typealias TmdbShowDataSource = ShowDataSource
          typealias ModelAlias = EntryWithShow<Foo>
        """,
        "data/shows/ShowStore.kt" to """
          package app.data.shows

          import me.tatarka.inject.annotations.Inject

          @Inject
          class ShowStore(
            private val tmdb: Lazy<TmdbShowDataSource>,
            other: ModelAlias,
          ) {
            fun peek(): TmdbShowDataSource = tmdb.value
          }
        """,
        "base/Scopes.kt" to """
          package app.base

          import kotlinx.coroutines.CoroutineScope

          typealias AppCoroutineScope = CoroutineScope
        """,
        "base/Provider.kt" to """
          package app.base

          import me.tatarka.inject.annotations.Provides

          interface Base {
            @Provides
            fun scope(): AppCoroutineScope = TODO()
          }
        """,
        "ui/Thing.kt" to """
          package app.ui

          import app.base.AppCoroutineScope
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Thing(private val scope: AppCoroutineScope)
        """,
      ),
      expected = mapOf(
        "data/shows/ShowsBinds.kt" to """
          package app.data.shows

          import me.tatarka.inject.annotations.Provides
          import me.tatarka.inject.annotations.Qualifier

          interface ShowsBinds {
            @TmdbShowDataSource
            @AppScope
            @Provides
            fun bindTmdb(bind: TmdbImpl): ShowDataSource = bind
          }

          /** Docs survive. */
          @Qualifier
          annotation class TmdbShowDataSource
          typealias ModelAlias = EntryWithShow<Foo>
        """,
        "data/shows/ShowStore.kt" to """
          package app.data.shows

          import me.tatarka.inject.annotations.Inject

          @Inject
          class ShowStore(
            @TmdbShowDataSource private val tmdb: Lazy<ShowDataSource>,
            other: ModelAlias,
          ) {
            fun peek(): ShowDataSource = tmdb.value
          }
        """,
        "base/Scopes.kt" to """
          package app.base

          import me.tatarka.inject.annotations.Qualifier

          @Qualifier
          annotation class AppCoroutineScope
        """,
        "ui/Thing.kt" to """
          package app.ui

          import app.base.AppCoroutineScope
          import kotlinx.coroutines.CoroutineScope
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Thing(@AppCoroutineScope private val scope: CoroutineScope)
        """,
      ),
    )
  }

  @Test
  fun `the alias import goes where nothing refers to the alias any more`() {
    assertRewrites(
      TypealiasQualifierRule(),
      mapOf(
        "prefs/Prefs.kt" to """
          package app.prefs

          import me.tatarka.inject.annotations.Provides

          interface Prefs

          typealias EncryptedPrefs = Prefs

          interface PrefsComponent {
            @Provides
            fun encrypted(impl: PrefsImpl): EncryptedPrefs = impl
          }
        """,
        "bridge/Bridge.kt" to """
          package app.bridge

          import app.prefs.EncryptedPrefs

          class Bridge {
            fun read(p: EncryptedPrefs) = p
          }
        """,
      ),
      expected = mapOf(
        "bridge/Bridge.kt" to """
          package app.bridge

          import app.prefs.Prefs

          class Bridge {
            fun read(p: Prefs) = p
          }
        """,
      ),
    )
  }

  @Test
  fun `a nested target imports its outer class and the alias file drops the target import`() {
    assertRewrites(
      TypealiasQualifierRule(),
      mapOf(
        "prefs/Prefs.kt" to """
          package app.prefs

          import com.settings.Settings
          import me.tatarka.inject.annotations.Provides

          interface PrefsComponent {
            @Provides
            fun encrypted(factory: EncryptedSettingsFactory): EncryptedSettings = factory.create()

            @Provides
            fun factory(): EncryptedSettingsFactory = TODO()
          }

          typealias EncryptedSettings = Settings
          typealias EncryptedSettingsFactory = Settings.Factory
        """,
        "other/Other.kt" to """
          package app.other

          import app.prefs.EncryptedSettingsFactory
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Store(private val factory: EncryptedSettingsFactory)
        """,
      ),
      expected = mapOf(
        "prefs/Prefs.kt" to """
          package app.prefs

          import com.settings.Settings
          import me.tatarka.inject.annotations.Provides
          import me.tatarka.inject.annotations.Qualifier

          interface PrefsComponent {
            @EncryptedSettings
            @Provides
            fun encrypted(@EncryptedSettingsFactory factory: Settings.Factory): Settings = factory.create()

            @EncryptedSettingsFactory
            @Provides
            fun factory(): Settings.Factory = TODO()
          }

          @Qualifier
          annotation class EncryptedSettings
          @Qualifier
          annotation class EncryptedSettingsFactory
        """,
        "other/Other.kt" to """
          package app.other

          import app.prefs.EncryptedSettingsFactory
          import com.settings.Settings
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Store(@EncryptedSettingsFactory private val factory: Settings.Factory)
        """,
      ),
    )
  }

  @Test
  fun `the target import goes from the alias file once nothing there names it`() {
    assertRewrites(
      TypealiasQualifierRule(),
      mapOf(
        "prefs/Aliases.kt" to """
          package app.prefs

          import com.settings.Settings

          typealias EncryptedSettings = Settings
        """,
        "prefs/PrefsComponent.kt" to """
          package app.prefs

          import me.tatarka.inject.annotations.Provides

          interface PrefsComponent {
            @Provides
            fun encrypted(impl: Impl): EncryptedSettings = impl
          }
        """,
      ),
      expected = mapOf(
        "prefs/Aliases.kt" to """
          package app.prefs

          import me.tatarka.inject.annotations.Qualifier

          @Qualifier
          annotation class EncryptedSettings
        """,
        "prefs/PrefsComponent.kt" to """
          package app.prefs

          import com.settings.Settings
          import me.tatarka.inject.annotations.Provides

          interface PrefsComponent {
            @EncryptedSettings
            @Provides
            fun encrypted(impl: Impl): Settings = impl
          }
        """,
      ),
    )
  }
}
