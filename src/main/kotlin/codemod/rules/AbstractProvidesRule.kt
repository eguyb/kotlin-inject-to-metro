package codemod.rules

import codemod.Changes
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject

/**
 * kotlin-inject allows a body-less `@Provides` member (usually `@get:Provides val x: T`) in a
 * component interface: "the component supplies this". Metro requires `@Provides` declarations to
 * have bodies, so the member becomes a plain accessor.
 *
 * Whatever implements it keeps providing it:
 * - A constructor parameter of the component becomes a `@Provides` graph-factory parameter (see
 *   `component-factory`).
 * - An `override` with a body, in a class or interface that inherits the member, gets `@Provides`.
 *   Since kotlin-inject 0.6.2 such an override provides even without the annotation, and Metro
 *   doesn't inherit `@Provides`.
 */
class AbstractProvidesRule : Rule {
  override val id = "abstract-provides"
  override val summary = "Body-less @Provides members -> plain accessors; their overrides keep providing"

  private val providesImport = "me.tatarka.inject.annotations.Provides"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    // Owner simple name -> names of the members whose @Provides was removed.
    val stripped = mutableMapOf<String, MutableSet<String>>()
    for (src in sources) {
      for (decl in src.ktFile.collectDescendantsOfType<KtCallableDeclaration>()) {
        val abstract = when (decl) {
          is KtProperty -> !decl.hasInitializer() && !decl.hasDelegate() && decl.getter?.hasBody() != true
          is KtNamedFunction -> !decl.hasBody()
          else -> false
        }
        if (!abstract) continue
        val provides = decl.annotationEntries.filter { it.isDi("Provides") }
        for (entry in provides) changes.on(src.path).edits += removal(src.text, entry)
        if (provides.isNotEmpty()) {
          changes.on(src.path).dropImportsIfUnused += providesImport
          decl.containingClassOrObject?.name?.let { stripped.getOrPut(it) { mutableSetOf() } += decl.name!! }
        }
      }
    }
    if (stripped.isEmpty()) return

    val classes = sources.flatMap { src -> src.ktFile.collectDescendantsOfType<KtClassOrObject>().map { src to it } }
    val supertypes = classes.groupBy({ it.second.name.orEmpty() }) { (_, c) ->
      c.superTypeListEntries.mapNotNull { it.typeReference?.text?.substringBefore('<')?.substringAfterLast('.')?.trim() }
    }.mapValues { (_, lists) -> lists.flatten().toSet() }

    fun ancestors(name: String): Set<String> {
      val seen = mutableSetOf<String>()
      val queue = ArrayDeque(supertypes[name].orEmpty())
      while (queue.isNotEmpty()) {
        val next = queue.removeFirst()
        if (seen.add(next)) queue += supertypes[next].orEmpty()
      }
      return seen
    }

    for ((src, klass) in classes) {
      val inherited = ancestors(klass.name.orEmpty()).flatMap { stripped[it].orEmpty() }.toSet()
      if (inherited.isEmpty()) continue
      for (decl in klass.declarations.filterIsInstance<KtCallableDeclaration>()) {
        if (!decl.hasModifier(KtTokens.OVERRIDE_KEYWORD) || decl.name !in inherited) continue
        val hasBody = when (decl) {
          is KtProperty -> decl.hasInitializer() || decl.hasDelegate() || decl.getter?.hasBody() == true
          is KtNamedFunction -> decl.hasBody()
          else -> false
        }
        val alreadyProvides = decl.annotationEntries.any { it.isDi("Provides") } ||
          (decl as? KtProperty)?.getter?.annotationEntries.orEmpty().any { it.isDi("Provides") }
        if (!hasBody || alreadyProvides) continue
        val at = decl.modifierList?.textRange?.startOffset ?: decl.textRange.startOffset
        val annotation = if (decl is KtProperty) "@get:Provides " else "@Provides "
        val change = changes.on(src.path)
        change.edits += Edit(at, at, annotation)
        change.addImports += providesImport
      }
    }
  }
}

/** Removes an element (an annotation, a modifier) and the whitespace that follows it. */
internal fun removal(text: String, element: PsiElement): Edit {
  var end = element.textRange.endOffset
  while (end < text.length && text[end].isWhitespace()) end++
  return Edit(element.textRange.startOffset, end, "")
}
