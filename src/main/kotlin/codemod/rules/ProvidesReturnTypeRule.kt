package codemod.rules

import codemod.Changes
import codemod.CodemodException
import codemod.Edit
import codemod.Rule
import codemod.SourceFile
import org.jetbrains.kotlin.KtNodeTypes
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtCallableDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtEnumEntry
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.KtTypeAlias
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject

/**
 * Metro requires an explicit type on every `@Provides` declaration; kotlin-inject accepts
 * `@Provides fun foo() = Foo()`.
 *
 * Adds the type where the expression alone determines it:
 * - literals: `true`, `'a'`, `3`, `4L`, `5f`, `6.0`, `"b"`
 * - `<number literal>.toByte()` and the other number conversions
 * - `intArrayOf(...)` and the other primitive array builders; `arrayOf(...)` of string literals
 * - `X(...)`, optionally followed by `.also { }` or `.apply { }`, where `X` is a class declared once
 *   in the tree, no function or typealias shares its name, and, if it's generic, the call spells
 *   out its type arguments.
 * - `X { ... }` under the same conditions, where `X` is a `fun interface` (a SAM-converted lambda).
 * - `E.ENTRY` where `E` is an enum class declared once in the tree.
 * - a bare name that is a property with an explicit type in the same class (or an enclosing one),
 *   when the function has no parameter of that name.
 *
 * Anything else stops the run with every remaining declaration listed. IntelliJ's "Specify type
 * explicitly" fix can add those; then rerun.
 */
class ProvidesReturnTypeRule : Rule {
  override val id = "provides-return-type"
  override val summary = "Add the explicit type Metro requires on @Provides declarations, where the expression determines it"

  private lateinit var classes: Map<String, List<KtClass>>
  private lateinit var otherNames: Set<String>

  override fun run(sources: List<SourceFile>, changes: Changes) {
    classes = sources.flatMap { it.ktFile.collectDescendantsOfType<KtClass>() }.groupBy { it.name.orEmpty() }
    otherNames = sources.flatMap { src ->
      src.ktFile.collectDescendantsOfType<KtNamedFunction>().mapNotNull { it.name } +
        src.ktFile.collectDescendantsOfType<KtTypeAlias>().mapNotNull { it.name }
    }.toSet()

    val unresolved = mutableListOf<String>()
    for (src in sources) {
      for (decl in src.ktFile.collectDescendantsOfType<KtCallableDeclaration>()) {
        if (!decl.isProvides() || decl.typeReference != null) continue
        val type = decl.body()?.let { inferType(it) ?: propertyReferenceType(decl, it) }
        val at = when (decl) {
          is KtNamedFunction -> decl.valueParameterList?.textRange?.endOffset
          else -> decl.nameIdentifier?.textRange?.endOffset
        }
        if (type == null || at == null) {
          unresolved += "${src.path}:${src.lineOf(decl.textRange.startOffset)} ${decl.name}"
        } else {
          changes.on(src.path).edits += Edit(at, at, ": $type")
        }
      }
    }
    if (unresolved.isNotEmpty()) {
      throw CodemodException(
        "$id: Metro needs an explicit type on these @Provides declarations, and the codemod can't tell it " +
          "from the expression; add them and rerun:\n  " + unresolved.joinToString("\n  "),
      )
    }
  }

  private fun KtCallableDeclaration.isProvides(): Boolean = when (this) {
    is KtNamedFunction -> hasAnnotation("Provides") && hasBody()
    is KtProperty -> hasAnnotation("Provides") || getter?.annotationEntries.orEmpty().any { it.isDi("Provides") }
    else -> false
  }

  /** The expression that determines the type, or null for a block body. */
  private fun KtCallableDeclaration.body(): KtExpression? = when (this) {
    is KtNamedFunction -> if (hasBlockBody()) null else bodyExpression
    is KtProperty -> initializer ?: getter?.takeUnless { it.hasBlockBody() }?.bodyExpression
    else -> null
  }

  private fun inferType(expr: KtExpression): String? = when (expr) {
    is KtParenthesizedExpression -> expr.expression?.let { inferType(it) }
    is KtStringTemplateExpression -> "String"
    is KtConstantExpression -> constantType(expr)
    is KtCallExpression -> callType(expr)
    is KtDotQualifiedExpression -> qualifiedType(expr)
    else -> null
  }

