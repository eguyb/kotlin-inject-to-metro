package codemod

import codemod.rules.AssistedFactoryRule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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

  private val circuitPresenter = """
    package a

    import com.slack.circuit.runtime.Navigator
    import com.slack.circuit.runtime.presenter.Presenter
    import me.tatarka.inject.annotations.Assisted
    import me.tatarka.inject.annotations.Inject

    @Inject
    class JobsPresenter(
      @Assisted private val navigator: Navigator,
    ) : Presenter<State> {
      @Inject
      class Factory(private val factory: (Navigator) -> JobsPresenter) : Presenter.Factory {
        override fun create(navigator: Navigator): Presenter<*> = factory(navigator)
      }
    }
  """

  @Test
  fun `an existing nested Factory stops the run without the rename option`() {
    val e = assertFailsWith<CodemodException> {
      runRule(AssistedFactoryRule(), mapOf("a/JobsPresenter.kt" to circuitPresenter))
    }
    assertTrue("--rename-existing-factory" in e.message!!, e.message)
    assertTrue("JobsPresenter.kt: JobsPresenter" in e.message!!, e.message)
  }

  @Test
  fun `an existing nested Factory and its references are renamed`() {
    assertRewrites(
      AssistedFactoryRule(renameExistingFactory = "PresenterFactory"),
      mapOf(
        "a/JobsPresenter.kt" to circuitPresenter,
        "b/Component.kt" to """
          package b

          import a.JobsPresenter
          import com.slack.circuit.runtime.presenter.Presenter
          import me.tatarka.inject.annotations.IntoSet
          import me.tatarka.inject.annotations.Provides

          interface Component {
            val jobsPresenterFactory: JobsPresenter.Factory

            @IntoSet
            @Provides
            fun bind(factory: JobsPresenter.Factory): Presenter.Factory = factory
          }
        """,
        "b/Test.kt" to """
          package b

          import a.JobsPresenter
          import com.slack.circuit.runtime.Navigator

          fun test(sut: JobsPresenter) {
            val presenterFactory: (Navigator) -> JobsPresenter = { sut }
            val factory = JobsPresenter.Factory(presenterFactory)
          }
        """,
        "c/Imported.kt" to """
          package c

          import a.JobsPresenter.Factory

          fun make(f: Factory): Factory = f
        """,
      ),
      expected = mapOf(
        "a/JobsPresenter.kt" to """
          package a

          import com.slack.circuit.runtime.Navigator
          import com.slack.circuit.runtime.presenter.Presenter
          import dev.zacsweers.metro.AssistedFactory
          import dev.zacsweers.metro.AssistedInject
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @AssistedInject
          class JobsPresenter(
            @Assisted private val navigator: Navigator,
          ) : Presenter<State> {
            @Inject
            class PresenterFactory(private val factory: JobsPresenter.Factory) : Presenter.Factory {
              override fun create(navigator: Navigator): Presenter<*> = factory(navigator)
            }

            @AssistedFactory
            fun interface Factory {
              operator fun invoke(navigator: Navigator): JobsPresenter
            }
          }
        """,
        "b/Component.kt" to """
          package b

          import a.JobsPresenter
          import com.slack.circuit.runtime.presenter.Presenter
          import me.tatarka.inject.annotations.IntoSet
          import me.tatarka.inject.annotations.Provides

          interface Component {
            val jobsPresenterFactory: JobsPresenter.PresenterFactory

            @IntoSet
            @Provides
            fun bind(factory: JobsPresenter.PresenterFactory): Presenter.Factory = factory
          }
        """,
        "b/Test.kt" to """
          package b

          import a.JobsPresenter

          fun test(sut: JobsPresenter) {
            val presenterFactory: JobsPresenter.Factory = { sut }
            val factory = JobsPresenter.PresenterFactory(presenterFactory)
          }
        """,
        "c/Imported.kt" to """
          package c

          import a.JobsPresenter.PresenterFactory

          fun make(f: PresenterFactory): PresenterFactory = f
        """,
      ),
    )
  }

  @Test
  fun `consumer types match through imports, and provided values become invoke references`() {
    assertRewrites(
      AssistedFactoryRule(),
      mapOf(
        "f/Radio.kt" to """
          package f

          import f.model.FormField.RadioGroup
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @Inject
          class RadioPresenter(@Assisted private val field: RadioGroup)
        """,
        "f/Element.kt" to """
          package f

          import f.model.FormField

          class ElementFactory(private val radio: (FormField.RadioGroup) -> RadioPresenter)
        """,
        "w/Workers.kt" to """
          package w

          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject
          import me.tatarka.inject.annotations.IntoMap
          import me.tatarka.inject.annotations.Provides

          @Inject
          class SyncWorker(@Assisted context: Context, @Assisted params: WorkerParameters) : ListenableWorker()

          interface Workers {
            @IntoMap
            @Provides
            fun sync(
              workerFactory: (Context, WorkerParameters) -> SyncWorker,
            ): Pair<KClass<out ListenableWorker>, (Context, WorkerParameters) -> ListenableWorker> =
              SyncWorker::class to workerFactory

            @Provides
            fun same(workerFactory: (Context, WorkerParameters) -> SyncWorker): (Context, WorkerParameters) -> SyncWorker = workerFactory
          }
        """,
      ),
      expected = mapOf(
        "f/Element.kt" to """
          package f

          class ElementFactory(private val radio: RadioPresenter.Factory)
        """,
        "w/Workers.kt" to """
          package w

          import dev.zacsweers.metro.AssistedFactory
          import dev.zacsweers.metro.AssistedInject
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.IntoMap
          import me.tatarka.inject.annotations.Provides

          @AssistedInject
          class SyncWorker(@Assisted context: Context, @Assisted params: WorkerParameters) : ListenableWorker() {
            @AssistedFactory
            fun interface Factory {
              operator fun invoke(context: Context, params: WorkerParameters): SyncWorker
            }
          }

          interface Workers {
            @IntoMap
            @Provides
            fun sync(
              workerFactory: SyncWorker.Factory,
            ): Pair<KClass<out ListenableWorker>, (Context, WorkerParameters) -> ListenableWorker> =
              SyncWorker::class to workerFactory::invoke

            @Provides
            fun same(workerFactory: SyncWorker.Factory): SyncWorker.Factory = workerFactory
          }
        """,
      ),
    )
  }

  @Test
  fun `imports only the replaced function type named are dropped`() {
    assertRewrites(
      AssistedFactoryRule(),
      mapOf(
        "p/P.kt" to """
          package p

          import com.circuit.Navigator
          import me.tatarka.inject.annotations.Assisted
          import me.tatarka.inject.annotations.Inject

          @Inject
          class P(@Assisted private val navigator: Navigator)
        """,
        "t/PTest.kt" to """
          package t

          import com.circuit.Navigator
          import p.P

          class PTest {
            val factory: (Navigator) -> P = { P(it) }
          }
        """,
      ),
      expected = mapOf(
        "t/PTest.kt" to """
          package t

          import p.P

          class PTest {
            val factory: P.Factory = { P(it) }
          }
        """,
      ),
    )
  }
}
