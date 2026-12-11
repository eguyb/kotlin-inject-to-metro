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

  @Test
  fun `assisted composable function injection`() {
    assertRewrites(
      InjectFunctionRule(),
      mapOf(
        "ui/Content.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          typealias Content = @Composable (
            navigator: Navigator,
            modifier: Modifier,
          ) -> Unit

          @Inject
          @Composable
          fun Content(
            @Assisted navigator: Navigator,
            circuit: Circuit,
            logger: Logger = Logger.None,
            @Assisted modifier: Modifier = Modifier,
          ) {
            Body(navigator, circuit, modifier)
          }
        """,
      ),
      expected = mapOf(
        "ui/Content.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @Inject
          class Content(
            private val circuit: Circuit,
            private val logger: Logger = Logger.None,
          ) {
            @Composable
            operator fun invoke(navigator: Navigator, modifier: Modifier = Modifier) {
            Body(navigator, circuit, modifier)
          }
          }
        """,
      ),
    )
  }

  @Test
  fun `mismatched alias and assisted parameters stop the run`() {
    kotlin.test.assertFailsWith<CodemodException> {
      runRule(
        InjectFunctionRule(),
        mapOf(
          "ui/X.kt" to """
            package app.ui

            import me.tatarka.inject.annotations.Assisted
            import me.tatarka.inject.annotations.Inject

            typealias X = (Int) -> Unit

            @Inject
            fun X(@Assisted s: String, dep: Dep) = Unit
          """,
        ),
      )
    }
  }

  @Test
  fun `older kotlin-inject - trailing parameters are assisted without the annotation`() {
    assertRewrites(
      InjectFunctionRule(),
      mapOf(
        "ui/Discover.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Inject

          typealias Discover = @Composable (
            openShow: (id: Long) -> Unit,
          ) -> Unit

          @Inject
          @Composable
          fun Discover(
            viewModelFactory: () -> DiscoverViewModel,
            openShow: (id: Long) -> Unit,
          ) {
            Body(viewModelFactory, openShow)
          }
        """,
      ),
      expected = mapOf(
        "ui/Discover.kt" to """
          package app.ui

          import me.tatarka.inject.annotations.Inject

          @Inject
          class Discover(
            private val viewModelFactory: () -> DiscoverViewModel,
          ) {
            @Composable
            operator fun invoke(openShow: (id: Long) -> Unit) {
            Body(viewModelFactory, openShow)
          }
          }
        """,
      ),
    )
  }
}
