package codemod

import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** Runs [rule] over in-memory files (relative path -> text) and returns the rewritten and created files. */
fun runRule(rule: Rule, files: Map<String, String>): Pair<Map<String, String>, List<String>> {
  val root = Files.createTempDirectory("codemod-test")
  files.forEach { (rel, text) -> root.resolve(rel).also { it.parent.createDirectories() }.writeText(text.trimIndent() + "\n") }
  val sources = Sources.load(root)
  val changes = Changes()
  rule.run(sources, changes)
  val out = Applier.applyAll(sources, changes).associate { root.relativize(it.path).toString() to it.text }
  return out to changes.notes
}

fun assertRewrites(rule: Rule, input: Map<String, String>, expected: Map<String, String>): List<String> {
  val (out, notes) = runRule(rule, input)
  expected.forEach { (rel, text) -> assertEquals(text.trimIndent() + "\n", out[rel], "file $rel") }
  // Idempotence: running again over the output changes nothing.
  val (again, _) = runRule(rule, out.mapValues { it.value.trimEnd('\n') })
  assertEquals(out, again, "rule ${rule.id} is not idempotent")
  return notes
}
