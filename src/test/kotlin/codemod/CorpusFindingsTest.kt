package codemod

import codemod.rules.AbstractProvidesRule
import codemod.rules.ComponentFactoryRule
import codemod.rules.ProvidesReturnTypeRule
import codemod.rules.UniqueProvidesNamesRule
import codemod.rules.UnsupportedPatternsRule
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Cases found by running the codemod over kotlin-inject's own integration tests. */
class CorpusFindingsTest {
  @Test
  fun `components without a body, and a parent parameter with a default`() {
    assertRewrites(
      ComponentFactoryRule(),
      mapOf(
        "m/Models.kt" to """
          package m

          import me.tatarka.inject.annotations.Component

          @Component
          abstract class ExternalParentComponent

          @Component
          abstract class ExternalChildComponent(@Component val parent: ExternalParentComponent = ExternalParentComponent::class.create())
        """,
      ),
      expected = mapOf(
        "m/Models.kt" to """
          package m

          import dev.zacsweers.metro.DependencyGraph
          import dev.zacsweers.metro.GraphExtension
          import dev.zacsweers.metro.createGraphFactory
          import kotlin.reflect.KClass
          import me.tatarka.inject.annotations.Component

          @Component
          abstract class ExternalParentComponent {
            @DependencyGraph.Factory
            fun interface Factory {
              fun create(): ExternalParentComponent
            }

            abstract val externalChildComponentFactory: ExternalChildComponent.Factory
          }

          fun KClass<ExternalParentComponent>.create(): ExternalParentComponent = createGraphFactory<ExternalParentComponent.Factory>().create()

          @GraphExtension
          abstract class ExternalChildComponent {
            abstract val parent: ExternalParentComponent

            @GraphExtension.Factory
            fun interface Factory {
              fun create(): ExternalChildComponent
            }
          }

          fun KClass<ExternalChildComponent>.create(parent: ExternalParentComponent = ExternalParentComponent::class.create()): ExternalChildComponent =
              parent.externalChildComponentFactory.create()
        """,
      ),
    )
  }

