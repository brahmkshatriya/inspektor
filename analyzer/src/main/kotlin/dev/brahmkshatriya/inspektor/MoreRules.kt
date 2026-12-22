package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private val COROUTINE_LAUNCH_BUILDERS = setOf("launch", "async", "produce", "actor")

private val OUTER_COROUTINE_SCOPE_BUILDERS = setOf(
    "coroutineScope", "supervisorScope", "LaunchedEffect",
    "launch", "async", "withContext", "withTimeout", "withTimeoutOrNull",
    "runBlocking", "produce", "actor", "channelFlow", "callbackFlow",
)

private val INTERVENING_SUSPEND_NON_SCOPE_LAMBDAS = setOf(
    "awaitEachGesture", "awaitPointerEventScope", "pointerInput",
    "detectTapGestures", "detectDragGestures", "detectHorizontalDragGestures",
    "detectVerticalDragGestures", "detectTransformGestures",
)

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

private val ENUM_CONST_RE = Regex("""^[A-Z][A-Za-z0-9_]*\.[A-Z][A-Za-z0-9_]*$""")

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

internal fun isConcreteCompositionLocalTypeArg(call: KtCallExpression): Boolean {
    val cname = call.calleeExpression?.text ?: return false
    if (cname != "compositionLocalOf" && cname != "staticCompositionLocalOf") return false
    val typeArg = call.typeArgumentList?.arguments?.singleOrNull()?.text?.trim() ?: return false
    if (typeArg.endsWith("?")) return false
    val lambda = call.lambdaArguments.singleOrNull()?.getLambdaExpression()
        ?: (call.valueArguments.lastOrNull()?.getArgumentExpression() as? KtLambdaExpression)
        ?: return false
    val last = lambda.bodyExpression?.statements?.lastOrNull() ?: return false
    if (last is KtThrowExpression) return false
    if (last is KtCallExpression && last.calleeExpression?.text in setOf("error", "TODO")) return false
    if (last.text.trim() == "null") return false
    // Function literal return matching explicit function type arg `() -> Int` -> `{ { 0 } }`
    if (typeArg.contains("->") && last is KtLambdaExpression) return true
    return false
}

internal fun checkIfThenToSafeAccess(
    expr: KtIfExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.`else` != null) return
    if (expr.parent is KtContainerNodeForControlStructureBody &&
        (expr.parent.parent as? KtIfExpression)?.`else` == expr.parent
    ) {
        return
    }
    val cond = unwrapParensDeep(expr.condition) as? KtBinaryExpression ?: return
    if (cond.operationToken != KtTokens.EXCLEQ) return
    val ref = when {
        cond.right?.text?.trim() == "null" -> unwrapParensDeep(cond.left) as? KtNameReferenceExpression
        cond.left?.text?.trim() == "null" -> unwrapParensDeep(cond.right) as? KtNameReferenceExpression
        else -> null
    } ?: return
    val varName = ref.getReferencedName()
    val thenExpr = expr.then ?: return
    val singleStmt = when (thenExpr) {
        is KtBlockExpression -> thenExpr.statements.singleOrNull()
        else -> thenExpr
    } ?: return
    if (PsiTreeUtil.findChildOfType(thenExpr, PsiComment::class.java) != null) return
    val dot = singleStmt as? KtDotQualifiedExpression ?: return
    if (rootReceiverName(dot) != varName) return
    if (dot.selectorExpression !is KtCallExpression) return
    emit(
        expr,
        "IfThenToSafeAccess",
        "WEAK WARNING",
        "style",
        "Foldable if-then can be simplified with safe call '$varName?.'",
    )
}

private fun rootReceiverName(expr: KtDotQualifiedExpression): String? {
    var cur: KtExpression = expr.receiverExpression
    while (cur is KtDotQualifiedExpression) {
        cur = cur.receiverExpression
    }
    return (cur as? KtNameReferenceExpression)?.getReferencedName()
}

