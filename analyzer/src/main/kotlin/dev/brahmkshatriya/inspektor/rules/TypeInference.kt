package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private val DURATION_UNIT_PROPS = setOf(
    "nanoseconds", "microseconds", "milliseconds", "seconds", "minutes", "hours", "days",
)

private val DURATION_CREATOR_CALLS = setOf("toDuration", "parse", "parseIsoString", "parseOrNull")

private val INTEGER_MEMBER_PROPS = setOf("index", "size", "lastIndex", "length", "code", "ordinal")

private val PAIR_RETURNING_CALLS = setOf("partition", "to")

internal fun collectScopeTokensForOptIn(
    root: PsiElement,
    skipAnnotation: KtAnnotationEntry? = null,
): Set<String> {
    val tokens = HashSet<String>()
    root.accept(object : KtTreeVisitorVoid() {
        override fun visitAnnotationEntry(annotationEntry: KtAnnotationEntry) {
            if (annotationEntry === skipAnnotation) return
            annotationEntry.shortName?.asString()?.let { tokens.add(it) }
            super.visitAnnotationEntry(annotationEntry)
        }

        override fun visitImportDirective(importDirective: KtImportDirective) = Unit

        override fun visitPackageDirective(directive: KtPackageDirective) = Unit

        override fun visitElement(element: PsiElement) {
            if (element is KtFileAnnotationList) return
            super.visitElement(element)
        }

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (expression.parent is KtValueArgumentName) return
            tokens.add(expression.getReferencedName())
            super.visitSimpleNameExpression(expression)
        }

        override fun visitUserType(type: KtUserType) {
            type.referencedName?.let { tokens.add(it) }
            super.visitUserType(type)
        }
    })
    return tokens
}

internal fun isDurationTypedExpression(
    expr: KtExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): Boolean {
    val unwrapped = unwrapParensDeep(expr) ?: return false
    val txt = unwrapped.text.trim()
    if (txt.startsWith("Duration.")) return true
    if (unwrapped is KtDotQualifiedExpression) {
        val sel = unwrapped.selectorExpression
        if (sel is KtNameReferenceExpression && sel.getReferencedName() in DURATION_UNIT_PROPS) return true
        if (sel is KtCallExpression && sel.calleeExpression?.text in DURATION_CREATOR_CALLS) return true
    }
    if (unwrapped is KtNameReferenceExpression) {
        val n = unwrapped.getReferencedName()
        val t = resolveVarType(unwrapped, n, fileTypes, index)
        if (t != null && t.substringBefore('<').removeSuffix("?").trim() == "Duration") return true
    }
    return false
}

internal fun isLongArgumentForDuration(
    arg: KtExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): Boolean {
    if (isDurationTypedExpression(arg, fileTypes, index)) return false
    val unwrapped = unwrapParensDeep(arg) ?: return false
    return when (unwrapped) {
        is KtConstantExpression -> {
            val txt = unwrapped.text.replace("_", "").removeSuffix("L").removeSuffix("l")
            txt.isNotEmpty() && txt.all { it.isDigit() } && txt != "0"
        }
        is KtNameReferenceExpression -> {
            val name = unwrapped.getReferencedName()
            val t = resolveVarType(unwrapped, name, fileTypes, index)
            t?.substringBefore('<')?.removeSuffix("?")?.trim() == "Long"
        }
        is KtDotQualifiedExpression -> {
            val sel = unwrapped.selectorExpression
            if (sel is KtNameReferenceExpression) {
                val t = index.propertyTypes[sel.getReferencedName()]
                t?.substringBefore('<')?.removeSuffix("?")?.trim() == "Long"
            } else if (sel is KtCallExpression) {
                val cname = sel.calleeExpression?.text ?: ""
                if (cname == "coerceAtLeast" || cname == "coerceAtMost" || cname == "coerceIn") {
                    sel.valueArguments.any { va ->
                        val a = va.getArgumentExpression()?.text?.trim() ?: ""
                        a.endsWith("L") || a.endsWith("l")
                    } || isLongArgumentForDuration(unwrapped.receiverExpression, fileTypes, index)
                } else {
                    index.functionReturnTypes[cname]?.removeSuffix("?")?.trim() == "Long"
                }
            } else {
                false
            }
        }
        is KtBinaryExpression -> {
            val op = unwrapped.operationToken
            if (op == KtTokens.PLUS || op == KtTokens.MINUS || op == KtTokens.MUL || op == KtTokens.DIV) {
                val l = unwrapped.left
                val r = unwrapped.right
                (l != null && isLongArgumentForDuration(l, fileTypes, index)) ||
                    (r != null && isLongArgumentForDuration(r, fileTypes, index))
            } else {
                false
            }
        }
        else -> false
    }
}

