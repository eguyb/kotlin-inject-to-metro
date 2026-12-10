package codemod

import codemod.rules.MetroNativeRule
import kotlin.test.Test
import kotlin.test.assertFailsWith

class MetroNativeRuleTest {
  @Test
  fun `swaps imports and annotations`() {
    assertRewrites(
      MetroNativeRule(),
      mapOf(
        "a/App.kt" to """
          package a

          import dev.zacsweers.metro.DependencyGraph
          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Inject
          import me.tatarka.inject.annotations.Provides

          @Component
          abstract class App {
            @DependencyGraph.Factory
            fun interface Factory {
              fun create(@dev.zacsweers.metro.Provides app: Application): App
            }

            @Provides
            fun x(): X = X()
          }

          @Inject
          class Y
        """,
      ),
      expected = mapOf(
        "a/App.kt" to """
          package a

          import dev.zacsweers.metro.DependencyGraph
          import dev.zacsweers.metro.Inject
          import dev.zacsweers.metro.Provides

          @DependencyGraph
          abstract class App {
            @DependencyGraph.Factory
            fun interface Factory {
              fun create(@Provides app: Application): App
            }

            @Provides
            fun x(): X = X()
          }

          @Inject
          class Y
        """,
      ),
    )
  }

  @Test
  fun `stops on IntoMap`() {
    assertFailsWith<CodemodException> {
      runRule(
        MetroNativeRule(),
        mapOf("a/M.kt" to "package a\n\nimport me.tatarka.inject.annotations.IntoMap\n"),
      )
    }
  }
}