internal fun checkCanBePrimaryConstructorProperty(
    klass: KtClass,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val ctorParams = klass.primaryConstructorParameters
        .filter { !it.hasValOrVar() && it.name != null }
        .associateBy { it.name!! }
    if (ctorParams.isEmpty()) return
    val body = klass.body ?: return
    for (prop in body.properties) {
        val name = prop.name ?: continue
        val param = ctorParams[name] ?: continue
        if (prop.hasDelegate() || prop.getter != null || prop.setter != null) continue
        if (prop.hasModifier(KtTokens.LATEINIT_KEYWORD)) continue
        val initRef = unwrapParensDeep(prop.initializer) as? KtNameReferenceExpression ?: continue
        if (initRef.getReferencedName() != name) continue
        val propType = prop.typeReference?.text?.trim()
        val paramType = param.typeReference?.text?.trim()
        if (propType != null && paramType != null && propType != paramType) continue
        emit(
            prop.nameIdentifier ?: prop,
            "CanBePrimaryConstructorProperty",
            "WEAK WARNING",
            "style",
            "Property '$name' is explicitly assigned to parameter '$name' and can be declared in the primary constructor",
        )
    }
}

internal fun checkCanBeParameter(
    klass: KtClass,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (klass.isData() || klass.isAnnotation() || klass.isInterface() || klass.isEnum()) return
    if (klass.hasModifier(KtTokens.VALUE_KEYWORD) ||
        klass.hasModifier(KtTokens.INLINE_KEYWORD) ||
        klass.hasModifier(KtTokens.EXPECT_KEYWORD) ||
        klass.hasModifier(KtTokens.ACTUAL_KEYWORD)
    ) return
    if (klass.annotationEntries.any { it.shortName?.asString() == "Serializable" }) return

    val candidates = klass.primaryConstructorParameters.filter { p ->
        p.hasValOrVar() &&
            !p.isMutable &&
            p.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
            !p.hasModifier(KtTokens.OVERRIDE_KEYWORD) &&
            p.annotationEntries.isEmpty() &&
            p.name != null &&
            !p.name!!.startsWith("_")
    }
    if (candidates.isEmpty()) return
    val body = klass.body ?: return

    for (param in candidates) {
        val name = param.name ?: continue
        var usedInInitOrPropInit = false
        var usedInMethodOrAccessor = false
        body.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (usedInMethodOrAccessor) return
                if (expression.getReferencedName() != name) return
                val parent = expression.parent
                if (parent is KtValueArgumentName) return
                if (parent is KtDotQualifiedExpression && parent.selectorExpression === expression) return
                if (parent is KtSafeQualifiedExpression && parent.selectorExpression === expression) return
                if (isInsideClassInitOnly(expression, body)) {
                    usedInInitOrPropInit = true
                } else {
                    usedInMethodOrAccessor = true
                }
            }
        })
        if (usedInInitOrPropInit && !usedInMethodOrAccessor) {
            emit(
                param.valOrVarKeyword ?: param.nameIdentifier ?: param,
                "CanBeParameter",
                "WARNING",
                "unused",
                "Constructor parameter '$name' is only used during initialization and never as a property",
            )
        }
    }
}

private fun isInsideClassInitOnly(el: PsiElement, classBody: KtClassBody): Boolean {
    var cur: PsiElement? = el.parent
    while (cur != null && cur !== classBody) {
        when (cur) {
            is KtNamedFunction, is KtPropertyAccessor, is KtSecondaryConstructor, is KtClassOrObject -> return false
            is KtClassInitializer -> if (cur.parent === classBody) return true
            is KtProperty -> if (cur.parent === classBody) return true
        }
        cur = cur.parent
    }
    return false
}

internal fun checkFoldInitializerAndIfToElvis(
    stmt: KtProperty,
    nextStmt: KtExpression?,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (stmt.isVar || stmt.hasDelegate() || stmt.typeReference != null) return
    val name = stmt.name ?: return
    val init = stmt.initializer ?: return
    if (init is KtBinaryExpression && init.operationToken == KtTokens.ELVIS) return
    val ifExpr = nextStmt as? KtIfExpression ?: return
    if (ifExpr.`else` != null) return
    val cond = unwrapParensDeep(ifExpr.condition) as? KtBinaryExpression ?: return
    if (cond.operationToken != KtTokens.EQEQ) return
    val checkedName = when {
        cond.right?.text?.trim() == "null" -> (unwrapParensDeep(cond.left) as? KtNameReferenceExpression)?.getReferencedName()
        cond.left?.text?.trim() == "null" -> (unwrapParensDeep(cond.right) as? KtNameReferenceExpression)?.getReferencedName()
        else -> null
    }
    if (checkedName != name) return
    val thenExpr = ifExpr.then ?: return
    val single = when (thenExpr) {
        is KtBlockExpression -> thenExpr.statements.singleOrNull()
        else -> thenExpr
    } ?: return
    val isTerminating = single is KtReturnExpression || single is KtThrowExpression ||
        single is KtBreakExpression || single is KtContinueExpression
    if (!isTerminating) return
    if (PsiTreeUtil.findChildOfType(ifExpr, PsiComment::class.java) != null) return
    emit(
        ifExpr,
        "FoldInitializerAndIfToElvis",
        "WEAK WARNING",
        "style",
        "Initializer for '$name' and null-check can be folded using '?:'",
    )
}

