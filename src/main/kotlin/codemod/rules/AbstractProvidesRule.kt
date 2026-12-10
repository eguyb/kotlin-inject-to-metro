package codemod.rules

import codemod.Changes
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * kotlin-inject allows a body-less `@Provides` member (usually `@get:Provides val x: T`) in a
 * component interface: "the component supplies this". The root component then implements it with
 * a constructor parameter. Metro requires `@Provides` declarations to have bodies; the value now
 * arrives as a `@Provides` graph-factory parameter (see `component-factory`), so the member
 * becomes a plain accessor.
 */
class AbstractProvidesRule : Rule {
  override val id = "abstract-provides"
  override val summary = "Body-less @Provides members -> plain accessors"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    for (src in sources) {
      for (decl in src.ktFile.collectDescendantsOfType<KtCallableDeclaration>()) {
        val abstract = when (decl) {
          is KtProperty -> !decl.hasInitializer() && !decl.hasDelegate() && decl.getter?.hasBody() != true
          is KtNamedFunction -> !decl.hasBody()
          else -> false
        }
        if (!abstract) continue
        val provides = decl.annotationEntries.filter { it.shortName?.asString() == "Provides" }
        for (entry in provides) changes.on(src.path).edits += removal(src.text, entry)
        if (provides.isNotEmpty()) changes.on(src.path).dropImportsIfUnused += "me.tatarka.inject.annotations.Provides"
      }
    }
  }
}

/** Removes an annotation entry and the whitespace that follows it (e.g. its trailing newline + indent). */
internal fun removal(text: String, entry: KtAnnotationEntry): Edit {
  var end = entry.textRange.endOffset
  while (end < text.length && text[end].isWhitespace()) end++
  return Edit(entry.textRange.startOffset, end, "")
}
