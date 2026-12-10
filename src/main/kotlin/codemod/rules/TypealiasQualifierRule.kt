package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtPrimaryConstructor
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

/**
 * kotlin-inject treats a typealias as its own binding key, so `typealias TmdbShowDataSource =
 * ShowDataSource` and `TraktShowDataSource = ShowDataSource` are distinct. Metro expands aliases,
 * which turns them into duplicate bindings.
 *
 * A typealias is treated as a DI key when it is the declared type of a `@Provides` declaration.
 * Each such alias `A = X` becomes `@Qualifier annotation class A` (same fully qualified name, so
 * existing imports still resolve). Every type reference `A` becomes `X`; in DI positions the
 * declaration is also annotated `@A`. DI positions: `@Provides` return types and parameters,
 * `@Inject`/`@AssistedInject` constructor and function parameters, and abstract members (graph
 * accessors). Supported shapes there are `A`, `Lazy<A>`, `() -> A` and `Provider<A>`; anything else
 * stops the run.
 *
 * Function-type aliases are left alone (see `inject-function`).
 */
class TypealiasQualifierRule : Rule {
  override val id = "typealias-qualifier"
  override val summary = "Typealias binding keys -> @Qualifier annotation classes"

  private class Alias(val source: SourceFile, val decl: KtTypeAlias, val target: String, val targetFqn: String?) {
    val name: String = decl.name!!
  }

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val providedTypeNames = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtCallableDeclaration>()
        .filter { (it is KtNamedFunction || it is KtProperty) && it.hasAnnotation("Provides") }
        .mapNotNull { it.typeReference?.let(::simpleTypeName) }
    }.toSet()

    val topLevelClasses = sources.flatMap { src ->
      src.ktFile.declarations.filterIsInstance<org.jetbrains.kotlin.psi.KtClassOrObject>()
        .mapNotNull { c -> c.name?.let { it to src.ktFile.packageFqName.asString() } }
    }.groupBy({ it.first }, { it.second })

    val aliases = sources.flatMap { src ->
      src.ktFile.declarations.filterIsInstance<KtTypeAlias>()
        .filter { it.name in providedTypeNames && it.typeParameters.isEmpty() }
        .filter { it.getTypeReference()?.typeElement !is KtFunctionType }
        .map { Alias(src, it, it.getTypeReference()!!.text, resolveFqn(src, it.getTypeReference()!!.text, topLevelClasses)) }
    }
    aliases.groupBy { it.name }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
      throw CodemodException("$id: several typealiases named '$it'")
    }
    val byName = aliases.associateBy { it.name }
    if (byName.isEmpty()) return

    for (a in aliases) {
      val change = changes.on(a.source.path)
      val d = a.decl
      // Keep KDoc and modifiers; replace from the `typealias` keyword to the end.
      val keyword = d.node.findChildByType(KtTokens.TYPE_ALIAS_KEYWORD)!!.textRange.startOffset
      val head = d.modifierList?.takeIf { it.text.isNotBlank() }?.textRange?.startOffset ?: keyword
      change.edits += Edit(head, head, "@Qualifier\n" + indentOf(a.source.text, head))
      change.edits += Edit(keyword, d.textRange.endOffset, "annotation class ${a.name}")
      change.addImports += "me.tatarka.inject.annotations.Qualifier"
    }

    for (src in sources) {
      val pkg = src.ktFile.packageFqName.asString()
      val change = changes.on(src.path)
      val annotated = mutableSetOf<Any>()
      for (ref in src.ktFile.collectDescendantsOfType<KtTypeReference>()) {
        if (ref.getParentOfType<KtTypeAlias>(strict = true) != null) continue
        val alias = byName[(ref.typeElement as? KtUserType)?.takeIf { it.qualifier == null && it.typeArguments.isEmpty() }?.referencedName] ?: continue
        val typeElement = ref.typeElement!!
        change.edits += Edit(typeElement.textRange.startOffset, typeElement.textRange.endOffset, alias.target)
        if (alias.targetFqn != null && alias.targetFqn.substringBeforeLast('.') != pkg) change.addImports += alias.targetFqn

        val owner = diOwner(ref) ?: continue
        if (!annotated.add(owner)) continue
        val ownerRef = when (owner) {
          is KtParameter -> owner.typeReference
          is KtCallableDeclaration -> owner.typeReference
          else -> null
        }
        if (ownerRef != ref && !isSupportedWrapper(ownerRef, ref)) {
          throw CodemodException("$id: ${src.path}: '${ownerRef?.text}' wraps ${alias.name} in an unsupported way")
        }
        val at = declarationHead(owner as KtCallableDeclaration)
        val sep = if (owner is KtParameter) " " else "\n" + indentOf(src.text, at)
        change.edits += Edit(at, at, "@${alias.name}$sep")
      }
    }
  }

  /** The declaration a type reference keys a binding for, if it is in a DI position. */
  private fun diOwner(ref: KtTypeReference): Any? {
    val param = ref.getParentOfType<KtParameter>(strict = true)
    if (param != null && param.getParentOfType<KtFunctionType>(strict = true) == null) {
      val fn = param.getParentOfType<KtNamedFunction>(strict = true)
      val ctor = param.getParentOfType<KtPrimaryConstructor>(strict = true)
      return when {
        ctor != null -> {
          val klass = ctor.getContainingClassOrObject() as? KtClass
          param.takeIf { klass != null && (klass.hasAnnotation("Inject") || klass.hasAnnotation("AssistedInject")) }
        }
        fn != null && fn.valueParameters.contains(param) &&
          (fn.hasAnnotation("Provides") || fn.hasAnnotation("Inject")) -> param
        else -> null
      }
    }
    val callable = ref.getParentOfType<KtCallableDeclaration>(strict = true) ?: return null
    if (callable.typeReference == null || !isInside(ref, callable.typeReference!!)) return null
    val abstractMember = when (callable) {
      is KtNamedFunction -> !callable.hasBody() && callable.getParentOfType<KtClass>(true) != null
      is KtProperty -> !callable.hasInitializer() && callable.getter?.hasBody() != true && !callable.isLocal && callable.getParentOfType<KtClass>(true) != null
      else -> false
    }
    return callable.takeIf { it.hasAnnotation("Provides") || abstractMember }
  }

  /** Where an annotation can go: the modifier list, else the keyword/name. Never before KDoc. */
  private fun declarationHead(d: KtCallableDeclaration): Int {
    d.modifierList?.takeIf { it.text.isNotBlank() }?.let { return it.textRange.startOffset }
    return when (d) {
      is KtNamedFunction -> d.funKeyword!!.textRange.startOffset
      is KtProperty -> d.valOrVarKeyword.textRange.startOffset
      is KtParameter -> (d.valOrVarKeyword ?: d.nameIdentifier!!).textRange.startOffset
      else -> d.textRange.startOffset
    }
  }

  private fun isInside(ref: KtTypeReference, outer: KtTypeReference) =
    outer.textRange.contains(ref.textRange)

  private fun isSupportedWrapper(outer: KtTypeReference?, inner: KtTypeReference): Boolean {
    val text = norm(outer?.text ?: return false)
    val name = norm(inner.text)
    return text in setOf("Lazy<$name>", "()->$name", "Provider<$name>")
  }

  private fun simpleTypeName(ref: KtTypeReference): String? =
    (ref.typeElement as? KtUserType)?.takeIf { it.typeArguments.isEmpty() }?.referencedName

  private fun resolveFqn(src: SourceFile, target: String, topLevel: Map<String, List<String>>): String? {
    if (target.contains('<') || target.contains('(')) return null
    if (target.contains('.')) return null // already qualified in source; used as written
    src.ktFile.importDirectives.firstOrNull { it.importedFqName?.shortName()?.asString() == target && it.aliasName == null }
      ?.let { return it.importedFqName!!.asString() }
    val pkg = src.ktFile.packageFqName.asString()
    if (topLevel[target]?.contains(pkg) == true) return "$pkg.$target"
    // kotlin.* or otherwise implicitly visible; nothing to import.
    return topLevel[target]?.singleOrNull()?.let { "$it.$target" }
  }
}
