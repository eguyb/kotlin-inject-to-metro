package codemod

import codemod.rules.AbstractProvidesRule
import codemod.rules.AssistedFactoryRule
import codemod.rules.ComponentFactoryRule
import codemod.rules.InjectFunctionRule
import codemod.rules.InjectOnNonClassRule
import codemod.rules.MapKeyRule
import codemod.rules.MetroNativeRule
import codemod.rules.ProvidesReturnTypeRule
import codemod.rules.TypeQualifierRule
import codemod.rules.TypealiasQualifierRule
import codemod.rules.UniqueProvidesNamesRule
import codemod.rules.UnsupportedPatternsRule
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.system.exitProcess

/** Choices a rule can't make from the source alone. */
data class Options(
  /**
   * When an assisted class already has a nested `Factory` (a Circuit presenter factory, say), rename that one to
   * this name so the generated `@AssistedFactory` can be `Factory`. Null: stop and list those classes.
   */
  val renameExistingFactory: String? = null,
)

/** Rules in the order they run. Later rules see the output of earlier ones. */
fun allRules(options: Options = Options()): List<Rule> = listOf(
  UnsupportedPatternsRule(),
  ProvidesReturnTypeRule(),
  InjectOnNonClassRule(),
  TypeQualifierRule(),
  UniqueProvidesNamesRule(),
  AssistedFactoryRule(options.renameExistingFactory),
  MapKeyRule(),
  ComponentFactoryRule(),
  AbstractProvidesRule(),
  InjectFunctionRule(),
  TypealiasQualifierRule(),
  MetroNativeRule(),
)

private const val USAGE = """Usage: metro-codemod <source-root> [--rules id,id] [--dry-run] [--list]
                     [--rename-existing-factory <Name>]

Rewrites kotlin-inject sources so they compile under Metro's kotlin-inject interop.
Run on a clean git tree and review the result with `git diff`.

--rename-existing-factory <Name>  When an assisted class already declares a nested Factory, rename
                                  it (and its references) to <Name> so the generated factory can be
                                  Factory. Without it, the run stops and lists those classes."""

fun main(args: Array<String>) {
  if (args.isEmpty() || "--help" in args) {
    println(USAGE)
    return
  }
  fun valueOf(flag: String): String? = args.indexOf(flag).takeIf { it >= 0 }?.let {
    args.getOrNull(it + 1) ?: run {
      System.err.println("$flag needs a value")
      exitProcess(2)
    }
  }
  val options = Options(renameExistingFactory = valueOf("--rename-existing-factory"))
  val all = allRules(options)
  if ("--list" in args) {
    all.forEach { println("${it.id.padEnd(24)} ${it.summary}") }
    return
  }
  val root = Path.of(args.first()).absolute().normalize()
  val dryRun = "--dry-run" in args
  val selected = valueOf("--rules")?.split(',')?.toSet()
  val rules = all.filter { selected == null || it.id in selected }
  selected?.minus(all.map { it.id }.toSet())?.takeIf { it.isNotEmpty() }?.let {
    System.err.println("Unknown rules: $it")
    exitProcess(2)
  }

  try {
    var sources = Sources.load(root)
    for (rule in rules) {
      val changes = Changes()
      rule.run(sources, changes)
      changes.notes.forEach { println("note: $it") }
      val touched = changes.files.filterValues { !it.isEmpty() }
      println("${rule.id}: ${touched.size} file(s)" + if (changes.newFiles.isEmpty()) "" else ", ${changes.newFiles.size} new")
      touched.forEach { (path, change) -> println("  ${root.relativize(path)} (${change.edits.size} edit(s))") }
      changes.newFiles.keys.forEach { println("  ${root.relativize(it)} (new)") }
      if (touched.isEmpty() && changes.newFiles.isEmpty()) continue
      // Apply in memory so the next rule sees this rule's output, even on a dry run.
      val updated = Applier.applyAll(sources, changes)
      if (!dryRun) {
        val before = sources.associate { it.path to it.text }
        for (src in updated) {
          if (before[src.path] == src.text) continue
          if (src.path !in before && src.path.exists()) throw CodemodException("${src.path} exists but wasn't loaded")
          src.path.parent.createDirectories()
          src.path.writeText(src.text)
        }
      }
      sources = updated
    }
  } catch (e: CodemodException) {
    System.err.println("error: ${e.message}")
    exitProcess(1)
  }
}
