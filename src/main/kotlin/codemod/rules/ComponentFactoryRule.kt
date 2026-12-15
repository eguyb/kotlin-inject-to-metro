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
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject

/**
 * kotlin-inject components take their inputs as constructor parameters and are created with a
 * KSP-generated `create(...)`. Metro graphs can't have constructors.
 *
 * For each `@Component` class or interface:
 *
 * - Parameters annotated `@Component` name the parent. The class becomes a `@GraphExtension` with
 *   a nested `@GraphExtension.Factory`, and the parent class gets an accessor for that factory.
 * - Other parameters become parameters of a nested factory, in the original order and with the
 *   original names. kotlin-inject's `@Provides` can't target value parameters, so Metro's is used,
 *   fully qualified to avoid clashing with the kotlin-inject import.
 *   - `@Provides` and `override` parameters (an override of a `@Provides` member is one, in
 *     kotlin-inject) become plain bindings.
 *   - Any other parameter is only a value the component holds in kotlin-inject, not a binding.
 *     Metro requires every factory parameter to be a binding, so it gets a qualifier private to it,
 *     `@Named("<Component>.<parameter>")`; nothing else can then inject it by accident.
 *   A non-`override` `val` also stays readable as an abstract member that Metro implements
 *   (`private` becomes `protected`, as Kotlin has no private abstract), with the same qualifier.
 * - Roots always get a `@DependencyGraph.Factory`, even with no inputs: Metro then makes the graph's
 *   companion implement it, so `X.create(...)` keeps working at existing (Kotlin and Swift) call
 *   sites with no shim. See Metro's `GraphFactoryFirSupertypeGenerator`.
 * - Imports of kotlin-inject's generated `create` extension (`import <component package>.create`)
 *   are removed everywhere: `create` is now a companion member.
 * - Extensions get a companion `create(...)` shim with the original parameter list, since Metro
 *   generates no creator for them. Without a companion (kotlin-inject's default `KClass<X>.create`),
 *   a `KClass<X>.create(...)` extension is generated instead. Shims keep parameter defaults and the
 *   class's `@OptIn`.
 * - `@KmpComponentCreate expect fun create...(...): X` becomes an ordinary function calling X's
 *   factory: Metro generates graphs in common code, so no `actual` is needed.
 */
class ComponentFactoryRule : Rule {
  override val id = "component-factory"
  override val summary = "Component constructors -> @DependencyGraph.Factory / @GraphExtension + create() shims"

  private class Component(val source: SourceFile, val klass: KtClass) {
    val name: String = klass.name!!

    /** The name as written from the package: `Outer.Inner` for a nested class. */
    val ref: String = generateSequence(klass as KtClassOrObject) { it.containingClassOrObject }
      .toList().asReversed().joinToString(".") { it.nameIdentifier!!.text }
    val pkg: String = source.ktFile.packageFqName.asString()
    val params: List<KtParameter> = klass.primaryConstructorParameters
    val parentParams = params.filter { it.hasAnnotation("Component") }
    val inputs = params - parentParams.toSet()
  }

  /**
   * Insertions at a class's body or end, flushed once per class after every component is rewritten.
   * A class without a body gets one `{ }` holding its own factory and any accessor a child adds, and
   * the top-level `create` shim goes after it.
   */
  private class Pending(val change: FileChange, val klass: KtClassOrObject, val classIndent: String) {
    val members = mutableListOf<String>()
    val after = mutableListOf<String>()
  }

  private val pending = LinkedHashMap<KtClassOrObject, Pending>()

  private fun pendingFor(klass: KtClassOrObject, text: String, change: FileChange) =
    pending.getOrPut(klass) { Pending(change, klass, indentOf(text, klass.textRange.startOffset)) }

