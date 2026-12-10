plugins {
  kotlin("jvm") version "2.5.0"
  application
}

kotlin {
  jvmToolchain(21)
  compilerOptions {
    // The compiler's PSI setup API is marked internal/unstable; it is the supported way to parse.
    optIn.addAll(
      "org.jetbrains.kotlin.CoreEnvironmentDeprecation",
      "org.jetbrains.kotlin.config.CompilerConfiguration.Internals",
      "org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi",
    )
  }
}

dependencies {
  // The Kotlin compiler's own PSI parser: syntax-accurate, no type resolution needed.
  implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.5.0")
  testImplementation(kotlin("test"))
}

application {
  mainClass = "codemod.MainKt"
}

tasks.named<JavaExec>("run") {
  // Resolve relative paths against the directory the user ran Gradle from.
  workingDir = gradle.startParameter.currentDir
}
