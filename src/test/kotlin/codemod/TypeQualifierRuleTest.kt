package codemod

import codemod.rules.TypeQualifierRule
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TypeQualifierRuleTest {
  private val qualifiers = """
    package q

    import me.tatarka.inject.annotations.Qualifier

    @Qualifier
    @Target(
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.TYPE,
    )
    annotation class TestoQr

    @Qualifier
    annotation class Named
  """

  @Test
  fun `moves qualifiers from types onto the declaration`() {
    assertRewrites(
      TypeQualifierRule(),
      mapOf(
        "q/Qualifiers.kt" to qualifiers,
        "q/Component.kt" to """
          package q

          import me.tatarka.inject.annotations.Provides

          interface TestoComponent {
            /** Docs stay first. */
            @Provides
            fun bindParser(impl: TestoParser): @TestoQr Parser = impl

            @get:Provides
            val name: @Named String get() = "n"

            @Provides
            fun use(parser: @TestoQr Parser, plain: Other): Thing = Thing(parser)
          }
        """,
      ),
      expected = mapOf(
        "q/Component.kt" to """
          package q

          import me.tatarka.inject.annotations.Provides

          interface TestoComponent {
            /** Docs stay first. */
            @TestoQr
            @Provides
            fun bindParser(impl: TestoParser): Parser = impl

            @get:Named
            @get:Provides
            val name: String get() = "n"

            @Provides
            fun use(@TestoQr parser: Parser, plain: Other): Thing = Thing(parser)
          }
        """,
      ),
    )
  }

  @Test
  fun `stops on qualifiers nested in a type`() {
    val e = assertFailsWith<CodemodException> {
      runRule(
        TypeQualifierRule(),
        mapOf(
          "q/Qualifiers.kt" to qualifiers,
          "q/C.kt" to """
            package q

            import me.tatarka.inject.annotations.Provides

            interface C {
              @Provides fun lazy(p: Lazy<@TestoQr Parser>): Thing = Thing(p)
              @Provides fun fn(f: (@TestoQr Parser) -> Unit): Other = Other(f)
            }
          """,
        ),
      )
    }
    assertTrue("C.kt:6 @TestoQr inside 'Lazy<@TestoQr Parser>'" in e.message!!, e.message)
    assertTrue("C.kt:7 @TestoQr" in e.message!!, e.message)
  }
}