  override fun run(sources: List<SourceFile>, changes: Changes) {
    pending.clear()
    val components = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtClass>()
        .filter { it.hasAnnotation("Component") && !it.isAnnotation() }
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
    val parents = mutableMapOf<Component, Component?>()
    for (c in components) {
      // Already migrated: no constructor and a nested factory present.
      if (c.klass.primaryConstructor == null && c.klass.body?.declarations?.any { it.name == "Factory" } == true) continue
      if (c.parentParams.size > 1) throw CodemodException("$id: ${c.name} has several parent components")
      parents[c] = c.parentParams.singleOrNull()?.let { p -> resolveParent(c, p, components) }
    }
    for ((c, parent) in parents) rewrite(c, parent, parentIsRoot = parent != null && parents[parent] == null, changes)
    for (p in pending.values) flush(p)
    rewriteKmpCreates(sources, components, parents, changes)
  }

  private fun flush(p: Pending) {
    val end = p.klass.textRange.endOffset
    if (p.members.isNotEmpty()) {
      val block = p.members.joinToString("\n\n")
      val lBrace = p.klass.body?.lBrace
      if (lBrace != null) {
        p.change.edits += Edit(lBrace.textRange.endOffset, lBrace.textRange.endOffset, "\n$block\n")
      } else {
        p.change.edits += Edit(end, end, " {\n$block\n${p.classIndent}}")
      }
    }
    for (a in p.after) p.change.edits += Edit(end, end, a)
  }

  private fun resolveParent(child: Component, param: KtParameter, all: List<Component>): Component {
    val typeName = param.typeReference!!.text.substringAfterLast('.')
    val candidates = all.filter { it.name == typeName }
    if (candidates.isEmpty()) {
      throw CodemodException(
        "$id: parent '$typeName' of ${child.name} is not a @Component in this tree. If it's an interface or " +
          "abstract class with several implementations, it maps to a Metro @Includes parameter; not supported yet",
      )
    }
    // prod/qa variants share a fully qualified name; pick the one nearest the child on disk.
    val scored = candidates.groupBy { commonPrefix(it.source.path, child.source.path) }
    val best = scored.getValue(scored.keys.max())
    return best.singleOrNull()
      ?: throw CodemodException("$id: can't choose between ${best.map { it.source.path }} as parent of ${child.name}")
  }

  private fun commonPrefix(a: Path, b: Path): Int = a.zip(b).takeWhile { (x, y) -> x == y }.count()

  /** The parameter's name as written, keeping backticks. */
  private val KtParameter.id: String get() = nameIdentifier?.text ?: name!!

  /** In kotlin-inject, only `@Provides` parameters and overrides of `@Provides` members are bindings. */
  private fun KtParameter.isBinding() = hasAnnotation("Provides") || hasModifier(KtTokens.OVERRIDE_KEYWORD)

  private fun qualifierFor(c: Component, p: KtParameter) = "@dev.zacsweers.metro.Named(\"${c.ref}.${p.name}\")"

