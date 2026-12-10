package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.FileChange
import codemod.Rule
import codemod.SourceFile
import java.nio.file.Path
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * kotlin-inject components take their inputs as constructor parameters and are created with a
 * KSP-generated `create(...)`. Metro graphs can't have constructors.
 *
 * For each `@Component` class with a primary constructor (or a companion used for `create`):
 *
 * - Parameters annotated `@Component` name the parent. The class becomes a `@GraphExtension` with
 *   a nested `@GraphExtension.Factory`, and the parent class gets an accessor for that factory.
 * - Other parameters become `@Provides` parameters of a nested factory, in the original order and
 *   with the original names. kotlin-inject's `@Provides` can't target value parameters, so
 *   Metro's is used, fully qualified to avoid clashing with the kotlin-inject import.
 *   A non-`override` `val` also stays readable as an abstract member that Metro implements
 *   (`private` becomes `protected`, as Kotlin has no private abstract).
 * - Roots always get a `@DependencyGraph.Factory`, even with no inputs: Metro then makes the graph's
 *   companion implement it, so `X.create(...)` keeps working at existing (Kotlin and Swift) call
 *   sites with no shim. See Metro's `GraphFactoryFirSupertypeGenerator`.
 * - Imports of kotlin-inject's generated `create` extension (`import <component package>.create`)
 *   are removed everywhere: `create` is now a companion member.
 * - Extensions get a companion `create(...)` shim with the original parameter list, since Metro
 *   generates no creator for them. Without a companion (kotlin-inject's default `KClass<X>.create`),
 *   a `KClass<X>.create(...)` extension is generated instead.
 */
class ComponentFactoryRule : Rule {
  override val id = "component-factory"
  override val summary = "Component constructors -> @DependencyGraph.Factory / @GraphExtension + create() shims"

  private class Component(val source: SourceFile, val klass: KtClass) {
    val name: String = klass.name!!
    val pkg: String = source.ktFile.packageFqName.asString()
    val params: List<KtParameter> = klass.primaryConstructorParameters
    val parentParams = params.filter { it.hasAnnotation("Component") }
    val inputs = params - parentParams.toSet()
  }

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val components = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtClass>()
        .filter { it.hasAnnotation("Component") && !it.isInterface() }
        .map { Component(src, it) }
    }
    val generatedCreates = components.map { "${it.pkg}.create" }.toSet()
    for (src in sources) {
      for (directive in src.ktFile.importDirectives) {
        if (directive.importedFqName?.asString() !in generatedCreates || directive.aliasName != null) continue
        var end = directive.textRange.endOffset
        if (end < src.text.length && src.text[end] == '\n') end++
        changes.on(src.path).edits += Edit(directive.textRange.startOffset, end, "")
      }
    }
    for (c in components) {
      // Already migrated: no constructor and a nested factory present.
      if (c.klass.primaryConstructor == null && c.klass.body?.declarations?.any { it.name == "Factory" } == true) continue
      if (c.parentParams.size > 1) throw CodemodException("$id: ${c.name} has several parent components")
      val parent = c.parentParams.singleOrNull()?.let { p -> resolveParent(c, p, components) }
      rewrite(c, parent, changes)
    }
  }

  private fun resolveParent(child: Component, param: KtParameter, all: List<Component>): Component {
    val typeName = param.typeReference!!.text.substringAfterLast('.')
    val candidates = all.filter { it.name == typeName }
    if (candidates.isEmpty()) throw CodemodException("$id: parent '$typeName' of ${child.name} is not a @Component in this tree")
    // prod/qa variants share a fully qualified name; pick the one nearest the child on disk.
    val scored = candidates.groupBy { commonPrefix(it.source.path, child.source.path) }
    val best = scored.getValue(scored.keys.max())
    return best.singleOrNull()
      ?: throw CodemodException("$id: can't choose between ${best.map { it.source.path }} as parent of ${child.name}")
  }

  private fun commonPrefix(a: Path, b: Path): Int = a.zip(b).takeWhile { (x, y) -> x == y }.count()

  private fun rewrite(c: Component, parent: Component?, changes: Changes) {
    val klass = c.klass
    val change = changes.on(c.source.path)
    val text = c.source.text
    val classIndent = indentOf(text, klass.textRange.startOffset)
    val indent = "$classIndent  "
    val isExtension = parent != null

    klass.primaryConstructor?.let { change.edits += Edit(it.textRange.startOffset, it.textRange.endOffset, "") }

    if (isExtension) {
      val ann = klass.annotationEntries.first { it.shortName?.asString() == "Component" }
      change.edits += Edit(ann.textRange.startOffset, ann.textRange.endOffset, "@GraphExtension")
      change.addImports += "dev.zacsweers.metro.GraphExtension"
    }

    val members = mutableListOf<String>()
    for (p in c.inputs) {
      if (!p.hasValOrVar() || p.hasModifier(KtTokens.OVERRIDE_KEYWORD)) continue
      val extra = p.annotationEntries.filterNot { it.shortName?.asString() == "Provides" }
      if (extra.isNotEmpty()) throw CodemodException("$id: ${c.name}.${p.name} has annotations ${extra.map { it.text }}; not supported")
      val visibility = when {
        p.hasModifier(KtTokens.PRIVATE_KEYWORD) -> "protected "
        p.hasModifier(KtTokens.PROTECTED_KEYWORD) -> "protected "
        p.hasModifier(KtTokens.INTERNAL_KEYWORD) -> "internal "
        else -> ""
      }
      members += "$indent${visibility}abstract val ${p.name}: ${p.typeReference!!.text}"
    }

    val factoryParams = c.inputs.joinToString(", ") { "@dev.zacsweers.metro.Provides ${it.name}: ${it.typeReference!!.text}" }
    val factoryAnnotation = if (isExtension) "@GraphExtension.Factory" else "@DependencyGraph.Factory"
    if (!isExtension) change.addImports += "dev.zacsweers.metro.DependencyGraph"
    if (klass.body?.declarations?.any { it.name == "Factory" } == true) {
      throw CodemodException("$id: ${c.name} already declares a member named Factory")
    }
    members += listOf(
      "$indent$factoryAnnotation",
      "${indent}fun interface Factory {",
      "$indent  fun create($factoryParams): ${c.name}",
      "$indent}",
    ).joinToString("\n")

    // create(...) with the original signature, where Metro doesn't generate one.
    val shimParams = c.params.joinToString(", ") { "${it.name}: ${it.typeReference!!.text}" }
    val inputArgs = c.inputs.joinToString(", ") { it.name!! }
    val shimBody = if (parent != null) {
      "${c.parentParams.single().name}.${factoryAccessorName(c.name)}.create($inputArgs)"
    } else {
      "createGraphFactory<${c.name}.Factory>().create($inputArgs)"
    }

    val companion = klass.companionObjects.singleOrNull()
    if (companion != null && !isExtension) {
      // Metro makes the companion implement Factory, which supplies create(...).
    } else if (companion != null) {
      val companionIndent = indentOf(text, companion.textRange.startOffset)
      val shim = "$companionIndent  fun create($shimParams): ${c.name} = $shimBody"
      val body = companion.body
      if (body?.rBrace != null) {
        val at = body.rBrace!!.textRange.startOffset
        change.edits += Edit(at, at, "\n$shim\n$companionIndent")
      } else {
        val end = companion.textRange.endOffset
        change.edits += Edit(end, end, " {\n$shim\n$companionIndent}")
      }
    } else {
      val end = klass.textRange.endOffset
      change.edits += Edit(end, end, "\n\nfun KClass<${c.name}>.create($shimParams): ${c.name} = $shimBody")
      change.addImports += "kotlin.reflect.KClass"
      if (parent == null) change.addImports += "dev.zacsweers.metro.createGraphFactory"
    }

    insertMembers(klass, text, members, classIndent, change)

    if (parent != null) {
      val parentChange = changes.on(parent.source.path)
      val parentIndent = indentOf(parent.source.text, parent.klass.textRange.startOffset)
      insertMembers(
        parent.klass,
        parent.source.text,
        listOf("$parentIndent  abstract val ${factoryAccessorName(c.name)}: ${c.name}.Factory"),
        parentIndent,
        parentChange,
      )
      if (parent.pkg != c.pkg) parentChange.addImports += "${c.pkg}.${c.name}"
    }
    change.dropImportsIfUnused += "me.tatarka.inject.annotations.Component"
  }

  private fun insertMembers(klass: KtClass, text: String, members: List<String>, classIndent: String, change: FileChange) {
    if (members.isEmpty()) return
    val block = members.joinToString("\n\n")
    val body = klass.body
    if (body?.lBrace != null) {
      val at = body.lBrace!!.textRange.endOffset
      change.edits += Edit(at, at, "\n$block\n")
    } else {
      val end = klass.textRange.endOffset
      change.edits += Edit(end, end, " {\n$block\n$classIndent}")
    }
  }

  private fun factoryAccessorName(childName: String) = childName.replaceFirstChar { it.lowercase() } + "Factory"
}

internal fun indentOf(text: String, offset: Int): String {
  val lineStart = text.lastIndexOf('\n', offset - 1) + 1
  return text.substring(lineStart).takeWhile { it == ' ' || it == '\t' }
}
