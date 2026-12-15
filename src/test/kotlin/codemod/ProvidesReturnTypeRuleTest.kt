package codemod

import codemod.rules.ProvidesReturnTypeRule
import kotlin.test.Test

class ProvidesReturnTypeRuleTest {
  @Test
  fun `a fun interface built from a lambda gets its type`() {
    assertRewrites(
      ProvidesReturnTypeRule(),
      mapOf(
        "m/Receiver.kt" to """
          package m

          fun interface Receiver {
            fun receive(info: Info, action: Action)
          }

          interface Plain {
            fun go()
          }
        """,
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.Provides

          interface C {
            @Provides
            fun receiver(scope: Scope) =
              Receiver { info, action ->
                scope.launch { action.run(info) }
              }
          }
        """,
      ),
      expected = mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.Provides

          interface C {
            @Provides
            fun receiver(scope: Scope): Receiver =
              Receiver { info, action ->
                scope.launch { action.run(info) }
              }
          }
        """,
      ),
    )
  }
}