private val COLLECTION_PRESERVING_CALLS = setOf(
    "filter", "filterNot", "filterNotNull", "sortedBy", "sortedByDescending", "sortedWith",
    "distinct", "distinctBy", "reversed", "orEmpty", "take", "drop", "toList", "toSet",
    "toMutableList", "toMutableSet",
)

private val ELEMENT_LAMBDA_CALLS = setOf(
    "filter", "filterNot", "filterIndexed", "map", "mapNotNull", "flatMap",
    "any", "all", "none", "count", "forEach", "forEachIndexed",
    "first", "firstOrNull", "last", "lastOrNull", "find", "findLast", "single", "singleOrNull",
    "sortedBy", "sortedByDescending", "distinctBy", "groupBy", "associateBy", "associateWith",
    "partition", "maxByOrNull", "minByOrNull", "sumOf",
)

private val RECEIVER_LAMBDA_CALLS = setOf("let", "also", "takeIf", "takeUnless")

private val LAMBDA_RETURN_WRAPPERS = setOf(
    "runCatching", "runCatchingNonCancellation", "remember", "viewModel", "lazy", "derivedStateOf",
)

internal val ENUM_CONST_RE = Regex("""^[A-Z][A-Za-z0-9_]*\.[A-Z][A-Za-z0-9_]*$""")

internal fun inferLocalExprSimpleType(
    expr: KtExpression?,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int = 0,
    strict: Boolean = false,
): String? {
    if (depth > 16) return null
    val u = unwrapParensDeep(expr) ?: return null
    if (u is KtStringTemplateExpression) return "String"
    inferSimpleInitializerType(u)?.let { return it }
    return when (u) {
        is KtThisExpression -> resolveEnclosingThisType(u)
        is KtNameReferenceExpression -> {
            val n = u.getReferencedName()
            if (n == "it") {
                resolveLambdaParamType(u, fileTypes, index, depth + 1, strict)
            } else if (n.firstOrNull()?.isUpperCase() == true &&
                (n in index.kotlinClassNames || n in index.classpath.externalClasses)
            ) {
                n
            } else {
                resolveVarType(u, n, fileTypes, index, depth + 1, strict)
            }
        }
        is KtDotQualifiedExpression -> inferQualifiedExprType(u.receiverExpression, u.selectorExpression, fileTypes, index, depth, strict)
        is KtSafeQualifiedExpression -> inferQualifiedExprType(u.receiverExpression, u.selectorExpression, fileTypes, index, depth, strict)
        is KtCallExpression -> inferUnqualifiedCallType(u, fileTypes, index, depth, strict)
        is KtBinaryExpression -> inferBinaryExprType(u, fileTypes, index, depth, strict)
        else -> null
    }
}

private fun inferQualifiedExprType(
    receiver: KtExpression,
    selector: KtExpression?,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int,
    strict: Boolean,
): String? = when (selector) {
    is KtNameReferenceExpression -> {
        val m = selector.getReferencedName()
        resolveMemberPropType(receiver, m, fileTypes, index, depth + 1, strict)
    }
    is KtCallExpression -> inferQualifiedCallType(receiver, selector, fileTypes, index, depth + 1, strict)
    else -> null
}

private fun resolveMemberPropType(
    receiver: KtExpression,
    member: String,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int,
    strict: Boolean = false,
): String? {
    val recvRaw = inferLocalExprSimpleType(receiver, fileTypes, index, depth, strict)
    if (recvRaw != null) {
        val recvSimple = simpleTypeName(recvRaw)
        index.resolveMemberPropertyType(recvSimple, member)?.let { return it }
    }
    if (member in INTEGER_MEMBER_PROPS) return "Int"
    return if (strict) null else index.propertyTypes[member]
}