  private fun rewrite(c: Component, parent: Component?, parentIsRoot: Boolean, changes: Changes) {
    val klass = c.klass
    val change = changes.on(c.source.path)
    val text = c.source.text
    val classIndent = indentOf(text, klass.textRange.startOffset)
    val indent = "$classIndent  "
    val isExtension = parent != null

    klass.primaryConstructor?.let { change.edits += Edit(it.textRange.startOffset, it.textRange.endOffset, "") }

    if (isExtension) {
      val ann = klass.annotationEntries.first { it.isDi("Component") }
      change.edits += Edit(ann.textRange.startOffset, ann.textRange.endOffset, "@GraphExtension")
      change.addImports += "dev.zacsweers.metro.GraphExtension"
    }

    val members = mutableListOf<String>()
    // kotlin-inject kept `@Component val parent` readable. Metro can inject a root graph into its
    // extensions, but reads a request for a parent that is itself an extension as "create another one",
    // so the accessor is only kept when the parent is a root.
    for (p in c.parentParams.filter { parentIsRoot && it.hasValOrVar() && !it.hasModifier(KtTokens.OVERRIDE_KEYWORD) }) {
      members += "$indent${visibilityOf(p)}abstract val ${p.id}: ${p.typeReference!!.text}"
    }
    for (p in c.inputs) {
      if (!p.hasValOrVar() || p.hasModifier(KtTokens.OVERRIDE_KEYWORD)) continue
      val extra = p.annotationEntries.filterNot { it.isDi("Provides") }
      if (extra.isNotEmpty()) throw CodemodException("$id: ${c.name}.${p.name} has annotations ${extra.map { it.text }}; not supported")
      val visibility = visibilityOf(p)
      val qualifier = if (p.isBinding()) "" else "${qualifierFor(c, p)} "
      members += annotationsOwnLines(indent, "$qualifier${visibility}abstract val ${p.id}: ${p.typeReference!!.text}")
    }

    val companion = klass.companionObjects.singleOrNull()
    // Metro makes a root's companion implement its factory, so defaults the old create() had must be
    // on the factory function itself for those call sites.
    val factoryDefaults = companion != null && !isExtension
    val factoryParams = c.inputs.map { p ->
      val qualifier = if (p.isBinding()) "" else " ${qualifierFor(c, p)}"
      val default = if (factoryDefaults) p.defaultValue?.let { " = ${it.text}" } ?: "" else ""
      "@dev.zacsweers.metro.Provides$qualifier ${p.id}: ${p.typeReference!!.text}$default"
    }
    val factoryAnnotation = if (isExtension) "@GraphExtension.Factory" else "@DependencyGraph.Factory"
    if (!isExtension) change.addImports += "dev.zacsweers.metro.DependencyGraph"
    if (klass.body?.declarations?.any { it.name == "Factory" } == true) {
      throw CodemodException("$id: ${c.name} already declares a member named Factory")
    }
    members += listOf(
      "$indent$factoryAnnotation",
      "${indent}fun interface Factory {",
      function("$indent  ", "create", factoryParams, c.name, null),
      "$indent}",
    ).joinToString("\n")

    // create(...) with the original signature, where Metro doesn't generate one. Defaults are kept:
    // kotlin-inject's create() had them, so call sites may omit those arguments.
    val shimParams = c.params.map { p ->
      "${p.id}: ${p.typeReference!!.text}" + (p.defaultValue?.let { " = ${it.text}" } ?: "")
    }
    val shimBody = creatorCall(c, parent, c.parentParams.singleOrNull()?.id, c.inputs.map { it.id })
    // kotlin-inject also generates a create() without the defaulted parameters, so a default
    // followed by a required parameter can be skipped positionally. Kotlin defaults alone can't.
    val defaultsMidList = c.params.dropLastWhile { it.defaultValue != null }.any { it.defaultValue != null }
    val skipShim = if (!defaultsMidList) null else {
      val kept = c.params.filter { it.defaultValue == null }
      val params = kept.map { "${it.id}: ${it.typeReference!!.text}" }
      val args = c.inputs.map { p -> p.defaultValue?.let { "(${it.text})" } ?: p.id }
      val parentArg = c.parentParams.singleOrNull()?.let { p -> p.defaultValue?.let { "(${it.text})" } ?: p.id }
      params to creatorCall(c, parent, parentArg, args)
    }

    if (companion != null && !isExtension) {
      // Metro makes the companion implement Factory, which supplies create(...).
    } else if (companion != null) {
      val companionIndent = indentOf(text, companion.textRange.startOffset)
      val shim = function("$companionIndent  ", "create", shimParams, c.name, shimBody) +
        (skipShim?.let { (ps, body) -> "\n\n" + function("$companionIndent  ", "create", ps, c.name, body) } ?: "")
      val body = companion.body
      if (body?.rBrace != null) {
        val at = body.rBrace!!.textRange.startOffset
        change.edits += Edit(at, at, "\n$shim\n$companionIndent")
      } else {
        val end = companion.textRange.endOffset
        change.edits += Edit(end, end, " {\n$shim\n$companionIndent}")
      }
    }

    pendingFor(klass, text, change).members += members

    if (companion == null) {
      // The class's opt-ins cover its own members, not a top-level function beside it.
      val optIns = klass.annotationEntries.filter { it.shortName?.asString() == "OptIn" }.joinToString("") { "${it.text}\n" }
      // Top level, after the outermost class: inside a class it would be a member extension.
      val topLevel = generateSequence(klass as KtClassOrObject) { it.containingClassOrObject }.last()
      pendingFor(topLevel, text, change).after +=
        "\n\n$optIns" + function("", "KClass<${c.ref}>.create", shimParams, c.ref, shimBody) +
        (skipShim?.let { (ps, body) -> "\n\n$optIns" + function("", "KClass<${c.ref}>.create", ps, c.ref, body) } ?: "")
      change.addImports += "kotlin.reflect.KClass"
      if (parent == null) change.addImports += "dev.zacsweers.metro.createGraphFactory"
    }

    if (parent != null) {
      val parentChange = changes.on(parent.source.path)
      val parentIndent = indentOf(parent.source.text, parent.klass.textRange.startOffset)
      pendingFor(parent.klass, parent.source.text, parentChange).members +=
        "$parentIndent  abstract val ${factoryAccessorName(c.name)}: ${c.ref}.Factory"
      if (parent.pkg != c.pkg) parentChange.addImports += "${c.pkg}.${c.ref.substringBefore('.')}"
    }
    change.dropImportsIfUnused += "me.tatarka.inject.annotations.Component"
  }

