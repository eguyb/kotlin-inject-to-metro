package codemod

import codemod.rules.MapKeyRule
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MapKeyRuleTest {
  @Test
  fun `Pair providers across source sets share a key created in commonMain`() {
    val android = """
      package app.permission.di

      import app.permission.model.Permission
      import app.permission.model.Permission.CAMERA
      import me.tatarka.inject.annotations.IntoMap
      import me.tatarka.inject.annotations.Provides

      actual interface PermissionComponent {
        @IntoMap
        @Provides
        fun camera(delegate: CameraDelegate): Pair<Permission, PermissionDelegate> = CAMERA to delegate

        @IntoMap @Provides
        fun location(): Pair<Permission, PermissionDelegate> =
          Pair(Permission.LOCATION, LocationDelegate())
      }
    """
    val ios = """
      package app.permission.di

      import app.permission.model.Permission
      import me.tatarka.inject.annotations.IntoMap
      import me.tatarka.inject.annotations.Provides

      actual interface PermissionComponent {
        @IntoMap
        @Provides
        fun camera(): Pair<Permission, PermissionDelegate> = Permission.CAMERA to IosCameraDelegate()
      }
    """
    assertRewrites(
      MapKeyRule(),
      mapOf(
        "core/permission/src/androidMain/kotlin/app/permission/di/PermissionComponent.android.kt" to android,
        "core/permission/src/iosMain/kotlin/app/permission/di/PermissionComponent.ios.kt" to ios,
      ),
      expected = mapOf(
        "core/permission/src/androidMain/kotlin/app/permission/di/PermissionComponent.android.kt" to """
          package app.permission.di

          import app.permission.model.Permission
          import app.permission.model.Permission.CAMERA
          import dev.zacsweers.metro.IntoMap
          import me.tatarka.inject.annotations.Provides

          actual interface PermissionComponent {
            @IntoMap
            @PermissionKey(CAMERA)
            @Provides
            fun camera(delegate: CameraDelegate): PermissionDelegate = delegate

            @IntoMap @PermissionKey(Permission.LOCATION) @Provides
            fun location(): PermissionDelegate =
              LocationDelegate()
          }
        """,
        "core/permission/src/iosMain/kotlin/app/permission/di/PermissionComponent.ios.kt" to """
          package app.permission.di

          import app.permission.model.Permission
          import dev.zacsweers.metro.IntoMap
          import me.tatarka.inject.annotations.Provides

          actual interface PermissionComponent {
            @IntoMap
            @PermissionKey(Permission.CAMERA)
            @Provides
            fun camera(): PermissionDelegate = IosCameraDelegate()
          }
        """,
        "core/permission/src/commonMain/kotlin/app/permission/di/PermissionKey.kt" to """
          package app.permission.di

          import app.permission.model.Permission
          import dev.zacsweers.metro.MapKey

          /** Map key for `@IntoMap` bindings keyed by `Permission`. */
          @MapKey
          annotation class PermissionKey(val value: Permission)
        """,
      ),
    )
  }

  @Test
  fun `KClass keys get a class key in the providers' source set, and built-in keys are used where they fit`() {
    assertRewrites(
      MapKeyRule(),
      mapOf(
        "data/src/androidMain/kotlin/app/data/di/Workers.kt" to """
          package app.data.di

          import androidx.work.ListenableWorker
          import kotlin.reflect.KClass
          import me.tatarka.inject.annotations.IntoMap
          import me.tatarka.inject.annotations.Provides

          interface Workers {
            @IntoMap
            @Provides
            fun sync(factory: SyncWorker.Factory): Pair<KClass<out ListenableWorker>, (Context, WorkerParameters) -> ListenableWorker> =
              SyncWorker::class to factory::invoke

            @IntoMap
            @Provides
            fun named(): Pair<String, Thing> = "a" to Thing()

            @IntoMap
            @Provides
            fun anyClass(): Pair<KClass<*>, Thing> = Thing::class to Thing()
          }
        """,
      ),
      expected = mapOf(
        "data/src/androidMain/kotlin/app/data/di/Workers.kt" to """
          package app.data.di

          import androidx.work.ListenableWorker
          import dev.zacsweers.metro.ClassKey
          import dev.zacsweers.metro.IntoMap
          import dev.zacsweers.metro.StringKey
          import me.tatarka.inject.annotations.Provides

          interface Workers {
            @IntoMap
            @ListenableWorkerClassKey(SyncWorker::class)
            @Provides
            fun sync(factory: SyncWorker.Factory): (Context, WorkerParameters) -> ListenableWorker =
              factory::invoke

            @IntoMap
            @StringKey("a")
            @Provides
            fun named(): Thing = Thing()

            @IntoMap
            @ClassKey(Thing::class)
            @Provides
            fun anyClass(): Thing = Thing()
          }
        """,
        "data/src/androidMain/kotlin/app/data/di/ListenableWorkerClassKey.kt" to """
          package app.data.di

          import androidx.work.ListenableWorker
          import dev.zacsweers.metro.MapKey
          import kotlin.reflect.KClass

          /** Map key for `@IntoMap` bindings keyed by `KClass<out ListenableWorker>`. */
          @MapKey
          annotation class ListenableWorkerClassKey(val value: KClass<out ListenableWorker>)
        """,
      ),
    )
  }

  @Test
  fun `reuses a MapKey the tree already declares`() {
    assertRewrites(
      MapKeyRule(),
      mapOf(
        "m/src/commonMain/kotlin/m/Keys.kt" to """
          package m.keys

          import dev.zacsweers.metro.MapKey

          @MapKey
          annotation class ScreenKey(val value: Screen)
        """,
        "m/src/commonMain/kotlin/m/C.kt" to """
          package m

          import me.tatarka.inject.annotations.IntoMap
          import me.tatarka.inject.annotations.Provides

          interface C {
            @IntoMap
            @Provides
            fun home(): Pair<Screen, Ui> = Screen.HOME to HomeUi()
          }
        """,
      ),
      expected = mapOf(
        "m/src/commonMain/kotlin/m/C.kt" to """
          package m

          import dev.zacsweers.metro.IntoMap
          import m.keys.ScreenKey
          import me.tatarka.inject.annotations.Provides

          interface C {
            @IntoMap
            @ScreenKey(Screen.HOME)
            @Provides
            fun home(): Ui = HomeUi()
          }
        """,
      ),
    )
  }

  @Test
  fun `stops on providers it can't rewrite and lists every one`() {
    val e = assertFailsWith<CodemodException> {
      runRule(
        MapKeyRule(),
        mapOf(
          "m/src/main/kotlin/m/C.kt" to """
            package m

            import me.tatarka.inject.annotations.IntoMap
            import me.tatarka.inject.annotations.Provides

            interface C {
              @IntoMap @Provides fun computed(k: Key): Pair<Key, Ui> = k to HomeUi()
              @IntoMap @Provides fun block(): Pair<Key, Ui> { return Key.A to HomeUi() }
              @IntoMap @Provides fun ok(): Pair<Key, Ui> = Key.A to HomeUi()
            }
          """,
        ),
      )
    }
    assertTrue("C.kt: computed" in e.message!!, e.message)
    assertTrue("C.kt: block" in e.message!!, e.message)
    assertTrue(" ok" !in e.message!!, e.message)
  }
}
