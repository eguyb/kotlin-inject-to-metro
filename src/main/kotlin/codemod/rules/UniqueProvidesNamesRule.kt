package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * kotlin-inject allows several `@Provides` declarations with the same name in one class, told apart
 * by receiver or parameters; its README's alias idiom is `val Impl.bind: Api @Provides get() = this`.
 *
 * Metro requires the names to be unique. It reports the clash when `@Provides` is on the property or
 * function, but in Metro 1.6.1 not when it's on the getter: the declarations then silently collapse
 * into one, dropping bindings or multibinding contributions.
 *
 * Renames each clashing declaration by appending its receiver type (or, without a receiver, its
 * type), e.g. `bind` -> `bindFoo`, `bindBar`. Stops if the name is used anywhere other than these
 * declarations, if a declaration is `override` or `open`, or if the new names would clash.
 */
class UniqueProvidesNamesRule : Rule {
  override val id = "unique-provides-names"
  override val summary = "Rename @Provides declarations that share a name in one class (Metro needs unique names)"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val all = sources.flatMap { src -> src.ktFile.collectDescendantsOfType<KtClassOrObject>().map { src to it } }
    for ((src, klass) in all) {
      val provides = klass.declarations.filterIsInstance<KtCallableDeclaration>().filter { it.isProvides() }
      for ((name, group) in provides.groupBy { it.name!! }) {
        if (group.size < 2) continue
        val where = "${src.path}: ${klass.name}.$name"
        if (group.any { it.hasModifier(KtTokens.OVERRIDE_KEYWORD) || it.hasModifier(KtTokens.OPEN_KEYWORD) }) {
          throw CodemodException("$id: $where: several @Provides named '$name', and one is override or open; rename by hand")
        }
        val newNames = group.map { name + suffix(it) }
        val existing = klass.declarations.mapNotNull { it.name }.toSet()
        if (newNames.toSet().size != newNames.size || newNames.any { it in existing }) {
          throw CodemodException("$id: $where: several @Provides named '$name'; can't derive distinct names ($newNames)")
        }
        if (referenceCount(sources, name) > declarationCount(sources, name)) {
          throw CodemodException("$id: $where: several @Provides named '$name', and the name is used elsewhere; rename by hand")
        }
        for ((decl, newName) in group.zip(newNames)) {
          val id = decl.nameIdentifier!!
          changes.on(src.path).edits += Edit(id.textRange.startOffset, id.textRange.endOffset, newName)
        }
      }
    }
  }

  private fun suffix(decl: KtCallableDeclaration): String {
    val type = decl.receiverTypeReference?.text ?: decl.typeReference?.text
      ?: throw CodemodException("$id: ${decl.name}: no receiver or explicit type to name it by")
    return type.substringBefore('<').removeSuffix("?").substringAfterLast('.').trim()
      .replaceFirstChar { it.uppercase() }
  }

  private fun KtCallableDeclaration.isProvides(): Boolean = hasAnnotation("Provides") ||
    (this is KtProperty && getter?.annotationEntries.orEmpty().any { it.isDi("Provides") })

  private fun referenceCount(sources: List<SourceFile>, name: String): Int {
    val word = Regex("\\b${Regex.escape(name)}\\b")
    return sources.sumOf { word.findAll(it.text).count() }
  }

  private fun declarationCount(sources: List<SourceFile>, name: String): Int = sources.sumOf { src ->
    src.ktFile.collectDescendantsOfType<KtCallableDeclaration>().count {
      (it is KtNamedFunction || it is KtProperty) && it.name == name
    }
  }
}
