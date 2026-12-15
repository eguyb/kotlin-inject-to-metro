package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

/**
 * kotlin-inject reads a qualifier written on a type, `fun parser(): @TestoQr Parser`, the same as one on
 * the declaration. Metro reads only the declaration, so the binding loses its qualifier and requests
 * for `@TestoQr Parser` fail with a missing binding.
 *
 * Moves qualifiers (annotation classes the tree declares with kotlin-inject's or Metro's `@Qualifier`)
 * from the declared type of a function, property or parameter onto that declaration:
 * `@TestoQr fun parser(): Parser`. A property whose `@Provides` uses a use-site target keeps it:
 * `@get:Provides val p: @Q T` becomes `@get:Q @get:Provides val p: T`.
 *
 * Stops on a qualifier nested inside the type (`Lazy<@Q T>`, `() -> @Q T`), and on one whose `@Target`
 * doesn't allow the declaration it would move to.
 */
class TypeQualifierRule : Rule {
  override val id = "type-qualifier"
  override val summary = "Qualifiers written on a type (fun f(): @Q T) -> on the declaration (@Q fun f(): T)"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val qualifiers = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtClass>()
        .filter { it.isAnnotation() && it.hasAnnotation("Qualifier") }
    }.groupBy { it.name.orEmpty() }
    if (qualifiers.isEmpty()) return

    val problems = mutableListOf<String>()
    for (src in sources) {
      fun where(e: KtAnnotationEntry) = "${src.path}:${src.text.substring(0, e.textRange.startOffset).count { it == '\n' } + 1}"
      for (ref in src.ktFile.collectDescendantsOfType<KtTypeReference>()) {
        val entries = ref.annotationEntries.filter { it.shortName?.asString() in qualifiers }
        if (entries.isEmpty()) continue
        val owner = ref.parent as? KtCallableDeclaration
        val inFunctionType = owner is KtParameter && owner.getParentOfType<KtFunctionType>(strict = true) != null
        if (owner == null || owner.typeReference != ref || inFunctionType) {
          // Name the whole declared type, not just the nested reference that carries the qualifier.
          val outer = generateSequence(ref) { it.parent?.getParentOfType<KtTypeReference>(strict = false) }.last()
          entries.forEach { problems += "${where(it)} ${it.text} inside '${outer.text}': move it by hand" }
          continue
        }
        val target = when (owner) {
          is KtParameter -> "VALUE_PARAMETER"
          is KtNamedFunction -> "FUNCTION"
          is KtProperty -> if (owner.usesGetterTarget()) "PROPERTY_GETTER" else "PROPERTY"
          else -> null
        }
        val disallowed = entries.filter { e ->
          val decl = qualifiers.getValue(e.shortName!!.asString())
          target == null || decl.size != 1 || !decl.single().allowsTarget(target)
        }
        if (disallowed.isNotEmpty()) {
          disallowed.forEach { problems += "${where(it)} ${it.text}: its @Target doesn't allow $target, or several qualifiers share the name" }
          continue
        }
        val change = changes.on(src.path)
        entries.forEach { change.edits += removal(src.text, it) }
        val at = declarationHead(owner)
        val prefix = if (owner is KtProperty && owner.usesGetterTarget()) "@get:" else "@"
        val written = entries.joinToString(" ") { prefix + it.text.removePrefix("@") }
        val sep = if (owner is KtParameter) " " else "\n" + indentOf(src.text, at)
        change.edits += Edit(at, at, written + sep)
      }
    }
    if (problems.isNotEmpty()) {
      throw CodemodException("$id: can't move these qualifiers onto their declaration; change them and rerun:\n  " + problems.joinToString("\n  "))
    }
  }

  private fun KtProperty.usesGetterTarget() =
    annotationEntries.any { it.useSiteTarget?.text == "get" && it.isDi("Provides") }

  /** No `@Target` means Kotlin's defaults, which include all three declaration kinds used here. */
  private fun KtClass.allowsTarget(target: String): Boolean {
    val t = annotationEntries.firstOrNull { it.shortName?.asString() == "Target" } ?: return true
    return t.valueArguments.any { it.getArgumentExpression()?.text?.substringAfterLast('.') == target }
  }
}

/** Where an annotation can go: the modifier list, else the keyword or name. Never before KDoc. */
internal fun declarationHead(d: KtCallableDeclaration): Int {
  d.modifierList?.takeIf { it.text.isNotBlank() }?.let { return it.textRange.startOffset }
  return when (d) {
    is KtNamedFunction -> d.funKeyword!!.textRange.startOffset
    is KtProperty -> d.valOrVarKeyword.textRange.startOffset
    is KtParameter -> (d.valOrVarKeyword ?: d.nameIdentifier!!).textRange.startOffset
    else -> d.textRange.startOffset
  }
}
