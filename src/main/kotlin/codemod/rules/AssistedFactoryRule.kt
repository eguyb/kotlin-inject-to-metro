package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.getParentOfType

/**
 * kotlin-inject lets a class take `@Assisted` constructor params and be requested as a function
 * type, e.g. `(Navigator) -> SettingsPresenter`. Metro needs an explicit `@AssistedFactory`.
 *
 * Declarations: `@Inject` becomes `@AssistedInject` and a nested factory is added:
 *
 * ```
 * @AssistedFactory
 * fun interface Factory {
 *   operator fun invoke(navigator: Navigator): SettingsPresenter
 * }
 * ```
 *
 * Consumers: each function type whose parameter types match the class's assisted params (in
 * order) and whose return type is the class becomes `SettingsPresenter.Factory`. `invoke` keeps
 * call sites such as `presenterFactory(navigator)` compiling unchanged. Parameter types are compared
 * as written and with imports applied, so `FormField.Radio` matches `Radio` imported from `FormField`.
 *
 * A `@Provides` function that hands such a parameter on where a function type is still expected
 * (`= p`, `= key to p`, `= Pair(key, p)`) gets `p::invoke`, since a fun interface isn't a function type.
 *
 * A class that already declares a nested `Factory` (a Circuit `Presenter.Factory`, say) stops the
 * run unless [renameExistingFactory] is set; then that class and every reference to it is renamed:
 * `A.Factory` types and expressions, `import ...A.Factory`, and bare `Factory` inside `A` or in files
 * with that import.
 */
class AssistedFactoryRule(private val renameExistingFactory: String? = null) : Rule {
  override val id = "assisted-factory"
  override val summary = "Function-type assisted injection -> @AssistedInject + nested @AssistedFactory"

  private class Assisted(
    val source: SourceFile,
    val klass: KtClass,
    val params: List<KtParameter>,
    topLevel: Map<String, Set<String>>,
  ) {
    val name: String = klass.name!!
    val paramTypes: List<String> = params.map { norm(it.typeReference!!.text) }
    val qualifiedParamTypes: List<String> = params.map { qualifiedType(it.typeReference!!, topLevel) }
  }

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val topLevel = topLevelPackages(sources)
    val assisted = sources.flatMap { source ->
      source.ktFile.collectDescendantsOfType<KtClass>().mapNotNull { klass ->
        val params = klass.primaryConstructorParameters.filter { it.hasAnnotation("Assisted") }
        if (params.isEmpty() || !klass.hasAnnotation("Inject")) null else Assisted(source, klass, params, topLevel)
      }
    }
    if (assisted.isEmpty()) return

