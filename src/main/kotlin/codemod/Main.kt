package codemod

import codemod.rules.AbstractProvidesRule
import codemod.rules.AssistedFactoryRule
import codemod.rules.ComponentFactoryRule
import codemod.rules.InjectFunctionRule
import codemod.rules.MetroNativeRule
import codemod.rules.ProvidesReturnTypeRule
import codemod.rules.TypealiasQualifierRule
import codemod.rules.UniqueProvidesNamesRule
import codemod.rules.UnsupportedPatternsRule
import java.nio.file.Path
import kotlin.io.path.absolute
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.system.exitProcess

/** Rules in the order they run. Later rules see the output of earlier ones. */
val allRules: List<Rule> = listOf(
  UnsupportedPatternsRule(),
  ProvidesReturnTypeRule(),
  UniqueProvidesNamesRule(),
  AssistedFactoryRule(),
  ComponentFactoryRule(),
  AbstractProvidesRule(),
  InjectFunctionRule(),
  TypealiasQualifierRule(),
  MetroNativeRule(),
)

private const val USAGE = """Usage: metro-codemod <source-root> [--rules id,id] [--dry-run] [--list]

Rewrites kotlin-inject sources so they compile under Metro's kotlin-inject interop.
Run on a clean git tree and review the result with `git diff`."""

fun main(args: Array<String>) {
  if (args.isEmpty() || "--help" in args) {
    println(USAGE)
    return
  }
  if ("--list" in args) {
    allRules.forEach { println("${it.id.padEnd(24)} ${it.summary}") }
    return
  }
  val root = Path.of(args.first()).absolute().normalize()
  val dryRun = "--dry-run" in args
  val selected = args.indexOf("--rules").takeIf { it >= 0 }?.let { args[it + 1].split(',').toSet() }
  val rules = allRules.filter { selected == null || it.id in selected }
  selected?.minus(allRules.map { it.id }.toSet())?.takeIf { it.isNotEmpty() }?.let {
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
      println("${rule.id}: ${touched.size} file(s)")
      touched.forEach { (path, change) -> println("  ${root.relativize(path)} (${change.edits.size} edit(s))") }
      if (touched.isEmpty()) continue
      // Apply in memory so the next rule sees this rule's output, even on a dry run.
      val byPath = sources.associateBy { it.path }.toMutableMap()
      for ((path, change) in touched) {
        val src = byPath.getValue(path)
        byPath[path] = SourceFile(path, Applier.apply(path.name, src.text, change))
      }
      val updated = sources.map { byPath.getValue(it.path) }
      if (!dryRun) updated.zip(sources).filter { (n, o) -> n.text != o.text }.forEach { (n, _) -> n.path.writeText(n.text) }
      sources = updated
    }
  } catch (e: CodemodException) {
    System.err.println("error: ${e.message}")
    exitProcess(1)
  }
}
