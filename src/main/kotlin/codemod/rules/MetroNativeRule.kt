package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.psi.KtAnnotationEntry
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * Final stage, optional: swap the kotlin-inject annotations that Metro's interop has been reading
 * for Metro's own, so the kotlin-inject runtime and `includeKotlinInject()` can be removed.
 *
 * - `import me.tatarka.inject.annotations.X` -> `import dev.zacsweers.metro.X` for annotations with
 *   the same meaning: Inject, Provides, IntoSet, Qualifier, Scope, Assisted, AssistedFactory.
 * - `@Component` -> `@DependencyGraph` (kotlin-inject's component is Metro's graph).
 * - `@dev.zacsweers.metro.Provides`, written fully qualified by `component-factory` to avoid the
 *   kotlin-inject clash, is shortened to `@Provides`. `@dev.zacsweers.metro.Named` likewise, unless
 *   the file has another `Named` of its own.
 *
 * Stops on `@IntoMap` (kotlin-inject returns a Pair; Metro uses map keys) and on wildcard imports.
 */
class MetroNativeRule : Rule {
  override val id = "metro-native"
  override val summary = "kotlin-inject annotations -> Metro annotations (drops the interop dependency)"

  private val kiPackage = "me.tatarka.inject.annotations"
  private val sameName = setOf("Inject", "Provides", "IntoSet", "Qualifier", "Scope", "Assisted", "AssistedFactory")

  override fun run(sources: List<SourceFile>, changes: Changes) {
    for (src in sources) {
      val imports = src.ktFile.importDirectives
      val kiImports = imports.filter { it.importedFqName?.parent()?.asString() == kiPackage || it.importPath?.pathStr == "$kiPackage.*" }
      if (kiImports.isEmpty() && "@dev.zacsweers.metro." !in src.text) continue
      val change = changes.on(src.path)
      val existing = imports.mapNotNull { it.importedFqName?.asString() }.toSet()
      for (directive in kiImports) {
        if (directive.isAllUnder) throw CodemodException("$id: ${src.path}: wildcard import of $kiPackage")
        if (directive.aliasName != null) throw CodemodException("$id: ${src.path}: aliased import ${directive.text}")
        val name = directive.importedFqName!!.shortName().asString()
        val replacement = when (name) {
          in sameName -> "dev.zacsweers.metro.$name"
          "Component" -> "dev.zacsweers.metro.DependencyGraph"
          "IntoMap" -> throw CodemodException("$id: ${src.path}: @IntoMap needs a Metro map key; migrate it by hand first")
          else -> throw CodemodException("$id: ${src.path}: no Metro equivalent for $kiPackage.$name")
        }
        var end = directive.textRange.endOffset
        if (end < src.text.length && src.text[end] == '\n') end++
        change.edits += Edit(directive.textRange.startOffset, end, "")
        if (replacement !in existing) change.addImports += replacement
      }
      val importsComponent = kiImports.any { it.importedFqName?.shortName()?.asString() == "Component" }
      val otherNamed = imports.any { it.importedFqName?.shortName()?.asString() == "Named" && it.importedFqName?.asString() != "dev.zacsweers.metro.Named" } ||
        src.ktFile.collectDescendantsOfType<org.jetbrains.kotlin.psi.KtClassOrObject>().any { it.name == "Named" }
      for (entry in src.ktFile.collectDescendantsOfType<KtAnnotationEntry>()) {
        val text = entry.typeReference?.text ?: continue
        when {
          importsComponent && text == "Component" -> change.edits += replaceName(entry, "DependencyGraph")
          text == "dev.zacsweers.metro.Provides" -> {
            change.edits += replaceName(entry, "Provides")
            if ("dev.zacsweers.metro.Provides" !in existing) change.addImports += "dev.zacsweers.metro.Provides"
          }
          text == "dev.zacsweers.metro.Named" && !otherNamed -> {
            change.edits += replaceName(entry, "Named")
            if ("dev.zacsweers.metro.Named" !in existing) change.addImports += "dev.zacsweers.metro.Named"
          }
        }
      }
    }
  }

  private fun replaceName(entry: KtAnnotationEntry, name: String): Edit {
    val ref = entry.typeReference!!
    return Edit(ref.textRange.startOffset, ref.textRange.endOffset, name)
  }
}
