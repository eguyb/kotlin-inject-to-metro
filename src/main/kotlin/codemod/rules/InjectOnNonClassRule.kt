package codemod.rules

import codemod.Changes
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtAnnotated
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Metro rejects `@Inject` on interfaces and objects. kotlin-inject ignores it on an interface (there's
 * no constructor to call), and an object whose name is never used as a type can't be requested from
 * a graph, so in both cases the annotation does nothing and is removed.
 *
 * Objects that are used as a type are left to `unsupported-patterns`, which stops on them.
 */
class InjectOnNonClassRule : Rule {
  override val id = "inject-non-class"
  override val summary = "Remove @Inject from interfaces, and from objects never used as a type"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val typeNames = typeNamesUsed(sources)
    for (src in sources) {
      val targets: List<KtAnnotated> =
        src.ktFile.collectDescendantsOfType<KtClass>().filter { it.isInterface() } +
          src.ktFile.collectDescendantsOfType<KtObjectDeclaration>().filter { !it.isObjectLiteral() && it.name !in typeNames }
      for (target in targets) {
        val inject = target.annotationEntries.filter { it.isDi("Inject") }.ifEmpty { continue }
        val change = changes.on(src.path)
        inject.forEach { change.edits += removal(src.text, it) }
        change.dropImportsIfUnused += "me.tatarka.inject.annotations.Inject"
        change.dropImportsIfUnused += "dev.zacsweers.metro.Inject"
      }
    }
  }
}