    val byName = assisted.groupBy { it.name }
    byName.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
      throw CodemodException("$id: several assisted classes named '$it'; can't match consumers by name")
    }

    renameExistingFactories(sources, assisted, changes)
    for (a in assisted) rewriteDeclaration(a, changes)

    for (source in sources) {
      val rewritten = mutableSetOf<KtFunctionType>()
      for (fn in source.ktFile.collectDescendantsOfType<KtFunctionType>()) {
        if (fn.receiverTypeReference != null) continue
        val returnText = norm(fn.returnTypeReference?.text ?: continue)
        val target = byName[returnText.substringAfterLast('.')]?.single() ?: continue
        val fnParamTypes = fn.parameters.map { norm(it.typeReference?.text ?: "") }
        val fnQualifiedTypes = fn.parameters.map { p -> p.typeReference?.let { qualifiedType(it, topLevel) } ?: "" }
        if (fnParamTypes != target.paramTypes && fnQualifiedTypes != target.qualifiedParamTypes) {
          changes.notes += "$id: ${source.path}: '${fn.text}' returns ${target.name} but doesn't match " +
            "its assisted params ${target.paramTypes}; left unchanged"
          continue
        }
        rewritten += fn
        val change = changes.on(source.path)
        change.edits += Edit(fn.textRange.startOffset, fn.textRange.endOffset, "$returnText.Factory")
        // The parameter types were only named in the function type; their imports may be unused now.
        val words = fn.parameters.flatMap { p -> Regex("\\w+").findAll(p.typeReference?.text.orEmpty()).map { it.value } }.toSet()
        change.dropImportsIfUnused += source.ktFile.importDirectives
          .filter { it.aliasName == null && it.importedFqName?.shortName()?.asString() in words }
          .mapNotNull { it.importedFqName?.asString() }
      }
      if (rewritten.isNotEmpty()) addInvokeWhereFunctionExpected(source, rewritten, changes)
    }
  }

  /**
   * `@Provides fun f(p: (A) -> X): Pair<K, (A) -> Base> = key to p`: `p` is now `X.Factory`, which
   * isn't a function type, so pass `p::invoke`.
   */
  private fun addInvokeWhereFunctionExpected(source: SourceFile, rewritten: Set<KtFunctionType>, changes: Changes) {
    for (fn in source.ktFile.collectDescendantsOfType<KtNamedFunction>()) {
      if (!fn.hasAnnotation("Provides")) continue
      val body = fn.bodyExpression?.takeIf { !fn.hasBlockBody() } ?: continue
      val returned = fn.typeReference ?: continue
      val expected = (returned.typeElement as? KtUserType)?.takeIf { it.referencedName == "Pair" }
        ?.typeArguments?.getOrNull(1)?.typeReference ?: returned
      val expectedFn = expected.typeElement as? KtFunctionType ?: continue
      if (expectedFn in rewritten) continue
      val value = when {
        body is KtBinaryExpression && body.operationReference.getReferencedName() == "to" -> body.right
        body is KtCallExpression && body.calleeExpression?.text == "Pair" -> body.valueArguments.getOrNull(1)?.getArgumentExpression()
        else -> body
      } as? KtNameReferenceExpression ?: continue
      val param = fn.valueParameters.firstOrNull { it.name == value.getReferencedName() } ?: continue
      if (param.typeReference?.typeElement !in rewritten) continue
      changes.on(source.path).edits += Edit(value.textRange.endOffset, value.textRange.endOffset, "::invoke")
    }
  }

  private fun renameExistingFactories(sources: List<SourceFile>, assisted: List<Assisted>, changes: Changes) {
    val clashing = assisted.filter { a -> a.klass.body?.declarations?.any { it.name == "Factory" } == true }
    if (clashing.isEmpty()) return
    val newName = renameExistingFactory ?: throw CodemodException(
      "$id: these assisted classes already declare a member named Factory; pass " +
        "--rename-existing-factory <Name> to rename it:\n" +
        clashing.joinToString("\n") { "  ${it.source.path}: ${it.name}" },
    )
    val problems = mutableListOf<String>()
    val allClassNames = sources.flatMap { s -> s.ktFile.collectDescendantsOfType<KtClassOrObject>().mapNotNull { it.name } }
      .groupingBy { it }.eachCount()
    for (a in clashing) {
      val members = a.klass.body!!.declarations
      if (members.any { it.name == newName }) problems += "  ${a.source.path}: ${a.name} already declares $newName"
      if (members.any { it.name == "Factory" && it !is KtClassOrObject }) {
        problems += "  ${a.source.path}: ${a.name}.Factory isn't a class or object"
      }
      if ((allClassNames[a.name] ?: 0) > 1) problems += "  ${a.source.path}: several classes are named ${a.name}"
    }
    if (problems.isNotEmpty()) {
      throw CodemodException("$id: can't rename the existing Factory to $newName:\n" + problems.joinToString("\n"))
    }

    val owners = clashing.map { it.name }.toSet()
    for (source in sources) {
      val starts = mutableSetOf<Int>()
      fun rename(name: KtNameReferenceExpression) {
        val range = name.getReferencedNameElement().textRange
        if (starts.add(range.startOffset)) changes.on(source.path).edits += Edit(range.startOffset, range.endOffset, newName)
      }
      val file = source.ktFile

      // `import ...A.Factory`: rename it, and bare `Factory` in this file means that class.
      var importsFactory = false
      for (d in file.importDirectives) {
        val ref = d.importedReference as? KtDotQualifiedExpression ?: continue
        val last = ref.selectorExpression as? KtNameReferenceExpression ?: continue
        val owner = (ref.receiverExpression as? KtDotQualifiedExpression)?.selectorExpression ?: ref.receiverExpression
        if (last.getReferencedName() != "Factory" || d.aliasName != null || d.isAllUnder) continue
        if ((owner as? KtNameReferenceExpression)?.getReferencedName() !in owners) continue
        rename(last)
        importsFactory = true
      }

      for (name in file.collectDescendantsOfType<KtNameReferenceExpression>()) {
        if (name.getReferencedName() != "Factory" || name.getParentOfType<org.jetbrains.kotlin.psi.KtImportDirective>(true) != null) continue
        val qualifier = qualifierName(name)
        when {
          qualifier != null -> if (qualifier in owners) rename(name)
          isQualified(name) -> Unit
          importsFactory -> rename(name)
          name.getParentOfType<KtClass>(true)?.let { enclosingOwner(it, owners) } == true -> rename(name)
        }
      }
      for (a in clashing.filter { it.source.path == source.path }) {
        val existing = a.klass.body!!.declarations.single { it.name == "Factory" } as KtClassOrObject
        val id = existing.nameIdentifier!!.textRange
        if (starts.add(id.startOffset)) changes.on(source.path).edits += Edit(id.startOffset, id.endOffset, newName)
      }
    }
  }

  /** `A` in `A.Factory` (type or expression), or null when [name] isn't qualified by a simple name. */
  private fun qualifierName(name: KtNameReferenceExpression): String? {
    val parent = name.parent
    if (parent is KtUserType) return parent.qualifier?.referencedName
    val selector = if (parent is KtCallExpression && parent.calleeExpression == name) parent else name
    val dot = selector.parent as? KtDotQualifiedExpression ?: return null
    if (dot.selectorExpression != selector) return null
    val receiver = dot.receiverExpression
    return ((receiver as? KtDotQualifiedExpression)?.selectorExpression ?: receiver)
      .let { (it as? KtNameReferenceExpression)?.getReferencedName() }
  }

  private fun isQualified(name: KtNameReferenceExpression): Boolean {
    val parent = name.parent
    if (parent is KtUserType) return parent.qualifier != null
    val selector = if (parent is KtCallExpression && parent.calleeExpression == name) parent else name
    return (selector.parent as? KtDotQualifiedExpression)?.selectorExpression == selector
  }

  private fun enclosingOwner(klass: KtClass, owners: Set<String>): Boolean {
    var c: KtClassOrObject? = klass
    while (c != null) {
      if (c is KtClass && c.name in owners && c.hasAnnotation("Inject")) return true
      c = c.getParentOfType<KtClassOrObject>(true)
    }
    return false
  }

  private fun rewriteDeclaration(a: Assisted, changes: Changes) {
    val klass = a.klass
    if (klass.typeParameters.isNotEmpty()) throw CodemodException("$id: ${a.name} is generic; not supported")
    val change = changes.on(a.source.path)
    val inject = klass.annotationEntries.single { it.isDi("Inject") }
    change.edits += Edit(inject.textRange.startOffset, inject.textRange.endOffset, "@AssistedInject")

    val text = a.source.text
    val lineStart = text.lastIndexOf('\n', klass.textRange.startOffset - 1) + 1
    val classIndent = text.substring(lineStart).takeWhile { it == ' ' || it == '\t' }
    val indent = "$classIndent  "
    val args = a.params.joinToString(", ") { "${it.name}: ${it.typeReference!!.text}" }
    val factory = listOf(
      "$indent@AssistedFactory",
      "${indent}fun interface Factory {",
      "$indent  operator fun invoke($args): ${a.name}",
      "$indent}",
    ).joinToString("\n")

    val body = klass.body
    if (body?.rBrace != null) {
      val at = body.rBrace!!.textRange.startOffset
      val hasMembers = body.declarations.isNotEmpty()
      change.edits += Edit(at, at, (if (hasMembers) "\n" else "") + factory + "\n" + classIndent)
      if (!hasMembers) {
        // `{}` or `{ }`: normalise to a block with the factory inside.
        val lb = body.lBrace!!.textRange.endOffset
        change.edits += Edit(lb, at, "\n")
      }
    } else {
      val end = klass.textRange.endOffset
      change.edits += Edit(end, end, " {\n$factory\n$classIndent}")
    }

    change.addImports += "dev.zacsweers.metro.AssistedFactory"
    change.addImports += "dev.zacsweers.metro.AssistedInject"
    change.dropImportsIfUnused += "me.tatarka.inject.annotations.Inject"
  }
}

internal fun norm(type: String) = type.replace(Regex("\\s+"), "")

internal fun org.jetbrains.kotlin.psi.KtAnnotated.hasAnnotation(shortName: String) =
  annotationEntries.any { it.isDi(shortName) }

private val diPackages = setOf("me.tatarka.inject.annotations", "dev.zacsweers.metro")

/**
 * Whether this annotation is kotlin-inject's or Metro's [shortName]: written fully qualified, or
 * imported from one of those packages. Matching the short name alone would also catch Dagger's
 * `@Inject`, `@Provides`, `@Component` and `@Assisted` in a codebase that mixes frameworks.
 */
internal fun org.jetbrains.kotlin.psi.KtAnnotationEntry.isDi(shortName: String): Boolean {
  val written = typeReference?.text?.replace(Regex("\\s+"), "") ?: return false
  if (diPackages.any { written == "$it.$shortName" }) return true
  if (written != shortName) return false
  return containingKtFile.importDirectives.any { d ->
    val fq = d.importedFqName?.asString() ?: return@any false
    if (d.isAllUnder) fq in diPackages else d.aliasName == null && diPackages.any { fq == "$it.$shortName" }
  }
}