  /** Kotlin has no private abstract members, so `private` becomes `protected`. */
  private fun visibilityOf(p: KtParameter) = when {
    p.hasModifier(KtTokens.PRIVATE_KEYWORD) -> "protected "
    p.hasModifier(KtTokens.PROTECTED_KEYWORD) -> "protected "
    p.hasModifier(KtTokens.INTERNAL_KEYWORD) -> "internal "
    else -> ""
  }

  /** The expression creating [c] from its factory, given argument expressions for its parameters. */
  private fun creatorCall(c: Component, parent: Component?, parentArg: String?, inputArgs: List<String>): Call =
    if (parent != null) {
      Call("$parentArg.${factoryAccessorName(c.name)}.create", inputArgs)
    } else {
      Call("createGraphFactory<${c.ref}.Factory>().create", inputArgs)
    }

  private class Call(val callee: String, val args: List<String>) {
    override fun toString() = "$callee(${args.joinToString(", ")})"
  }

  /**
   * `fun name(params): returnType[ = body]` at [indent]. Where that passes [MAX_LINE], which ktlint
   * reports but doesn't wrap, the body moves to its own line; if the signature alone is still too
   * long, parameters and then the body's arguments go one per line.
   */
  private fun function(indent: String, name: String, params: List<String>, returnType: String, body: Call?): String {
    val signature = "${indent}fun $name(${params.joinToString(", ")}): $returnType"
    val oneLine = signature + (body?.let { " = $it" } ?: "")
    if (oneLine.length <= MAX_LINE) return oneLine
    if (signature.length <= MAX_LINE && body != null) return "$signature =\n$indent    $body"
    if (params.isEmpty()) return oneLine
    val head = "${indent}fun $name(\n" + params.joinToString("") { annotationsOwnLines("$indent    ", "$it,") + "\n" } + "$indent): $returnType"
    if (body == null) return head
    if ("$indent): $returnType = $body".length <= MAX_LINE || body.args.isEmpty()) return "$head = $body"
    return "$head = ${body.callee}(\n" + body.args.joinToString("") { "$indent    $it,\n" } + "$indent)"
  }

