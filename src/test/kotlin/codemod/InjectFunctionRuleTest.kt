package codemod

import codemod.rules.InjectFunctionRule
import kotlin.test.Test

class InjectFunctionRuleTest {
  @Test
  fun `function injection becomes an injected class with invoke`() {
    assertRewrites(
      InjectFunctionRule(),
      mapOf(
        "ui/Root.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Inject

          typealias RootController = () -> UIViewController

          /** Builds the root. */
          @OptIn(ExperimentalApi::class)
          @Inject
          internal fun RootController(
            content: Content,
            info: Info,
          ): UIViewController = build(content) {
            info.debug
          }
        """,
      ),
      expected = mapOf(
        "ui/Root.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Inject

          /** Builds the root. */
          @Inject
          internal class RootController(
            private val content: Content,
            private val info: Info,
          ) {
            @OptIn(ExperimentalApi::class)
            operator fun invoke(): UIViewController = build(content) {
            info.debug
          }
          }
        """,
      ),
    )
  }
}
