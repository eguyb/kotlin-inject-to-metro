package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import java.nio.file.Path
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtClassLiteralExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTypeProjection
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType

/**
 * kotlin-inject's `@IntoMap` provider returns a `Pair<K, V>`. Metro's returns `V` and carries the key
 * in a `@MapKey` annotation:
 *
 * ```
 * @IntoMap @Provides fun camera(d: CameraDelegate): Pair<Permission, PermissionDelegate> = CAMERA to d
 * // becomes
 * @IntoMap @PermissionKey(CAMERA) @Provides fun camera(d: CameraDelegate): PermissionDelegate = d
 * ```
 *
 * Keys of type `KClass<*>`, `String` and `Int` use Metro's `ClassKey`, `StringKey` and `IntKey`.
 * Any other key type `K` gets `@MapKey annotation class KKey(val value: K)` (`KClass<out X>` gives
 * `XClassKey`), reused if the tree already has a `@MapKey` of that name. The new file goes next to
 * the providers: same module, package directory and source set, or `commonMain` when the providers
 * are spread over several source sets (`androidMain`, `iosMain`, ...).
 *
 * The provider must be `= key to value` or `= Pair(key, value)`, and the key something an annotation
 * argument can hold: a constant, a string without templates, a class literal or a (qualified) name.
 * Anything else stops the run.
 */
class MapKeyRule : Rule {
  override val id = "map-keys"
  override val summary = "@IntoMap Pair<K, V> providers -> @MapKey annotations"

  private class Provider(val source: SourceFile, val fn: KtNamedFunction, val keyType: KtTypeReference, val valueType: KtTypeReference, val key: KtExpression, val value: KtExpression)

  private class KeyClass(val name: String, val fqName: String, val newFile: Pair<Path, String>?)

  override fun run(sources: List<SourceFile>, changes: Changes) {
    val problems = mutableListOf<String>()
    val providers = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtNamedFunction>()
        .filter { fn -> fn.annotationEntries.any { it.isKotlinInject("IntoMap") } }
        .mapNotNull { fn -> provider(src, fn) ?: null.also { problems += "  ${src.path}: ${fn.name}" } }
    }
    if (problems.isNotEmpty()) {
      throw CodemodException(
        "$id: @IntoMap providers must return Pair<K, V> as `= key to value` or `= Pair(key, value)` with a " +
          "constant, class literal or name as the key:\n" + problems.joinToString("\n"),
      )
    }
    if (providers.isEmpty()) return

