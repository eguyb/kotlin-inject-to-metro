package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Check only, run first: kotlin-inject patterns Metro has no equivalent for and the codemod can't
 * decide how to rewrite. The run stops and lists every occurrence, so they can be handled before
 * anything is changed.
 *
 * - `@Inject object X` whose name is used as a type somewhere in the tree: kotlin-inject provides the
 *   object itself. Metro rejects `@Inject` on objects and doesn't bind objects implicitly, so a graph
 *   that needs `X` must provide it (`@Provides fun x(): X = X`). Which graphs need it is a
 *   whole-graph question. An object never used as a type can't be requested, so `inject-non-class`
 *   drops its `@Inject` instead.
 */
class UnsupportedPatternsRule : Rule {
  override val id = "unsupported-patterns"
  override val summary = "Check: stop on kotlin-inject patterns with no Metro equivalent (@Inject object used as a type, @Inject inner class)"

  override fun run(sources: List<SourceFile>, changes: Changes) {
    fun SourceFile.line(offset: Int) = text.substring(0, offset).count { c -> c == '\n' } + 1
    val typeNames = typeNamesUsed(sources)
    val found = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtObjectDeclaration>()
        .filter { !it.isObjectLiteral() && it.hasAnnotation("Inject") && it.name in typeNames }
        .map {
          "${src.path}:${src.line(it.textRange.startOffset)} @Inject object ${it.name}: Metro can't inject objects. " +
            "Remove @Inject and add `@Provides fun x(): X = X` to the graphs that need it"
        } +
        src.ktFile.collectDescendantsOfType<KtClass>()
          .filter { it.isInner() && (it.hasAnnotation("Inject") || it.primaryConstructor?.hasAnnotation("Inject") == true) }
          .map {
            "${src.path}:${src.line(it.textRange.startOffset)} @Inject inner class ${it.name}: Metro 1.6.1's compiler " +
              "crashes on it. Make it a nested (not inner) class that takes the outer instance as a parameter"
          }
    }
    if (found.isNotEmpty()) {
      throw CodemodException("$id: no Metro equivalent; change these and rerun:\n  " + found.joinToString("\n  "))
    }
  }
}

/** Every name used in a type position (including qualifiers such as `X` in `X.Y`) anywhere in the tree. */
internal fun typeNamesUsed(sources: List<SourceFile>): Set<String> =
  sources.flatMap { src -> src.ktFile.collectDescendantsOfType<KtUserType>().mapNotNull { it.referencedName } }.toSet()
