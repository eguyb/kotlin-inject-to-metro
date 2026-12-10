package codemod

import codemod.rules.AssistedFactoryRule
import kotlin.test.Test
import kotlin.test.assertEquals

class AssistedFactoryRuleTest {
  @Test
  fun `adds factory, swaps annotation, rewrites consumers`() {
    val notes = assertRewrites(
      AssistedFactoryRule(),
      mapOf(
        "a/Presenter.kt" to """
          package a

          import com.slack.circuit.runtime.Navigator
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Presenter(
            @Assisted private val navigator: Navigator,
            private val repo: Repo,
          ) {
            fun present() = Unit
          }

          @Inject
          class UiFactory(
            private val presenterFactory: (Navigator) -> Presenter,
            private val other: (String) -> Presenter,
          ) {
            fun create(n: Navigator) = presenterFactory(n)
          }
        """,
        "b/Worker.kt" to """
          package b

          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Worker(@Assisted context: Context, @Assisted params: Params, dep: Dep)
        """,
      ),
      expected = mapOf(
        "a/Presenter.kt" to """
          package a

          import com.slack.circuit.runtime.Navigator
          import dev.zacsweers.metro.AssistedFactory
          import dev.zacsweers.metro.AssistedInject
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @AssistedInject
          class Presenter(
            @Assisted private val navigator: Navigator,
            private val repo: Repo,
          ) {
            fun present() = Unit

            @AssistedFactory
            fun interface Factory {
              operator fun invoke(navigator: Navigator): Presenter
            }
          }

          @Inject
          class UiFactory(
            private val presenterFactory: Presenter.Factory,
            private val other: (String) -> Presenter,
          ) {
            fun create(n: Navigator) = presenterFactory(n)
          }
        """,
        "b/Worker.kt" to """
          package b

          import dev.zacsweers.metro.AssistedFactory
          import dev.zacsweers.metro.AssistedInject
          import me.tatarka.inject.annotations.Assisted

          @AssistedInject
          class Worker(@Assisted context: Context, @Assisted params: Params, dep: Dep) {
            @AssistedFactory
            fun interface Factory {
              operator fun invoke(context: Context, params: Params): Worker
            }
          }
        """,
      ),
    )
    assertEquals(1, notes.size, notes.toString())
  }
}