  /** `= someProperty`, where the enclosing class declares `someProperty` with an explicit type. */
  private fun propertyReferenceType(decl: KtCallableDeclaration, expr: KtExpression): String? {
    val name = (expr as? KtNameReferenceExpression)?.getReferencedName() ?: return null
    if (decl is KtNamedFunction && decl.valueParameters.any { it.name == name }) return null
    var owner = decl.containingClassOrObject
    while (owner != null) {
      val matches = owner.declarations.filterIsInstance<KtProperty>().filter { it.name == name } +
        owner.primaryConstructorParameters.filter { it.hasValOrVar() && it.name == name }
      if (matches.isNotEmpty()) {
        val type = (matches.singleOrNull() as? KtCallableDeclaration)?.typeReference?.text ?: return null
        return type.takeUnless { (matches.single() as? KtProperty)?.receiverTypeReference != null }
      }
      owner = owner.containingClassOrObject
    }
    return null
  }

  private fun constantType(expr: KtConstantExpression): String? {
    val text = expr.text
    return when (expr.node.elementType) {
      KtNodeTypes.BOOLEAN_CONSTANT -> "Boolean"
      KtNodeTypes.CHARACTER_CONSTANT -> "Char"
      KtNodeTypes.FLOAT_CONSTANT -> if (text.endsWith("f") || text.endsWith("F")) "Float" else "Double"
      KtNodeTypes.INTEGER_CONSTANT -> when {
        text.endsWith("L") -> "Long"
        text.all { it.isDigit() || it == '_' } && text.replace("_", "").toLongOrNull()?.let { it <= Int.MAX_VALUE } == true -> "Int"
        else -> null // unsigned, hex/binary or out of Int range: leave to a person
      }
      else -> null
    }
  }

  private val primitiveArrays = listOf("Boolean", "Byte", "Char", "Short", "Int", "Long", "Float", "Double")
    .associateBy { "${it.replaceFirstChar(Char::lowercase)}ArrayOf" }
    .mapValues { "${it.value}Array" }

  private fun callType(call: KtCallExpression): String? {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return null
    val name = callee.getReferencedName()
    primitiveArrays[name]?.let { return it }
    if (name == "arrayOf" && call.typeArgumentList == null && call.valueArguments.isNotEmpty() &&
      call.valueArguments.all { it.getArgumentExpression() is KtStringTemplateExpression }
    ) {
      return "Array<String>"
    }
    val klass = classes[name]?.singleOrNull() ?: return null
    if (name in otherNames) return null
    // `X { ... }` builds a fun interface from a lambda (SAM conversion); other interfaces can't be called.
    if (klass.isInterface() && !(klass.hasModifier(KtTokens.FUN_KEYWORD) && call.isLambdaOnly())) return null
    val typeArgs = call.typeArgumentList?.text
    if (klass.typeParameters.isNotEmpty() && typeArgs == null) return null
    return name + (typeArgs ?: "")
  }

  private fun KtCallExpression.isLambdaOnly() =
    lambdaArguments.size == 1 && valueArguments.size == 1

  /** `E.ENTRY` for an enum class `E` declared once in the tree. */
  private fun enumEntryType(expr: KtDotQualifiedExpression): String? {
    val receiver = expr.receiverExpression as? KtNameReferenceExpression ?: return null
    val entry = expr.selectorExpression as? KtNameReferenceExpression ?: return null
    val klass = classes[receiver.getReferencedName()]?.singleOrNull() ?: return null
    if (!klass.isEnum() || klass.declarations.none { it is KtEnumEntry && it.name == entry.getReferencedName() }) return null
    return receiver.getReferencedName()
  }

  private val numberConversions = listOf("Byte", "Short", "Int", "Long", "Float", "Double", "Char")
    .associateBy { "to$it" }

  private fun qualifiedType(expr: KtDotQualifiedExpression): String? {
    enumEntryType(expr)?.let { return it }
    val selector = expr.selectorExpression as? KtCallExpression ?: return null
    val name = (selector.calleeExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return null
    val receiver = expr.receiverExpression
    return when {
      name in numberConversions && selector.valueArguments.isEmpty() && receiver is KtConstantExpression &&
        receiver.node.elementType in setOf(KtNodeTypes.INTEGER_CONSTANT, KtNodeTypes.FLOAT_CONSTANT) -> numberConversions[name]
      // also/apply return their receiver.
      (name == "also" || name == "apply") && selector.lambdaArguments.size == 1 && selector.valueArguments.size == 1 ->
        inferType(receiver)
      else -> null
    }
  }

  private fun SourceFile.lineOf(offset: Int) = text.substring(0, offset).count { it == '\n' } + 1
}
