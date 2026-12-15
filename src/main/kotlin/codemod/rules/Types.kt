package codemod.rules

import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/** Packages that declare each top-level class, object or typealias name in the tree. */
internal fun topLevelPackages(sources: List<SourceFile>): Map<String, Set<String>> = sources.flatMap { src ->
  val pkg = src.ktFile.packageFqName.asString()
  src.ktFile.declarations.filter { it is KtClassOrObject || it is KtTypeAlias }.mapNotNull { d -> d.name?.let { it to pkg } }
}.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

/**
 * [ref] with whitespace removed and each name's first segment replaced by what it refers to: the
 * import it names, or the file's own package when the tree declares it there. Other names (kotlin.*,
 * star imports) stay as written. `FormField.RadioButtonBooleanGroup` (with `FormField` imported) and
 * `RadioButtonBooleanGroup` (imported as `...FormField.RadioButtonBooleanGroup`) give the same text.
 * Syntax only: it reads imports, not types.
 */
internal fun qualifiedType(ref: KtTypeReference, topLevel: Map<String, Set<String>>): String {
  val file = ref.containingKtFile
  val pkg = file.packageFqName.asString()
  val base = ref.textRange.startOffset
  val text = StringBuilder(ref.text)
  val heads = ref.collectDescendantsOfType<KtUserType>().filter { it.qualifier == null }
  for (head in heads.sortedByDescending { it.textRange.startOffset }) {
    val name = head.referencedName ?: continue
    val nameRange = head.referenceExpression?.textRange ?: continue
    val imported = file.importDirectives.firstOrNull { d ->
      !d.isAllUnder && (d.aliasName ?: d.importedFqName?.shortName()?.asString()) == name
    }?.importedFqName?.asString()
    val resolved = imported ?: if (topLevel[name]?.contains(pkg) == true && pkg.isNotEmpty()) "$pkg.$name" else continue
    text.replace(nameRange.startOffset - base, nameRange.endOffset - base, resolved)
  }
  return norm(text.toString())
}