private fun inferUnqualifiedCallType(
    call: KtCallExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int,
    strict: Boolean,
): String? {
    val cname = call.calleeExpression?.text ?: return null
    if (cname == "Pair" || cname == "Triple") return cname
    if (cname in LAMBDA_RETURN_WRAPPERS || cname in index.lambdaReturnFunctions) {
        val last = call.lambdaArguments.singleOrNull()?.getLambdaExpression()?.bodyExpression?.statements?.lastOrNull()
        return inferLocalExprSimpleType(last, fileTypes, index, depth + 1, strict)
    }
    if (cname == "decodeFromString") {
        return call.typeArgumentList?.arguments?.singleOrNull()?.text?.trim()
    }
    val enclosingOwner = resolveDeclOwnerName(PsiTreeUtil.getParentOfType(call, KtClassOrObject::class.java))
    if (enclosingOwner != null) {
        index.resolveMemberReturnType(enclosingOwner, cname)?.let { return it }
    }
    if (strict && cname !in index.topLevelFunctions) return null
    return index.functionReturnTypes[cname]
}

private fun inferBinaryExprType(
    u: KtBinaryExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int,
    strict: Boolean,
): String? {
    if (u.operationToken == KtTokens.ELVIS) {
        return inferLocalExprSimpleType(u.left, fileTypes, index, depth + 1, strict)
    }
    if (u.operationReference.text == "to") return "Pair"
    val lt = inferLocalExprSimpleType(u.left, fileTypes, index, depth + 1, strict)
    val rt = inferLocalExprSimpleType(u.right, fileTypes, index, depth + 1, strict)
    return if (lt == "Long" || rt == "Long") "Long" else if (lt == "Int" && rt == "Int") "Int" else null
}

private fun resolveLambdaParamType(
    anchor: PsiElement,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int,
    strict: Boolean,
): String? {
    val lambda = PsiTreeUtil.getParentOfType(anchor, KtLambdaExpression::class.java) ?: return null
    val call = PsiTreeUtil.getParentOfType(lambda, KtCallExpression::class.java) ?: return null
    val cname = call.calleeExpression?.text ?: return null
    val dot = call.parent as? KtQualifiedExpression ?: return null
    if (dot.selectorExpression !== call) return null
    val recvRaw = inferLocalExprSimpleType(dot.receiverExpression, fileTypes, index, depth + 1, strict) ?: return null
    return when {
        cname in ELEMENT_LAMBDA_CALLS -> extractCollectionElementType(recvRaw)
        cname in RECEIVER_LAMBDA_CALLS -> recvRaw.removeSuffix("?").trim()
        else -> null
    }
}

internal fun resolveVarType(
    anchor: PsiElement,
    name: String,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int = 0,
    strict: Boolean = false,
): String? {
    if (depth > 16) return if (strict) null else (fileTypes[name] ?: index.propertyTypes[name])
    var child: PsiElement = anchor
    var cur: PsiElement? = anchor.parent
    while (cur != null) {
        when (cur) {
            is KtBlockExpression -> {
                val prop = findLocalPropInBlock(cur, child, name)
                if (prop != null) {
                    prop.typeReference?.text?.trim()?.let { return it }
                    return inferLocalExprSimpleType(prop.initializer, fileTypes, index, depth + 1, strict)
                }
            }
            is KtForExpression -> {
                if (cur.loopParameter?.name == name) {
                    val rangeType = cur.loopRange?.let { resolveCollectionTypeText(it, fileTypes, index, depth + 1, strict) }
                    return rangeType?.let(::extractCollectionElementType)
                }
            }
            is KtFunctionLiteral -> {
                val lp = cur.valueParameters.firstOrNull { it.name == name }
                if (lp != null) {
                    lp.typeReference?.text?.trim()?.let { return it }
                    if (cur.valueParameters.size == 1) {
                        return resolveLambdaParamType(cur, fileTypes, index, depth + 1, strict)
                    }
                    return null
                }
            }
            is KtNamedFunction -> {
                val param = cur.valueParameters.firstOrNull { it.name == name }
                if (param != null) return param.typeReference?.text?.trim()
                val extRecv = cur.receiverTypeReference?.text?.let(::simpleTypeName)
                if (extRecv != null) {
                    index.resolveMemberPropertyType(extRecv, name)?.let { return it }
                }
            }
            is KtClassOrObject -> {
                val ownerName = resolveDeclOwnerName(cur)
                if (ownerName != null) {
                    index.resolveMemberPropertyType(ownerName, name)?.let { return it }
                }
                if (cur is KtClass) {
                    cur.primaryConstructorParameters.firstOrNull { it.name == name }
                        ?.typeReference?.text?.trim()?.let { return it }
                }
            }
        }
        child = cur
        cur = cur.parent
    }
    return if (strict) fileTypes[name] else (fileTypes[name] ?: index.propertyTypes[name])
}