  @Test
  fun `adds types the expression determines and lists the rest`() {
    val input = mapOf(
      "m/C.kt" to """
        package m

        import me.tatarka.inject.annotations.*

        class Foo
        class Gen<T>
        class Wrapped(val i: Int)

        @Component
        abstract class C {
          @Provides fun foo() = Foo()
          @Provides fun bar(): Bar = Bar()
          @Provides fun gen() = Gen<List<Int>>()
          @Provides fun also() = Foo().also { called = true }
          val flag
            @Provides get() = true
          val byte
            @Provides get() = 1.toByte()
          val long
            @Provides get() = 4L
          val float
            @Provides get() = 5f
          val ints
            @Provides get() = intArrayOf(7)
          val strings
            @Provides get() = arrayOf("c")
          val Int.wrapped
            @Provides get() = Wrapped(this)
          val Impl.bind: Api
            @Provides get() = this
        }

        enum class State { ON, OFF }

        abstract class Holder(val source: Source) {
          private val other: Other = Other()
          @Provides fun source() = source
          @Provides fun other() = other
          @Provides fun state() = State.ON
        }
      """,
    )
    assertRewrites(
      ProvidesReturnTypeRule(),
      input,
      expected = mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.*

          class Foo
          class Gen<T>
          class Wrapped(val i: Int)

          @Component
          abstract class C {
            @Provides fun foo(): Foo = Foo()
            @Provides fun bar(): Bar = Bar()
            @Provides fun gen(): Gen<List<Int>> = Gen<List<Int>>()
            @Provides fun also(): Foo = Foo().also { called = true }
            val flag: Boolean
              @Provides get() = true
            val byte: Byte
              @Provides get() = 1.toByte()
            val long: Long
              @Provides get() = 4L
            val float: Float
              @Provides get() = 5f
            val ints: IntArray
              @Provides get() = intArrayOf(7)
            val strings: Array<String>
              @Provides get() = arrayOf("c")
            val Int.wrapped: Wrapped
              @Provides get() = Wrapped(this)
            val Impl.bind: Api
              @Provides get() = this
          }

          enum class State { ON, OFF }

          abstract class Holder(val source: Source) {
            private val other: Other = Other()
            @Provides fun source(): Source = source
            @Provides fun other(): Other = other
            @Provides fun state(): State = State.ON
          }
        """,
      ),
    )
  }

  @Test
  fun `stops on types it can't determine and lists every one`() {
    val e = assertFailsWith<CodemodException> {
      runRule(
        ProvidesReturnTypeRule(),
        mapOf(
          "m/C.kt" to """
            package m

            import me.tatarka.inject.annotations.*

            class Gen<T>
            fun Made() = Gen<Int>()

            @Component
            abstract class C {
              @Provides fun json() = Json { }
              @Provides fun gen() = Gen()
              @Provides fun made() = Made()
              @Provides fun ok() = 1
              @Provides fun blocking() = runBlocking { 1 }
              @Provides fun shadowed(other: Int) = other
              val other: String = ""
            }
          """,
        ),
      )
    }
    for (name in listOf("C.kt:10 json", "C.kt:11 gen", "C.kt:12 made", "C.kt:14 blocking", "C.kt:15 shadowed")) {
      assertTrue(name in e.message!!, e.message)
    }
    assertTrue(" ok" !in e.message!!, e.message)
  }

  @Test
  fun `nested and interface components, opt-ins, backticks, plain inputs and KmpComponentCreate`() {
    assertRewrites(
      ComponentFactoryRule(),
      mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.KmpComponentCreate
          import me.tatarka.inject.annotations.Provides

          class Outer {
            @Component
            abstract class Inner
          }

          @Component interface Iface {
            val bar: Bar
          }

          @Component
          @OptIn(Experimental::class)
          abstract class Args(`val`: Any, val plain: String, @get:Provides val bound: String)

          @KmpComponentCreate
          expect fun createArgs(a: Any, b: String, c: String): Args
        """,
      ),
      expected = mapOf(
        "m/C.kt" to """
          package m

          import dev.zacsweers.metro.DependencyGraph
          import dev.zacsweers.metro.createGraphFactory
          import kotlin.reflect.KClass
          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          class Outer {
            @Component
            abstract class Inner {
              @DependencyGraph.Factory
              fun interface Factory {
                fun create(): Inner
              }
            }
          }

          fun KClass<Outer.Inner>.create(): Outer.Inner = createGraphFactory<Outer.Inner.Factory>().create()

          @Component interface Iface {
            @DependencyGraph.Factory
            fun interface Factory {
              fun create(): Iface
            }

            val bar: Bar
          }

          fun KClass<Iface>.create(): Iface = createGraphFactory<Iface.Factory>().create()

          @Component
          @OptIn(Experimental::class)
          abstract class Args {
            @dev.zacsweers.metro.Named("Args.plain") abstract val plain: String

            abstract val bound: String

            @DependencyGraph.Factory
            fun interface Factory {
              fun create(
                  @dev.zacsweers.metro.Provides @dev.zacsweers.metro.Named("Args.val") `val`: Any,
                  @dev.zacsweers.metro.Provides @dev.zacsweers.metro.Named("Args.plain") plain: String,
                  @dev.zacsweers.metro.Provides bound: String,
              ): Args
            }
          }

          @OptIn(Experimental::class)
          fun KClass<Args>.create(`val`: Any, plain: String, bound: String): Args = createGraphFactory<Args.Factory>().create(`val`, plain, bound)

          fun createArgs(a: Any, b: String, c: String): Args = createGraphFactory<Args.Factory>().create(a, b, c)
        """,
      ),
    )
  }

  @Test
  fun `overrides of a stripped @Provides member keep providing`() {
    assertRewrites(
      AbstractProvidesRule(),
      mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          interface Base {
            @get:Provides val foo: IFoo
            @Provides fun bar(): IBar
          }

          interface Middle : Base

          @Component
          abstract class Impl : Middle {
            override val foo: IFoo
              get() = Foo()

            override fun bar(): IBar = Bar()
          }
        """,
      ),
      expected = mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          interface Base {
            val foo: IFoo
            fun bar(): IBar
          }

          interface Middle : Base

          @Component
          abstract class Impl : Middle {
            @get:Provides override val foo: IFoo
              get() = Foo()

            @Provides override fun bar(): IBar = Bar()
          }
        """,
      ),
    )
  }

  @Test
  fun `same-named provides are renamed by receiver, or stop when the name is used`() {
    assertRewrites(
      UniqueProvidesNamesRule(),
      mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.*

          @Component
          abstract class C {
            val Foo.bind: IFoo
              @Provides @IntoSet get() = this

            val Bar.bind: IFoo
              @Provides @IntoSet get() = this

            @Provides fun single(): Baz = Baz()
          }
        """,
      ),
      expected = mapOf(
        "m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.*

          @Component
          abstract class C {
            val Foo.bindFoo: IFoo
              @Provides @IntoSet get() = this

            val Bar.bindBar: IFoo
              @Provides @IntoSet get() = this

            @Provides fun single(): Baz = Baz()
          }
        """,
      ),
    )
    val e = assertFailsWith<CodemodException> {
      runRule(
        UniqueProvidesNamesRule(),
        mapOf(
          "m/C.kt" to """
            package m

            import me.tatarka.inject.annotations.*

            @Component
            abstract class C {
              @Provides fun make(): Foo = Foo()
              @Provides fun make(x: X): Bar = Bar(x)
            }

            fun use(c: C) = c.make()
          """,
        ),
      )
    }
    assertTrue("used elsewhere" in e.message!!, e.message)
  }

  @Test
  fun `inject objects used as a type and inject inner classes stop the run`() {
    val e = assertFailsWith<CodemodException> {
      runRule(
        UnsupportedPatternsRule(),
        mapOf(
          "m/C.kt" to """
            package m

            import me.tatarka.inject.annotations.*

            @Inject object Single

            class Outer {
              @Inject inner class In
            }

            @Inject class NeedsSingle(val single: Single)
          """,
        ),
      )
    }
    assertTrue("C.kt:5 @Inject object Single" in e.message!!, e.message)
    assertTrue("C.kt:8 @Inject inner class In" in e.message!!, e.message)
  }

  @Test
  fun `Dagger annotations in a mixed codebase are left alone`() {
    val dagger = """
      package m

      import dagger.Component
      import dagger.Module
      import dagger.Provides
      import javax.inject.Inject

      @Module
      class DataModule {
        private val source: Source = mockk()

        @Provides fun source() = source
        @Provides fun auth() = runBlocking { load() }
      }

      @Component(modules = [DataModule::class])
      abstract class DaggerComponent(val app: App)

      class Presenter @Inject constructor(@dagger.assisted.Assisted val id: Long)
    """
    for (rule in listOf(ProvidesReturnTypeRule(), UniqueProvidesNamesRule(), ComponentFactoryRule(), AbstractProvidesRule())) {
      assertRewrites(rule, mapOf("m/Dagger.kt" to dagger), expected = mapOf("m/Dagger.kt" to dagger))
    }
  }
}
