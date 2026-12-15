package codemod

import codemod.rules.AbstractProvidesRule
import codemod.rules.ComponentFactoryRule
import kotlin.test.Test
import kotlin.test.assertTrue

class ComponentFactoryRuleTest {
  @Test
  fun `root with inputs, root without, and an extension resolved to the nearest parent`() {
    assertRewrites(
      ComponentFactoryRule(),
      mapOf(
        "prod/src/app/AppComponent.kt" to """
          package app.inject

          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          @Component
          @AppScope
          abstract class AppComponent(
            @get:Provides val application: Application,
            override val analytics: Analytics,
            private val loginAction: (Info) -> Login,
          ) : Shared {
            @Provides
            fun provideLogin(info: Info): Login = loginAction(info)

            companion object
          }
        """,
        "qa/src/app/AppComponent.kt" to """
          package app.inject

          import me.tatarka.inject.annotations.Component

          @Component
          abstract class AppComponent : Shared {
            companion object
          }
        """,
        "prod/src/app/ActivityComponent.kt" to """
          package app.inject

          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          @ActivityScope
          @Component
          abstract class ActivityComponent(
            @get:Provides override val activity: Activity,
            @Component val applicationComponent: AppComponent,
          ) : SharedActivity {

            companion object
          }
        """,
        "app/src/App.kt" to """
          package app

          import app.inject.AppComponent
          import app.inject.create

          fun main() = AppComponent.create()
        """,
      ),
      expected = mapOf(
        "app/src/App.kt" to """
          package app

          import app.inject.AppComponent

          fun main() = AppComponent.create()
        """,
        "prod/src/app/AppComponent.kt" to """
          package app.inject

          import dev.zacsweers.metro.DependencyGraph
          import me.tatarka.inject.annotations.Component
          import me.tatarka.inject.annotations.Provides

          @Component
          @AppScope
          abstract class AppComponent : Shared {
            abstract val activityComponentFactory: ActivityComponent.Factory

            abstract val application: Application

            @dev.zacsweers.metro.Named("AppComponent.loginAction") protected abstract val loginAction: (Info) -> Login

            @DependencyGraph.Factory
            fun interface Factory {
              fun create(
                  @dev.zacsweers.metro.Provides application: Application,
                  @dev.zacsweers.metro.Provides analytics: Analytics,
                  @dev.zacsweers.metro.Provides @dev.zacsweers.metro.Named("AppComponent.loginAction") loginAction: (Info) -> Login,
              ): AppComponent
            }

            @Provides
            fun provideLogin(info: Info): Login = loginAction(info)

            companion object
          }
        """,
        "qa/src/app/AppComponent.kt" to """
          package app.inject

          import dev.zacsweers.metro.DependencyGraph
          import me.tatarka.inject.annotations.Component

          @Component
          abstract class AppComponent : Shared {
            @DependencyGraph.Factory
            fun interface Factory {
              fun create(): AppComponent
            }

            companion object
          }
        """,
        "prod/src/app/ActivityComponent.kt" to """
          package app.inject

          import dev.zacsweers.metro.GraphExtension
          import me.tatarka.inject.annotations.Provides

          @ActivityScope
          @GraphExtension
          abstract class ActivityComponent : SharedActivity {
            abstract val applicationComponent: AppComponent

            @GraphExtension.Factory
            fun interface Factory {
              fun create(@dev.zacsweers.metro.Provides activity: Activity): ActivityComponent
            }


            companion object {
              fun create(activity: Activity, applicationComponent: AppComponent): ActivityComponent =
                  applicationComponent.activityComponentFactory.create(activity)
            }
          }
        """,
      ),
    )
  }

  @Test
  fun `body-less provides become accessors`() {
    assertRewrites(
      AbstractProvidesRule(),
      mapOf(
        "a/Shared.kt" to """
          package a

          import me.tatarka.inject.annotations.Provides

          interface SharedActivity {
            @get:Provides
            val activity: Activity

            @Provides
            fun locale(activity: Activity): Locale = activity.locale
          }

          interface Logging {
            @get:Provides
            @get:AppScope
            val analytics: Analytics
          }
        """,
      ),
      expected = mapOf(
        "a/Shared.kt" to """
          package a

          import me.tatarka.inject.annotations.Provides

          interface SharedActivity {
            val activity: Activity

            @Provides
            fun locale(activity: Activity): Locale = activity.locale
          }

          interface Logging {
            @get:AppScope
            val analytics: Analytics
          }
        """,
      ),
    )
  }

  @Test
  fun `long generated lines are wrapped`() {
    val (files, _) = runRule(
      ComponentFactoryRule(),
      mapOf(
        "src/app/AppComponent.kt" to """
          package app

          import me.tatarka.inject.annotations.Component

          @Component
          abstract class AppComponent {
            companion object
          }
        """,
        "src/app/ActivityComponent.kt" to """
          package app

          import me.tatarka.inject.annotations.Component

          @Component
          abstract class ActivityComponent(
            @Component val applicationComponent: AppComponent,
            private val googleSignInDelegateProvider: ManualProvider<GoogleSignInDelegate>,
            private val oktaSignInDelegateProvider: ManualProvider<OktaSignInDelegate>,
            private val entraSignInDelegateProvider: ManualProvider<EntraSignInDelegate>,
          ) {
            companion object
          }
        """,
      ),
    )
    val activity = files.getValue("src/app/ActivityComponent.kt")
    val factory = """
      |    fun create(
      |        @dev.zacsweers.metro.Provides
      |        @dev.zacsweers.metro.Named("ActivityComponent.googleSignInDelegateProvider")
      |        googleSignInDelegateProvider: ManualProvider<GoogleSignInDelegate>,
      |        @dev.zacsweers.metro.Provides
      |        @dev.zacsweers.metro.Named("ActivityComponent.oktaSignInDelegateProvider")
      |        oktaSignInDelegateProvider: ManualProvider<OktaSignInDelegate>,
      |        @dev.zacsweers.metro.Provides
      |        @dev.zacsweers.metro.Named("ActivityComponent.entraSignInDelegateProvider")
      |        entraSignInDelegateProvider: ManualProvider<EntraSignInDelegate>,
      |    ): ActivityComponent
    """.trimMargin()
    val shim = """
      |    fun create(
      |        applicationComponent: AppComponent,
      |        googleSignInDelegateProvider: ManualProvider<GoogleSignInDelegate>,
      |        oktaSignInDelegateProvider: ManualProvider<OktaSignInDelegate>,
      |        entraSignInDelegateProvider: ManualProvider<EntraSignInDelegate>,
      |    ): ActivityComponent = applicationComponent.activityComponentFactory.create(
      |        googleSignInDelegateProvider,
      |        oktaSignInDelegateProvider,
      |        entraSignInDelegateProvider,
      |    )
    """.trimMargin()
    val member = """
      |  @dev.zacsweers.metro.Named("ActivityComponent.googleSignInDelegateProvider")
      |  protected abstract val googleSignInDelegateProvider: ManualProvider<GoogleSignInDelegate>
    """.trimMargin()
    assertTrue(member in activity, activity)
    assertTrue(factory in activity, activity)
    assertTrue(shim in activity, activity)
  }
}
