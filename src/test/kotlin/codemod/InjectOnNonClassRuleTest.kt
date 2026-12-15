package codemod

import codemod.rules.InjectOnNonClassRule
import kotlin.test.Test

class InjectOnNonClassRuleTest {
  @Test
  fun `removes Inject from interfaces and from objects only used as values`() {
    assertRewrites(
      InjectOnNonClassRule(),
      mapOf(
        "m/Wrapper.kt" to """
          package m

          import me.tatarka.inject.annotations.Inject

          @Inject
          expect object WrapperImpl : Wrapper

          @Inject
          interface Blocking {
            fun get(): Int
          }

          @Inject
          class Real(val dep: Dep)
        """,
        "m/Use.kt" to """
          package m

          import me.tatarka.inject.annotations.Provides

          interface WrapperComponent {
            @Provides
            fun wrapper(): Wrapper = WrapperImpl
          }
        """,
        "m/Kept.kt" to """
          package m

          import me.tatarka.inject.annotations.Inject

          @Inject object UsedAsType

          class NeedsIt(val it: UsedAsType)
        """,
      ),
      expected = mapOf(
        "m/Wrapper.kt" to """
          package m

          import me.tatarka.inject.annotations.Inject

          expect object WrapperImpl : Wrapper

          interface Blocking {
            fun get(): Int
          }

          @Inject
          class Real(val dep: Dep)
        """,
        "m/Kept.kt" to """
          package m

          import me.tatarka.inject.annotations.Inject

          @Inject object UsedAsType

          class NeedsIt(val it: UsedAsType)
        """,
      ),
    )
  }

  @Test
  fun `drops the Inject import when nothing else uses it`() {
    assertRewrites(
      InjectOnNonClassRule(),
      mapOf(
        "m/Wrapper.kt" to """
          package m

          import me.tatarka.inject.annotations.Inject

          @Inject
          actual object WrapperImpl : Wrapper
        """,
      ),
      expected = mapOf(
        "m/Wrapper.kt" to """
          package m

          actual object WrapperImpl : Wrapper
        """,
      ),
    )
  }
}
