package codemod

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import org.jetbrains.kotlin.cli.extensionsStorage
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory

/** Parses Kotlin source with the compiler's PSI. Syntax only: nothing is resolved. */
object KotlinParser {
  private val factory: KtPsiFactory by lazy {
    System.setProperty("idea.io.use.nio2", "true")
    val config = CompilerConfiguration().apply {
      // Kotlin 2.5 requires a (here empty) plugin extension store before creating an environment.
      extensionsStorage = CompilerPluginRegistrar.ExtensionStorage()
    }
    val env = KotlinCoreEnvironment.createForProduction(
      Disposer.newDisposable("metro-codemod"),
      config,
      EnvironmentConfigFiles.JVM_CONFIG_FILES,
    )
    KtPsiFactory(env.project, markGenerated = false)
  }

  fun parse(name: String, text: String): KtFile = factory.createFile(name, text)
}

class SourceFile(val path: Path, val text: String) {
  val ktFile: KtFile = KotlinParser.parse(path.name, text)
}

/** Replace [start, end) with [replacement]. Offsets are into the file text the rule saw. */
data class Edit(val start: Int, val end: Int, val replacement: String)

/** What a rule wants done to one file. */
class FileChange {
  val edits = mutableListOf<Edit>()
  val addImports = sortedSetOf<String>()

  /** Imports to drop if, after the edits, no annotation or type in the file uses the short name. */
  val dropImportsIfUnused = sortedSetOf<String>()

  fun isEmpty() = edits.isEmpty() && addImports.isEmpty() && dropImportsIfUnused.isEmpty()
}

class Changes {
  val files = sortedMapOf<Path, FileChange>()
  val notes = mutableListOf<String>()

  /** Files to create, by path. A path that already exists with other content stops the run. */
  val newFiles = sortedMapOf<Path, String>()

  fun on(path: Path): FileChange = files.getOrPut(path) { FileChange() }
}

interface Rule {
  val id: String
  val summary: String
  fun run(sources: List<SourceFile>, changes: Changes)
}

class CodemodException(message: String) : RuntimeException(message)

object Sources {
  private val skippedDirs = setOf("build", ".git", ".gradle", ".idea", "node_modules")

  /** Kotlin sources under [root], skipping build output and VCS/tooling directories without entering them. */
  fun load(root: Path): List<SourceFile> {
    val found = mutableListOf<Path>()
    Files.walkFileTree(
      root,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (dir != root && dir.name in skippedDirs) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (attrs.isRegularFile && file.extension == "kt") found.add(file)
          return FileVisitResult.CONTINUE
        }
      },
    )
    return found.sortedBy { it.invariantSeparatorsPathString }.map { SourceFile(it, it.readText()) }
  }
}

/** Applies a [FileChange] to [text] and returns the new text. Deterministic: same input, same output. */
object Applier {
  /** [sources] after [changes]: edited files replaced, new files added, in path order. */
  fun applyAll(sources: List<SourceFile>, changes: Changes): List<SourceFile> {
    val byPath = sources.associateBy { it.path }.toMutableMap()
    for ((path, change) in changes.files) {
      if (change.isEmpty()) continue
      val src = byPath[path] ?: throw CodemodException("Edits for a file that isn't loaded: $path")
      byPath[path] = SourceFile(path, Applier.apply(path.name, src.text, change))
    }
    for ((path, text) in changes.newFiles) {
      val existing = byPath[path]
      if (existing != null && existing.text != text) throw CodemodException("$path already exists with other content")
      byPath[path] = SourceFile(path, text)
    }
    return byPath.values.sortedBy { it.path.invariantSeparatorsPathString }
  }

  fun apply(fileName: String, text: String, change: FileChange): String {
    var result = applyEdits(text, change.edits)
    if (change.addImports.isNotEmpty()) result = addImports(fileName, result, change.addImports)
    if (change.dropImportsIfUnused.isNotEmpty()) result = dropUnused(fileName, result, change.dropImportsIfUnused)
    return result
  }

  fun applyEdits(text: String, edits: List<Edit>): String {
    val sorted = edits.distinct().sortedWith(compareBy({ it.start }, { it.end }))
    sorted.zipWithNext().forEach { (a, b) ->
      if (b.start < a.end) throw CodemodException("Overlapping edits: $a and $b")
    }
    val sb = StringBuilder(text)
    for (e in sorted.asReversed()) sb.replace(e.start, e.end, e.replacement)
    return sb.toString()
  }

  private fun addImports(fileName: String, text: String, fqNames: Set<String>): String {
    val file = KotlinParser.parse(fileName, text)
    val existing = file.importDirectives.mapNotNull { it.importedFqName?.asString() }.toSet()
    val missing = fqNames.filter { it !in existing }
    if (missing.isEmpty()) return text
    val directives = file.importDirectives
    val edits = mutableListOf<Edit>()
    for (fq in missing) {
      val line = "import $fq"
      // Keep imports in lexicographic order, matching ktlint.
      val before = directives.firstOrNull { (it.importedFqName?.asString() ?: "") > fq && it.aliasName == null }
      when {
        before != null -> edits += Edit(before.textRange.startOffset, before.textRange.startOffset, "$line\n")
        directives.isNotEmpty() -> directives.last().textRange.endOffset.let { edits += Edit(it, it, "\n$line") }
        file.packageDirective != null && file.packageDirective!!.text.isNotEmpty() ->
          file.packageDirective!!.textRange.endOffset.let { edits += Edit(it, it, "\n\n$line") }
        else -> edits += Edit(0, 0, "$line\n\n")
      }
    }
    // Several imports may land at the same offset; apply them in sorted order.
    val grouped = edits.groupBy { it.start }.map { (offset, es) ->
      Edit(offset, offset, es.sortedBy { it.replacement }.joinToString("") { it.replacement })
    }
    return applyEdits(text, grouped)
  }

  private fun dropUnused(fileName: String, text: String, fqNames: Set<String>): String {
    val file = KotlinParser.parse(fileName, text)
    val edits = mutableListOf<Edit>()
    for (directive in file.importDirectives) {
      val fq = directive.importedFqName?.asString() ?: continue
      if (fq !in fqNames || directive.aliasName != null) continue
      val shortName = fq.substringAfterLast('.')
      val body = text.substring(file.importList?.textRange?.endOffset ?: 0)
      if (Regex("\\b${Regex.escape(shortName)}\\b").containsMatchIn(body)) continue
      val start = directive.textRange.startOffset
      var end = directive.textRange.endOffset
      if (end < text.length && text[end] == '\n') end++
      edits += Edit(start, end, "")
    }
    // With every import gone, also drop the blank line that separated the import list from the body.
    if (edits.isNotEmpty() && edits.size == file.importDirectives.size) {
      val last = edits.removeAt(edits.lastIndex)
      val end = if (last.end < text.length && text[last.end] == '\n') last.end + 1 else last.end
      edits += Edit(last.start, end, "")
    }
    return applyEdits(text, edits)
  }
}
