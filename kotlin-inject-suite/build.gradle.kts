// Compiles one converted kotlin-inject integration-test case with Metro (kotlin-inject interop) and runs its tests.
// Usage: run.sh (it passes -Pcase=<dir with main/ and test/>)
plugins {
  kotlin("jvm") version "2.5.0"
  id("dev.zacsweers.metro") version "1.6.1"
}

kotlin { jvmToolchain(21) }

extensions.getByName("metro").withGroovyBuilder { "interop" { "includeKotlinInject"() } }

val case = providers.gradleProperty("case").map { file(it) }
sourceSets {
  main { kotlin.srcDir(case.map { it.resolve("main") }) }
  test { kotlin.srcDir(case.map { it.resolve("test") }) }
}

dependencies {
  implementation("me.tatarka.inject:kotlin-inject-runtime-kmp:0.9.0")
  implementation("javax.inject:javax.inject:1")
  testImplementation(kotlin("test"))
  testImplementation("com.willowtreeapps.assertk:assertk:0.28.1")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
  testImplementation(kotlin("reflect"))
}

tasks.test {
  useJUnitPlatform()
  testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT }
}