  /**
   * [line] at [indent], with its leading annotations each on a line of their own when the single line
   * would pass [MAX_LINE].
   */
  private fun annotationsOwnLines(indent: String, line: String): String {
    if (indent.length + line.length <= MAX_LINE) return indent + line
    val annotations = mutableListOf<String>()
    var rest = line
    while (rest.startsWith("@")) {
      var i = 1
      while (i < rest.length && (rest[i].isLetterOrDigit() || rest[i] == '_' || rest[i] == '.' || rest[i] == ':')) i++
      if (i < rest.length && rest[i] == '(') {
        var depth = 0
        var inString = false
        while (i < rest.length) {
          val ch = rest[i]
          if (ch == '"' && rest[i - 1] != '\\') inString = !inString
          if (!inString && ch == '(') depth++
          if (!inString && ch == ')' && --depth == 0) break
          i++
        }
        i++
      }
      if (i >= rest.length || rest[i] != ' ') break
      annotations += rest.substring(0, i)
      rest = rest.substring(i + 1)
    }
    return (annotations + rest).joinToString("\n") { indent + it }
  }

  private companion object {
    /** ktlint's default `max_line_length`. */
    const val MAX_LINE = 140
  }

  /**
   * `@KmpComponentCreate expect fun f(args): X` -> `fun f(args): X = <X's factory>.create(args)`.
   * kotlin-inject requires the function's parameters to be the component's create() parameters, in
   * order, so they're matched by position.
   */
  private fun rewriteKmpCreates(
    sources: List<SourceFile>,
    components: List<Component>,
    parents: Map<Component, Component?>,
    changes: Changes,
  ) {
    for (src in sources) {
      for (fn in src.ktFile.declarations.filterIsInstance<KtNamedFunction>()) {
        val annotation = fn.annotationEntries.firstOrNull { it.isDi("KmpComponentCreate") } ?: continue
        val returnName = fn.typeReference?.text?.substringAfterLast('.')
          ?: throw CodemodException("$id: ${fn.name}: @KmpComponentCreate function without a return type")
        val c = components.singleOrNull { it.name == returnName }
          ?: throw CodemodException("$id: ${fn.name}: can't find the single @Component named $returnName")
        if (fn.valueParameters.size != c.params.size) {
          throw CodemodException("$id: ${fn.name}: ${fn.valueParameters.size} parameters, but ${c.name} takes ${c.params.size}")
        }
        val byPosition = c.params.zip(fn.valueParameters.map { it.nameIdentifier?.text ?: it.name!! }).toMap()
        val parent = parents[c]
        val call = creatorCall(
          c,
          parent,
          c.parentParams.singleOrNull()?.let { byPosition.getValue(it) },
          c.inputs.map { byPosition.getValue(it) },
        )
        val change = changes.on(src.path)
        change.edits += removal(src.text, annotation)
        val expect = fn.modifierList?.getModifier(KtTokens.EXPECT_KEYWORD)
          ?: throw CodemodException("$id: ${fn.name}: @KmpComponentCreate function isn't `expect`")
        change.edits += removal(src.text, expect)
        val end = fn.textRange.endOffset
        change.edits += Edit(end, end, " = $call")
        if (parent == null) change.addImports += "dev.zacsweers.metro.createGraphFactory"
        if (c.pkg != src.ktFile.packageFqName.asString() && c.pkg.isNotEmpty()) {
          change.addImports += "${c.pkg}.${c.ref.substringBefore('.')}"
        }
        change.dropImportsIfUnused += "me.tatarka.inject.annotations.KmpComponentCreate"
      }
    }
  }

  private fun factoryAccessorName(childName: String) = childName.replaceFirstChar { it.lowercase() } + "Factory"
}

internal fun indentOf(text: String, offset: Int): String {
  val lineStart = text.lastIndexOf('\n', offset - 1) + 1
  return text.substring(lineStart).takeWhile { it == ' ' || it == '\t' }
}
