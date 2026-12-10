package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.lexer.KtModifierKeywordToken
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtTypeAlias

/**
 * kotlin-inject function injection: `typealias F = () -> R` plus `@Inject fun F(deps): R`. The
 * alias is the binding key and the function's parameters are injected.
 *
 * Under Metro the alias expands to `() -> R`, which Metro reads as "a provider of R", so the
 * binding silently changes meaning (it can even resolve to a provider cycle and still compile).
 * Metro's own top-level function injection is opt-in and generates differently named wrappers.
 *
 * Rewrites to an injected class with the same name, keeping call sites (`f()`) working:
 *
 * ```
 * @Inject
 * class F(private val dep: Dep) {
 *   operator fun invoke(): R = <original body>
 * }
 * ```
 *
 * The function's other annotations move onto `invoke`. Aliases with parameters (assisted function
 * injection) are not supported and stop the run.
 */
class InjectFunctionRule : Rule {
  override val id = "inject-function"
  override val summary = "@Inject top-level functions keyed by a function-type alias -> @Inject class with invoke()"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val functionAliases = sources.flatMap { src ->
      src.ktFile.declarations.filterIsInstance<KtTypeAlias>()
        .filter { it.getTypeReference()?.typeElement is KtFunctionType }
        .map { src to it }
    }.associateBy { it.second.name }

    for (src in sources) {
      for (fn in src.ktFile.declarations.filterIsInstance<KtNamedFunction>()) {
        if (!fn.hasAnnotation("Inject")) continue
        val (aliasSrc, alias) = functionAliases[fn.name] ?: continue
        val type = alias.getTypeReference()!!.typeElement as KtFunctionType
        if (type.parameters.isNotEmpty() || type.receiverTypeReference != null) {
          throw CodemodException("$id: ${fn.name}: alias '${alias.text}' has parameters (assisted function injection); not supported")
        }
        if (fn.receiverTypeReference != null || fn.typeParameters.isNotEmpty()) {
          throw CodemodException("$id: ${fn.name}: extension or generic injected functions are not supported")
        }
        rewriteFunction(src, fn, changes)
        removeAlias(aliasSrc, alias, changes)
      }
    }
  }

  private fun rewriteFunction(src: SourceFile, fn: KtNamedFunction, changes: Changes) {
    val text = src.text
    val head = fn.modifierList?.takeIf { it.text.isNotBlank() }?.textRange?.startOffset
      ?: fn.funKeyword!!.textRange.startOffset
    val indent = indentOf(text, head)
    val annotations = fn.annotationEntries
    val inject = annotations.single { it.shortName?.asString() == "Inject" }
    val moved = annotations.filter { it !== inject }.map { it.text }
    // Visibility describes the declaration, so it moves to the class; anything else (suspend,
    // inline, ...) describes the call and stays on invoke().
    val keywords = fn.modifierList?.node?.getChildren(null).orEmpty()
      .filter { it.elementType is KtModifierKeywordToken }
      .map { it.text }
    val classModifiers = keywords.filter { it in visibilities }
    val invokeModifiers = keywords.filter { it !in visibilities }
    val params = fn.valueParameters.joinToString(",\n") { p ->
      val anns = p.annotationEntries.joinToString("") { "${it.text} " }
      "$indent  ${anns}private val ${p.name}: ${p.typeReference!!.text}"
    }
    val rest = text.substring(fn.valueParameterList!!.textRange.endOffset, fn.textRange.endOffset)
    val invoke = buildString {
      moved.forEach { append("$indent  $it\n") }
      append("$indent  ")
      invokeModifiers.forEach { append("$it ") }
      append("operator fun invoke()")
      // Body text is kept byte-for-byte (re-indenting could alter raw strings); the formatter can
      // re-indent it afterwards.
      append(rest)
    }
    val classText = buildString {
      append("${inject.text}\n")
      append(indent)
      classModifiers.forEach { append("$it ") }
      append(if (params.isEmpty()) "class ${fn.name}() {\n" else "class ${fn.name}(\n$params,\n$indent) {\n")
      append(invoke)
      append("\n$indent}")
    }
    changes.on(src.path).edits += Edit(head, fn.textRange.endOffset, classText)
  }

  private val visibilities = setOf("public", "internal", "private", "protected")

  private fun removeAlias(src: SourceFile, alias: KtTypeAlias, changes: Changes) {
    val text = src.text
    var start = alias.textRange.startOffset
    var end = alias.textRange.endOffset
    // Take the alias's own line(s) and one following blank line with it.
    while (start > 0 && text[start - 1] != '\n') start--
    if (end < text.length && text[end] == '\n') end++
    if (end < text.length && text[end] == '\n') end++
    changes.on(src.path).edits += Edit(start, end, "")
  }
}
