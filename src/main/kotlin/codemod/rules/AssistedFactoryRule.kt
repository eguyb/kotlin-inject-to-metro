package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtFunctionType
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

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
 * call sites such as `presenterFactory(navigator)` compiling unchanged.
 */
class AssistedFactoryRule : Rule {
  override val id = "assisted-factory"
  override val summary = "Function-type assisted injection -> @AssistedInject + nested @AssistedFactory"

  private class Assisted(val source: SourceFile, val klass: KtClass, val params: List<KtParameter>) {
    val name: String = klass.name!!
    val paramTypes: List<String> = params.map { norm(it.typeReference!!.text) }
  }

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val assisted = sources.flatMap { source ->
      source.ktFile.collectDescendantsOfType<KtClass>().mapNotNull { klass ->
        val params = klass.primaryConstructorParameters.filter { it.hasAnnotation("Assisted") }
        if (params.isEmpty() || !klass.hasAnnotation("Inject")) null else Assisted(source, klass, params)
      }
    }
    if (assisted.isEmpty()) return

    val byName = assisted.groupBy { it.name }
    byName.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
      throw CodemodException("$id: several assisted classes named '$it'; can't match consumers by name")
    }

    for (a in assisted) rewriteDeclaration(a, changes)

    for (source in sources) {
      for (fn in source.ktFile.collectDescendantsOfType<KtFunctionType>()) {
        if (fn.receiverTypeReference != null) continue
        val returnText = norm(fn.returnTypeReference?.text ?: continue)
        val target = byName[returnText.substringAfterLast('.')]?.single() ?: continue
        val fnParamTypes = fn.parameters.map { norm(it.typeReference?.text ?: "") }
        if (fnParamTypes != target.paramTypes) {
          changes.notes += "$id: ${source.path}: '${fn.text}' returns ${target.name} but doesn't match " +
            "its assisted params ${target.paramTypes}; left unchanged"
          continue
        }
        changes.on(source.path).edits += Edit(fn.textRange.startOffset, fn.textRange.endOffset, "$returnText.Factory")
      }
    }
  }

  private fun rewriteDeclaration(a: Assisted, changes: Changes) {
    val klass = a.klass
    if (klass.typeParameters.isNotEmpty()) throw CodemodException("$id: ${a.name} is generic; not supported")
    if (klass.body?.declarations?.any { it.name == "Factory" } == true) {
      throw CodemodException("$id: ${a.name} already declares a member named Factory")
    }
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