private fun findLocalPropInBlock(
    block: KtBlockExpression,
    child: PsiElement,
    name: String,
): KtProperty? {
    val stmts = block.statements
    val idx = stmts.indexOfFirst { it === child || PsiTreeUtil.isAncestor(it, child, false) }
    val limit = if (idx >= 0) idx else stmts.size
    for (i in (limit - 1) downTo 0) {
        val prop = stmts[i] as? KtProperty ?: continue
        if (prop.name == name) return prop
    }
    return null
}

private fun inferQualifiedCallType(
    receiver: KtExpression,
    call: KtCallExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
    depth: Int = 0,
    strict: Boolean = false,
): String? {
    val cname = call.calleeExpression?.text ?: return null
    return when {
        cname in PAIR_RETURNING_CALLS -> "Pair"
        cname == "count" -> "Int"
        cname in COLLECTION_PRESERVING_CALLS -> inferLocalExprSimpleType(receiver, fileTypes, index, depth + 1, strict)
        cname == "let" || cname == "run" -> {
            val last = call.lambdaArguments.singleOrNull()?.getLambdaExpression()?.bodyExpression?.statements?.lastOrNull()
            inferLocalExprSimpleType(last, fileTypes, index, depth + 1, strict)
        }
        cname == "getOrNull" -> inferLocalExprSimpleType(receiver, fileTypes, index, depth + 1, strict)
        cname == "decodeFromString" -> call.typeArgumentList?.arguments?.singleOrNull()?.text?.trim()
        cname == "remove" || cname == "get" -> {
            val recvType = inferLocalExprSimpleType(receiver, fileTypes, index, depth + 1, strict) ?: return null
            extractMapValueType(recvType)
        }
        cname == "coerceAtLeast" || cname == "coerceAtMost" || cname == "coerceIn" -> {
            val hasLongArg = call.valueArguments.any {
                val t = it.getArgumentExpression()?.text?.trim() ?: ""
                t.endsWith("L") || t.endsWith("l")
            }
            if (hasLongArg) "Long" else inferLocalExprSimpleType(receiver, fileTypes, index, depth + 1, strict)
        }
        else -> {
            val recvType = inferLocalExprSimpleType(receiver, fileTypes, index, depth + 1, strict)
            val ownerRet = recvType?.let { index.resolveMemberReturnType(simpleTypeName(it), cname) }
            if (strict) ownerRet else (ownerRet ?: index.functionReturnTypes[cname])
        }
    }
}

private fun extractMapValueType(rawType: String): String? {
    val outer = rawType.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')
    if (!outer.endsWith("Map")) return null
    val inner = rawType.substringAfter('<', "").substringBeforeLast('>', "").trim()
    var depth = 0
    for ((i, ch) in inner.withIndex()) {
        when (ch) {
            '<' -> depth++
            '>' -> depth--
            ',' -> if (depth == 0) return inner.substring(i + 1).trim()
        }
    }
    return null
}

internal fun resolveDestructuringTypeName(
    init: KtExpression?,
    types: Map<String, String>,
    index: RepoIndex,
): String? {
    val u = unwrapParensDeep(init) ?: return null
    return when (u) {
        is KtCallExpression -> {
            val cname = u.calleeExpression?.text ?: return null
            if (cname in index.dataClassParams || cname in BUILTIN_POSITIONAL_PARAMS) {
                cname
            } else {
                index.functionReturnTypes[cname]?.let(::simpleTypeName)
            }
        }
        is KtDotQualifiedExpression -> {
            val sel = u.selectorExpression
            when (sel) {
                is KtCallExpression -> {
                    val cname = sel.calleeExpression?.text ?: return null
                    when {
                        cname in PAIR_RETURNING_CALLS -> "Pair"
                        cname in index.dataClassParams || cname in BUILTIN_POSITIONAL_PARAMS -> cname
                        else -> index.functionReturnTypes[cname]?.let(::simpleTypeName)
                    }
                }
                is KtNameReferenceExpression ->
                    resolveMemberPropType(u.receiverExpression, sel.getReferencedName(), types, index, 0)?.let(::simpleTypeName)
                else -> null
            }
        }
        is KtBinaryExpression -> when {
            u.operationReference.text == "to" -> "Pair"
            u.operationToken == KtTokens.ELVIS -> resolveDestructuringTypeName(u.left, types, index)
            else -> null
        }
        is KtNameReferenceExpression -> {
            val varName = u.getReferencedName()
            resolveVarType(u, varName, types, index)?.let(::simpleTypeName)
        }
        is KtIfExpression -> {
            val thenType = resolveBranchResultType(u.then, types, index)
            val elseType = resolveBranchResultType(u.`else`, types, index)
            thenType ?: elseType
        }
        is KtWhenExpression -> {
            val branchTypes = u.entries.mapNotNull { entry ->
                resolveBranchResultType(entry.expression, types, index)
            }.distinct()
            if (branchTypes.size == 1) branchTypes.first() else null
        }
        else -> null
    }
}