    val topLevel = topLevelPackages(sources)
    val mapKeys = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtClass>().filter { it.isAnnotation() && it.hasAnnotation("MapKey") }
        .map { it.name!! to src.ktFile.packageFqName.asString() }
    }.toMap()
    val declaredNames = sources.flatMap { src -> src.ktFile.collectDescendantsOfType<org.jetbrains.kotlin.psi.KtClassOrObject>().mapNotNull { it.name } }.toSet()

    for ((_, group) in providers.groupBy { qualifiedType(it.keyType, topLevel) }) {
      val key = keyClass(group, mapKeys, declaredNames, problems) ?: continue
      key.newFile?.let { (path, text) -> changes.newFiles[path] = text }
      for (p in group) rewrite(p, key, changes)
    }
    if (problems.isNotEmpty()) throw CodemodException("$id: can't create map keys:\n" + problems.joinToString("\n"))
  }

  private fun provider(src: SourceFile, fn: KtNamedFunction): Provider? {
    if (fn.hasBlockBody() || fn.typeParameters.isNotEmpty()) return null
    val pair = (fn.typeReference?.typeElement as? KtUserType)?.takeIf { it.referencedName == "Pair" && it.qualifier == null } ?: return null
    val (k, v) = pair.typeArguments.takeIf { it.size == 2 }?.map(KtTypeProjection::getTypeReference) ?: return null
    val body = fn.bodyExpression ?: return null
    val (key, value) = when {
      body is KtBinaryExpression && body.operationReference.getReferencedName() == "to" -> body.left to body.right
      body is KtCallExpression && body.calleeExpression?.text == "Pair" && body.valueArguments.size == 2 ->
        body.valueArguments[0].getArgumentExpression() to body.valueArguments[1].getArgumentExpression()
      else -> return null
    }
    if (k == null || v == null || key == null || value == null || !isAnnotationArgument(key)) return null
    // A parameter isn't a constant.
    if (key is KtNameReferenceExpression && fn.valueParameters.any { it.name == key.getReferencedName() }) return null
    if ((k.typeElement as? KtUserType) == null) return null // nullable, function types
    return Provider(src, fn, k, v, key, value)
  }

  private fun isAnnotationArgument(e: KtExpression): Boolean = when (e) {
    is KtConstantExpression, is KtNameReferenceExpression -> true
    is KtStringTemplateExpression -> !e.hasInterpolation()
    is KtClassLiteralExpression -> true
    is KtDotQualifiedExpression -> e.collectDescendantsOfType<KtExpression>().all {
      it is KtDotQualifiedExpression || it is KtNameReferenceExpression
    }
    else -> false
  }

  private fun keyClass(group: List<Provider>, mapKeys: Map<String, String>, declared: Set<String>, problems: MutableList<String>): KeyClass? {
    val first = group.first()
    val type = first.keyType.typeElement as KtUserType
    val written = norm(first.keyType.text)
    when (written.removePrefix("kotlin.reflect.").removePrefix("kotlin.")) {
      "KClass<*>" -> return KeyClass("ClassKey", "dev.zacsweers.metro.ClassKey", null)
      "String" -> return KeyClass("StringKey", "dev.zacsweers.metro.StringKey", null)
      "Int" -> return KeyClass("IntKey", "dev.zacsweers.metro.IntKey", null)
    }
    val name = when {
      type.referencedName == "KClass" -> {
        val arg = type.typeArguments.singleOrNull()?.typeReference?.typeElement as? KtUserType
        arg?.takeIf { it.typeArguments.isEmpty() }?.referencedName?.let { "${it}ClassKey" }
      }
      type.typeArguments.isEmpty() -> "${type.referencedName}Key"
      else -> null
    }
    if (name == null) {
      problems += "  ${first.source.path}: ${first.fn.name}: no map key name for '$written'"
      return null
    }
    mapKeys[name]?.let { pkg -> return KeyClass(name, if (pkg.isEmpty()) name else "$pkg.$name", null) }
    if (name in declared) {
      problems += "  ${first.source.path}: ${first.fn.name}: $name is already declared and isn't a @MapKey"
      return null
    }

    val pkgs = group.map { it.source.ktFile.packageFqName.asString() }.toSet()
    val dirs = group.map { location(it.source.path) }.toSet()
    if (pkgs.size != 1 || dirs.size != 1 || dirs.single() == null) {
      problems += "  $name: providers for '$written' are in several modules or packages:\n" +
        group.joinToString("\n") { "    ${it.source.path}" }
      return null
    }
    val (module, rest) = dirs.single()!!
    val sourceSets = group.map { sourceSetOf(it.source.path) }.toSet()
    val sourceSet = sourceSets.singleOrNull() ?: "commonMain"
    val pkg = pkgs.single()
    val path = module.resolve("src").resolve(sourceSet).resolve(rest).resolve("$name.kt")

    val names = first.keyType.collectDescendantsOfType<KtUserType>().mapNotNull { it.referencedName }.toSet()
    val imports = first.source.ktFile.importDirectives
      .filter { !it.isAllUnder && it.aliasName == null && it.importedFqName?.shortName()?.asString() in names }
      .mapNotNull { it.importedFqName?.asString() }
    val text = buildString {
      if (pkg.isNotEmpty()) append("package $pkg\n\n")
      (imports + "dev.zacsweers.metro.MapKey").sorted().forEach { append("import $it\n") }
      append("\n")
      append("/** Map key for `@IntoMap` bindings keyed by `${first.keyType.text}`. */\n")
      append("@MapKey\n")
      append("annotation class $name(val value: ${first.keyType.text})\n")
    }
    return KeyClass(name, if (pkg.isEmpty()) name else "$pkg.$name", path to text)
  }

  private fun rewrite(p: Provider, key: KeyClass, changes: Changes) {
    val change = changes.on(p.source.path)
    val text = p.source.text
    val intoMap = p.fn.annotationEntries.first { it.isKotlinInject("IntoMap") }
    val end = intoMap.textRange.endOffset
    val nextLineBreak = text.indexOf('\n', end).let { if (it < 0) text.length else it }
    val restOfLine = text.substring(end, nextLineBreak)
    val sep = if (restOfLine.isBlank()) "\n" + indentOf(text, intoMap.textRange.startOffset) else " "
    change.edits += Edit(end, end, "$sep@${key.name}(${p.key.text})")
    change.edits += Edit(p.fn.typeReference!!.textRange.startOffset, p.fn.typeReference!!.textRange.endOffset, p.valueType.text)
    val body = p.fn.bodyExpression!!
    change.edits += Edit(body.textRange.startOffset, body.textRange.endOffset, p.value.text)

    val pkg = p.source.ktFile.packageFqName.asString()
    if (key.fqName.substringBeforeLast('.', "") != pkg) change.addImports += key.fqName
    // Swap kotlin-inject's IntoMap for Metro's; a fully qualified use is rewritten in place.
    if (intoMap.typeReference!!.text.contains('.')) {
      val ref = intoMap.typeReference!!.textRange
      change.edits += Edit(ref.startOffset, ref.endOffset, "dev.zacsweers.metro.IntoMap")
    } else {
      for (d in p.source.ktFile.importDirectives) {
        if (d.importedFqName?.asString() != "me.tatarka.inject.annotations.IntoMap" || d.aliasName != null) continue
        var stop = d.textRange.endOffset
        if (stop < text.length && text[stop] == '\n') stop++
        change.edits += Edit(d.textRange.startOffset, stop, "")
      }
      change.addImports += "dev.zacsweers.metro.IntoMap"
    }
    // The key type no longer appears in the provider; its imports may now be unused.
    val names = p.keyType.collectDescendantsOfType<KtUserType>().mapNotNull { it.referencedName }.toSet()
    p.source.ktFile.importDirectives
      .filter { !it.isAllUnder && it.aliasName == null && it.importedFqName?.shortName()?.asString() in names }
      .forEach { change.dropImportsIfUnused += it.importedFqName!!.asString() }
  }

  /** The module directory and the path below the source set (`kotlin/app/...`) of [file]. */
  private fun location(file: Path): Pair<Path, Path>? {
    val parts = (0 until file.nameCount).map { file.getName(it).toString() }
    val src = parts.lastIndexOf("src").takeIf { it >= 0 && it + 2 < parts.size } ?: return null
    val module = if (src == 0) file.root ?: Path.of("") else (file.root?.resolve(file.subpath(0, src)) ?: file.subpath(0, src))
    val rest = if (src + 2 < file.nameCount - 1) file.subpath(src + 2, file.nameCount - 1) else Path.of("")
    return module to rest
  }

  private fun sourceSetOf(file: Path): String {
    val parts = (0 until file.nameCount).map { file.getName(it).toString() }
    return parts[parts.lastIndexOf("src") + 1]
  }
}

/** Like [isDi], but kotlin-inject only: Metro's own `@IntoMap` is already in Metro's shape. */
private fun org.jetbrains.kotlin.psi.KtAnnotationEntry.isKotlinInject(shortName: String): Boolean {
  val written = typeReference?.text?.replace(Regex("\\s+"), "") ?: return false
  if (written == "me.tatarka.inject.annotations.$shortName") return true
  if (written != shortName) return false
  return containingKtFile.importDirectives.any { d ->
    val fq = d.importedFqName?.asString() ?: return@any false
    if (d.isAllUnder) fq == "me.tatarka.inject.annotations" else d.aliasName == null && fq == "me.tatarka.inject.annotations.$shortName"
  }
}