internal fun checkReplaceManualRangeWithIndicesCalls(
    forExpr: KtForExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val range = unwrapParensDeep(forExpr.loopRange) as? KtBinaryExpression ?: return
    if (range.left?.text?.trim() != "0") return
    val op = range.operationReference.text
    val right = unwrapParensDeep(range.right) as? KtDotQualifiedExpression ?: return
    val selName = (right.selectorExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return
    val matches = ((op == "until" || op == "..<") && (selName == "size" || selName == "length")) ||
        (op == ".." && selName == "lastIndex")
    if (!matches) return
    val recv = right.receiverExpression.text.trim()
    emit(
        range,
        "ReplaceManualRangeWithIndicesCalls",
        "WEAK WARNING",
        "style",
        "Range '${range.text}' can be replaced with '$recv.indices' (or '$recv.withIndex()')",
    )
}

internal fun checkSuspiciousCallableReferenceInLambda(
    lambda: KtLambdaExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val stmts = lambda.bodyExpression?.statements ?: return
    if (stmts.size != 1) return
    val ref = stmts[0] as? KtCallableReferenceExpression ?: return
    emit(
        ref,
        "SuspiciousCallableReferenceInLambda",
        "WARNING",
        "bug",
        "Suspicious callable reference '${ref.text}' as the only element in lambda",
    )
}

internal fun checkSuspiciousImplicitCoroutineScopeReceiverAccess(
    call: KtCallExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val callee = call.calleeExpression?.text ?: return
    if (callee !in COROUTINE_LAUNCH_BUILDERS) return
    val parent = call.parent
    if (parent is KtQualifiedExpression && parent.selectorExpression === call) return

    var passedInterveningSuspend = false
    var cur: PsiElement? = call.parent
    while (cur != null && cur !is KtFile) {
        when (cur) {
            is KtLambdaExpression -> {
                val outerCall = PsiTreeUtil.getParentOfType(cur, KtCallExpression::class.java)
                val outerName = outerCall?.calleeExpression?.text
                if (outerName in OUTER_COROUTINE_SCOPE_BUILDERS) {
                    if (passedInterveningSuspend) {
                        emit(
                            call.calleeExpression ?: call,
                            "SuspiciousImplicitCoroutineScopeReceiverAccess",
                            "WARNING",
                            "bug",
                            "Suspicious implicit 'CoroutineScope' receiver access for '$callee' inside suspending context",
                        )
                    }
                    return
                }
                if (outerName in INTERVENING_SUSPEND_NON_SCOPE_LAMBDAS) {
                    passedInterveningSuspend = true
                }
            }
            is KtNamedFunction -> {
                if (cur.hasModifier(KtTokens.SUSPEND_KEYWORD)) {
                    passedInterveningSuspend = true
                } else {
                    return
                }
            }
            is KtClassOrObject -> {
                val isScopeClass = cur.superTypeListEntries.any {
                    it.typeReference?.text?.substringBefore('<')?.trim()?.endsWith("CoroutineScope") == true
                }
                if (isScopeClass && passedInterveningSuspend) {
                    emit(
                        call.calleeExpression ?: call,
                        "SuspiciousImplicitCoroutineScopeReceiverAccess",
                        "WARNING",
                        "bug",
                        "Suspicious implicit 'CoroutineScope' receiver access for '$callee' inside suspending function",
                    )
                }
                return
            }
        }
        cur = cur.parent
    }
}

internal fun checkSameParameterValueInScope(
    ktFile: KtFile,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val privateFns = PsiTreeUtil.findChildrenOfType(ktFile, KtNamedFunction::class.java).filter { fn ->
        fn.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
            !fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) &&
            !fn.hasModifier(KtTokens.OPERATOR_KEYWORD) &&
            !fn.hasModifier(KtTokens.INFIX_KEYWORD) &&
            fn.receiverTypeReference == null &&
            fn.name != null &&
            fn.valueParameters.isNotEmpty()
    }
    if (privateFns.isEmpty()) return

    val byNameCount = HashMap<String, Int>()
    for (fn in PsiTreeUtil.findChildrenOfType(ktFile, KtNamedFunction::class.java)) {
        fn.name?.let { byNameCount[it] = (byNameCount[it] ?: 0) + 1 }
    }
    val callableRefNames = PsiTreeUtil.findChildrenOfType(ktFile, KtCallableReferenceExpression::class.java)
        .map { it.callableReference.getReferencedName() }
        .toSet()

    for (fn in privateFns) {
        val name = fn.name ?: continue
        if ((byNameCount[name] ?: 0) > 1 || name in callableRefNames) continue
        val searchRoot: PsiElement = PsiTreeUtil.getParentOfType(fn, KtClassOrObject::class.java) ?: ktFile
        val calls = PsiTreeUtil.findChildrenOfType(searchRoot, KtCallExpression::class.java).filter { call ->
            if (call.calleeExpression?.text != name) return@filter false
            val p = call.parent
            p !is KtQualifiedExpression || p.selectorExpression !== call || p.receiverExpression is KtThisExpression
        }
        if (calls.isEmpty()) continue
        evaluateSameParamsForFunction(fn, calls, emit)
    }
}