private fun resolveBranchResultType(
    expr: KtExpression?,
    types: Map<String, String>,
    index: RepoIndex,
): String? {
    val last = when (expr) {
        is KtBlockExpression -> expr.statements.lastOrNull()
        else -> expr
    } ?: return null
    if (last is KtThrowExpression || last is KtReturnExpression) return null
    return resolveDestructuringTypeName(last, types, index)
}

private fun simpleTypeName(rawType: String): String =
    rawType.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')

internal fun resolveForLoopElementDataClass(
    range: KtExpression?,
    types: Map<String, String>,
    index: RepoIndex,
): String? {
    val u = unwrapParensDeep(range) ?: return null
    val rawType = resolveCollectionTypeText(u, types, index) ?: return null
    val elem = extractCollectionElementType(rawType) ?: return null
    return if (elem in index.dataClassParams) elem else null
}

private fun resolveCollectionTypeText(
    expr: KtExpression,
    types: Map<String, String>,
    index: RepoIndex,
    depth: Int = 0,
    strict: Boolean = false,
): String? {
    if (depth > 16) return null
    return when (expr) {
        is KtNameReferenceExpression -> resolveVarType(expr, expr.getReferencedName(), types, index, depth + 1, strict)
        is KtDotQualifiedExpression -> {
            val sel = expr.selectorExpression
            when (sel) {
                is KtNameReferenceExpression ->
                    resolveMemberPropType(expr.receiverExpression, sel.getReferencedName(), types, index, depth + 1, strict)
                is KtCallExpression -> {
                    val cname = sel.calleeExpression?.text ?: return null
                    if (cname in COLLECTION_PRESERVING_CALLS) {
                        resolveCollectionTypeText(expr.receiverExpression, types, index, depth + 1, strict)
                    } else {
                        inferQualifiedCallType(expr.receiverExpression, sel, types, index, depth + 1, strict)
                    }
                }
                else -> null
            }
        }
        is KtSafeQualifiedExpression -> {
            val sel = expr.selectorExpression as? KtNameReferenceExpression ?: return null
            resolveMemberPropType(expr.receiverExpression, sel.getReferencedName(), types, index, depth + 1, strict)
        }
        else -> null
    }
}

private fun extractCollectionElementType(rawType: String): String? {
    val outer = rawType.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')
    if (outer !in setOf("List", "MutableList", "Set", "MutableSet", "Collection", "Iterable", "Sequence", "Array", "ArrayList")) {
        return null
    }
    val inner = rawType.substringAfter('<', "").substringBeforeLast('>', "").trim()
    if (inner.isEmpty() || inner.contains(',')) return null
    return inner.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')
}

internal fun isLikelyNonSuspendCloseCall(
    dot: KtDotQualifiedExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): Boolean {
    val call = dot.selectorExpression as? KtCallExpression ?: return false
    if (call.calleeExpression?.text != "close") return false
    val suspendOwners = index.suspendFunctionOwners["close"]
    if (suspendOwners.isNullOrEmpty()) return false
    if ("" in suspendOwners) return false
    val recv = dot.receiverExpression
    val rawType = when (recv) {
        is KtNameReferenceExpression -> resolveVarType(recv, recv.getReferencedName(), fileTypes, index)
        else -> inferLocalExprSimpleType(recv, fileTypes, index)
    }
    val recvType = rawType?.let(::simpleTypeName)
    if (recvType != null && recvType !in suspendOwners) return true
    return false
}

