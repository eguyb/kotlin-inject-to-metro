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

          import kotlinx.coroutines.CoroutineScope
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
}