private fun evaluateSameParamsForFunction(
    fn: KtNamedFunction,
    calls: List<KtCallExpression>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val params = fn.valueParameters
    if (params.any { it.isVarArg }) return
    if (calls.any { c -> c.valueArguments.any { it.isSpread } }) return

    for ((idx, param) in params.withIndex()) {
        val pName = param.name ?: continue
        if (pName.startsWith("_")) continue
        val pType = param.typeReference?.text?.trim() ?: ""
        if (pType.contains("->")) continue

        val values = HashSet<String>()
        var allConstant = true
        for (call in calls) {
            val argExpr = resolveCallArgExpression(call, idx, pName)
            val effective = argExpr ?: param.defaultValue
            val constText = extractSimpleConstantText(effective)
            if (constText == null) {
                allConstant = false
                break
            }
            values.add(constText)
            if (values.size > 1) {
                allConstant = false
                break
            }
        }
        if (allConstant && values.size == 1) {
            val constant = values.first()
            emit(
                param.nameIdentifier ?: param,
                "SameParameterValue",
                "WARNING",
                "warning",
                "Value of parameter '$pName' is always '$constant'",
            )
        }
    }
}

private fun resolveCallArgExpression(call: KtCallExpression, paramIndex: Int, paramName: String): KtExpression? {
    for (arg in call.valueArguments) {
        if (arg.getArgumentName()?.asName?.asString() == paramName) {
            return arg.getArgumentExpression()
        }
    }
    val positional = call.valueArguments.takeWhile { !it.isNamed() && it !is KtLambdaArgument }
    if (paramIndex < positional.size) {
        return positional[paramIndex].getArgumentExpression()
    }
    return null
}

private fun extractSimpleConstantText(expr: KtExpression?): String? {
    val u = unwrapParensDeep(expr) ?: return null
    return when (u) {
        is KtConstantExpression -> u.text.trim()
        is KtPrefixExpression ->
            if ((u.operationToken == KtTokens.MINUS || u.operationToken == KtTokens.PLUS) &&
                u.baseExpression is KtConstantExpression
            ) {
                u.text.trim()
            } else {
                null
            }
        is KtStringTemplateExpression ->
            if (u.entries.none { it is KtStringTemplateEntryWithExpression }) u.text.trim() else null
        else -> null
    }
}

internal fun checkSameReturnValuePropertyGetter(
    prop: KtProperty,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (prop.isLocal) return
    if (prop.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
        prop.hasModifier(KtTokens.OPEN_KEYWORD) ||
        prop.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
        prop.hasModifier(KtTokens.EXPECT_KEYWORD) ||
        prop.hasModifier(KtTokens.ACTUAL_KEYWORD)
    ) return
    val parentClass = prop.parent?.parent as? KtClass
    if (parentClass != null && parentClass.isInterface()) return
    val getter = prop.getter ?: return
    if (getter.hasBlockBody()) return
    val body = getter.bodyExpression ?: return
    val txt = body.text.trim()
    val isConst = txt == "null" || txt == "true" || txt == "false" || ENUM_CONST_RE.matches(txt)
    if (isConst) {
        emit(
            getter,
            "SameReturnValue",
            "WARNING",
            "warning",
            "Property getter for '${prop.name}' always returns '$txt'",
        )
    }
}

private fun unwrapParensDeep(expr: KtExpression?): KtExpression? {
    var cur = expr
    while (cur is KtParenthesizedExpression) {
        cur = cur.expression
    }
    return cur
}
