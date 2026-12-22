package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

internal val BUILTIN_POSITIONAL_PARAMS: Map<String, List<String>> = mapOf(
    "Pair" to listOf("first", "second"),
    "Triple" to listOf("first", "second", "third"),
    "IndexedValue" to listOf("index", "value"),
)

internal val STANDARD_MATCHING_DESTRUCTURING_TUPLES: Set<List<String>> = setOf(
    listOf("key", "value"),
    listOf("first", "second"),
    listOf("first", "second", "third"),
    listOf("index", "value"),
)

private val INTEGER_TYPES = setOf("Int", "Long", "Short", "Byte", "UInt", "ULong", "UShort", "UByte", "Char")

private val NON_COMPOSITION_LAMBDA_CALLS = setOf(
    "LaunchedEffect", "DisposableEffect", "SideEffect", "remember", "rememberSaveable",
    "derivedStateOf", "snapshotFlow", "produceState", "rememberUpdatedState",
    "pointerInput", "detectTapGestures", "detectDragGestures", "detectHorizontalDragGestures",
    "detectVerticalDragGestures", "awaitPointerEventScope", "awaitEachGesture",
    "drawBehind", "drawWithContent", "drawWithCache", "onDrawBehind", "onDrawWithContent",
    "Canvas", "graphicsLayer", "layout", "offset", "onPlaced", "onGloballyPositioned",
    "onSizeChanged", "onRemeasured", "onPreDraw", "clickable", "combinedClickable",
    "selectable", "toggleable", "semantics", "clearAndSetSemantics", "onKeyEvent",
    "onPreviewKeyEvent", "onFocusChanged", "launch", "async", "withContext", "collect",
    "collectLatest", "animateTo", "snapTo", "scrollTo", "animateScrollToItem", "onDispose",
)

private val NON_COMPOSITION_ARG_PREFIXES = listOf("on", "measure", "transition", "animation", "contentKey")

private val REMEMBER_STATE_FACTORIES: Map<String, String> = mapOf(
    "rememberSearchBarState" to "SearchBarState",
    "rememberLazyListState" to "LazyListState",
    "rememberLazyGridState" to "LazyGridState",
    "rememberLazyStaggeredGridState" to "LazyStaggeredGridState",
    "rememberScrollState" to "ScrollState",
    "rememberPagerState" to "PagerState",
    "rememberTextFieldState" to "TextFieldState",
    "rememberModalBottomSheetState" to "SheetState",
    "rememberBottomSheetState" to "SheetState",
    "rememberDrawerState" to "DrawerState",
    "rememberTooltipState" to "TooltipState",
    "Animatable" to "Animatable",
)

private val SIMPLIFIABLE_FILTER_FOLLOWERS = setOf(
    "first", "firstOrNull", "last", "lastOrNull",
    "single", "singleOrNull", "any", "none", "count",
)

private val SIMPLIFIABLE_SORTED_BY_FOLLOWERS = setOf("first", "firstOrNull")

private val SET_FACTORY_NAMES = setOf("setOf", "mutableSetOf", "hashSetOf", "linkedSetOf")
private val MAP_FACTORY_NAMES = setOf("mapOf", "mutableMapOf", "hashMapOf", "linkedMapOf")

private data class ComparisonRange(
    val lesser: KtExpression,
    val greater: KtExpression,
    val strict: Boolean,
) {
    fun inverted(): ComparisonRange = ComparisonRange(greater, lesser, !strict)
}

internal fun checkTwoComparisonsToRangeExpanded(
    expr: KtBinaryExpression,
    types: Map<String, String>,
    index: RepoIndex,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val op = expr.operationToken
    val negated = when (op) {
        KtTokens.ANDAND -> false
        KtTokens.OROR -> true
        else -> return
    }
    val rawLeft = extractLeftComparison(expr.left, op) ?: return
    val rawRight = asComparisonRange(expr.right) ?: return
    val left = if (negated) rawLeft.inverted() else rawLeft
    val right = if (negated) rawRight.inverted() else rawRight

    val rangePair = orderRangePair(left, right) ?: return
    val low = rangePair.first
    val high = rangePair.second
    val target = low.greater
    if (target is KtConstantExpression) return
    if (PsiTreeUtil.findChildOfType(target, KtCallExpression::class.java) != null) return
    if (!isSimpleRangeBound(low.lesser) || !isSimpleRangeBound(high.greater)) return
    if (low.lesser.text.trim() == high.greater.text.trim()) return

    if (low.strict && !supportsExclusiveLowerBound(low.lesser, high.greater, target, types, index)) {
        return
    }
    val rangeOp = if (negated) "!in" else "in"
    emit(
        expr,
        "ConvertTwoComparisonsToRangeCheck",
        "WEAK WARNING",
        "style",
        "Two comparisons should be converted to a range check ('$rangeOp')",
    )
}

private fun extractLeftComparison(left: KtExpression?, logicalOp: Any): ComparisonRange? {
    asComparisonRange(left)?.let { return it }
    val nested = unwrapParens(left) as? KtBinaryExpression ?: return null
    if (nested.operationToken != logicalOp) return null
    return asComparisonRange(nested.right)
}

private fun unwrapParens(expr: KtExpression?): KtExpression? {
    var cur = expr
    while (cur is KtParenthesizedExpression) {
        cur = cur.expression
    }
    return cur
}

private fun asComparisonRange(expr: KtExpression?): ComparisonRange? {
    val bin = unwrapParens(expr) as? KtBinaryExpression ?: return null
    val l = unwrapParens(bin.left) ?: return null
    val r = unwrapParens(bin.right) ?: return null
    return when (bin.operationToken) {
        KtTokens.LT -> ComparisonRange(l, r, strict = true)
        KtTokens.LTEQ -> ComparisonRange(l, r, strict = false)
        KtTokens.GT -> ComparisonRange(r, l, strict = true)
        KtTokens.GTEQ -> ComparisonRange(r, l, strict = false)
        else -> null
    }
}

private fun orderRangePair(
    first: ComparisonRange,
    second: ComparisonRange,
): Pair<ComparisonRange, ComparisonRange>? {
    if (first.greater.text.trim() == second.lesser.text.trim()) return first to second
    if (second.greater.text.trim() == first.lesser.text.trim()) return second to first
    return null
}

private fun isSimpleRangeBound(expr: KtExpression): Boolean =
    when (expr) {
        is KtConstantExpression, is KtNameReferenceExpression -> true
        is KtPrefixExpression ->
            (expr.operationToken == KtTokens.MINUS || expr.operationToken == KtTokens.PLUS) &&
                expr.baseExpression is KtConstantExpression
        else -> false
    }

private fun isFloatOrDoubleLiteral(expr: KtExpression): Boolean {
    val t = expr.text.trim().removePrefix("-").removePrefix("+")
    return t.contains('.') || t.endsWith("f", ignoreCase = true) || t.endsWith("d", ignoreCase = true)
}

private fun isIntegerLiteral(expr: KtExpression): Boolean {
    val t = expr.text.trim().removePrefix("-").removePrefix("+")
    if (t.isEmpty() || isFloatOrDoubleLiteral(expr)) return false
    val digits = t.removeSuffix("L").removeSuffix("l").removeSuffix("U").removeSuffix("u").replace("_", "")
    return digits.isNotEmpty() && digits.all { it.isDigit() }
}

private fun supportsExclusiveLowerBound(
    lowBound: KtExpression,
    highBound: KtExpression,
    target: KtExpression,
    types: Map<String, String>,
    index: RepoIndex,
): Boolean {
    if (isFloatOrDoubleLiteral(lowBound) || isFloatOrDoubleLiteral(highBound)) return false
    if (isIntegerLiteral(lowBound) || isIntegerLiteral(highBound)) return true
    for (candidate in listOf(target, lowBound, highBound)) {
        val raw = when (candidate) {
            is KtNameReferenceExpression -> resolveVarType(candidate, candidate.getReferencedName(), types, index)
            else -> inferLocalExprSimpleType(candidate, types, index)
        }
        val simple = raw?.substringBefore('<')?.removeSuffix("?")?.trim()
        if (simple in INTEGER_TYPES) return true
    }
    return false
}

internal fun checkLocalExactCopy(
    stmt: KtProperty,
    pName: String,
    remaining: List<KtExpression>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (stmt.isVar || stmt.hasDelegate() || stmt.typeReference != null) return
    val initRef = stmt.initializer as? KtNameReferenceExpression ?: return
    val origName = initRef.getReferencedName()
    if (origName == pName || origName == "it" || origName.startsWith("_")) return
    if (PsiTreeUtil.findChildOfType(stmt, PsiComment::class.java) != null) return
    if (!isImmutableLocalOrParamInScope(stmt, origName)) return
    if (isRedeclaredInStatements(origName, remaining)) return
    emit(
        stmt.nameIdentifier ?: stmt,
        "UnnecessaryVariable",
        "WEAK WARNING",
        "style",
        "Variable is same as '$origName' and can be inlined",
    )
}

private fun isImmutableLocalOrParamInScope(anchor: PsiElement, name: String): Boolean {
    var child: PsiElement = anchor
    var cur: PsiElement? = anchor.parent
    while (cur != null) {
        when (cur) {
            is KtBlockExpression -> {
                val found = lookupPrecedingLocalDecl(cur, child, name)
                if (found != null) return found
            }
            is KtFunctionLiteral -> {
                if (cur.valueParameters.any { paramDeclares(it, name) }) return true
            }
            is KtForExpression -> {
                if (cur.loopParameter?.let { paramDeclares(it, name) } == true) return true
            }
            is KtCatchClause -> {
                if (cur.catchParameter?.name == name) return true
            }
            is KtNamedFunction -> {
                return cur.valueParameters.any { it.name == name }
            }
            is KtSecondaryConstructor, is KtPropertyAccessor, is KtAnonymousInitializer -> {
                val params = (cur as? KtDeclarationWithBody)?.valueParameters.orEmpty()
                return params.any { it.name == name }
            }
            is KtClassOrObject -> return false
        }
        child = cur
        cur = cur.parent
    }
    return false
}

private fun lookupPrecedingLocalDecl(block: KtBlockExpression, stopAt: PsiElement, name: String): Boolean? {
    val stmts = block.statements
    val idx = stmts.indexOfFirst { it === stopAt || PsiTreeUtil.isAncestor(it, stopAt, false) }
    val limit = if (idx >= 0) idx else stmts.size
    for (i in (limit - 1) downTo 0) {
        when (val s = stmts[i]) {
            is KtProperty -> if (s.name == name) return !s.isVar && !s.hasDelegate()
            is KtDestructuringDeclaration -> {
                if (s.entries.any { it.name == name }) return !s.isVar
            }
        }
    }
    return null
}

private fun paramDeclares(param: KtParameter, name: String): Boolean {
    if (param.name == name) return true
    return param.destructuringDeclaration?.entries?.any { it.name == name } == true
}

private fun isRedeclaredInStatements(name: String, stmts: List<KtExpression>): Boolean =
    stmts.any { s ->
        (s is KtProperty && s.name == name) ||
            (s is KtDestructuringDeclaration && s.entries.any { it.name == name })
    }

internal fun checkFrequentlyChangingRead(
    expr: KtQualifiedExpression,
    index: RepoIndex,
    filePropertyTypes: Map<String, String>,
    frequentlyChangingSimpleNames: Set<String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (frequentlyChangingSimpleNames.isEmpty()) return
    val memberName = when (val sel = expr.selectorExpression) {
        is KtNameReferenceExpression -> sel.getReferencedName()
        is KtCallExpression -> sel.calleeExpression?.text
        else -> null
    } ?: return
    if (memberName !in frequentlyChangingSimpleNames) return
    if (isAssignmentLhs(expr)) return
    if (!isInsideComposition(expr)) return

    val recvType = resolveReceiverSimpleType(expr.receiverExpression, filePropertyTypes) ?: return
    val key = "$recvType.$memberName"
    val isFrequentlyChanging =
        key in index.classpath.frequentlyChangingMembers || key in index.frequentlyChangingMembers
    if (!isFrequentlyChanging) return

    emit(
        expr.selectorExpression ?: expr,
        "AndroidLintFrequentlyChangingValue",
        "WARNING",
        "bug",
        "Reading a value annotated with @FrequentlyChangingValue inside composition",
    )
}

private fun isAssignmentLhs(expr: KtExpression): Boolean {
    val parent = expr.parent as? KtBinaryExpression ?: return false
    return parent.left == expr && parent.operationToken in setOf(
        KtTokens.EQ, KtTokens.PLUSEQ, KtTokens.MINUSEQ, KtTokens.MULTEQ, KtTokens.DIVEQ, KtTokens.PERCEQ,
    )
}

private fun resolveReceiverSimpleType(
    receiver: KtExpression,
    filePropertyTypes: Map<String, String>,
): String? {
    val ref = unwrapParens(receiver) as? KtNameReferenceExpression ?: return null
    val varName = ref.getReferencedName()
    resolveLocalDeclaredType(ref, varName)?.let { return it }
    return filePropertyTypes[varName]?.substringBefore('<')?.removeSuffix("?")?.trim()
}

private fun resolveLocalDeclaredType(anchor: PsiElement, name: String): String? {
    var child: PsiElement = anchor
    var cur: PsiElement? = anchor.parent
    while (cur != null) {
        when (cur) {
            is KtBlockExpression -> {
                val stmts = cur.statements
                val idx = stmts.indexOfFirst { it === child || PsiTreeUtil.isAncestor(it, child, false) }
                val limit = if (idx >= 0) idx else stmts.size
                for (i in (limit - 1) downTo 0) {
                    val prop = stmts[i] as? KtProperty ?: continue
                    if (prop.name != name) continue
                    return inferPropertySimpleType(prop)
                }
            }
            is KtNamedFunction -> {
                val param = cur.valueParameters.firstOrNull { it.name == name }
                if (param != null) {
                    return param.typeReference?.text?.substringBefore('<')?.removeSuffix("?")?.trim()
                }
                return null
            }
        }
        child = cur
        cur = cur.parent
    }
    return null
}

private fun inferPropertySimpleType(prop: KtProperty): String? {
    prop.typeReference?.text?.let {
        return it.substringBefore('<').removeSuffix("?").trim()
    }
    val initCall = prop.initializer as? KtCallExpression ?: return null
    val callee = initCall.calleeExpression?.text ?: return null
    REMEMBER_STATE_FACTORIES[callee]?.let { return it }
    if (callee == "remember" || callee == "rememberSaveable") {
        val bodyExpr = initCall.lambdaArguments.firstOrNull()
            ?.getLambdaExpression()?.bodyExpression?.statements?.lastOrNull()
        val innerCallee = (bodyExpr as? KtCallExpression)?.calleeExpression?.text
        if (innerCallee != null && innerCallee.firstOrNull()?.isUpperCase() == true) {
            return innerCallee
        }
    }
    return null
}

private fun isInsideComposition(el: PsiElement): Boolean {
    var cur: PsiElement? = el.parent
    while (cur != null) {
        if (cur is KtNamedFunction) {
            return cur.annotationEntries.any { it.shortName?.asString() == "Composable" }
        }
        if (cur is KtLambdaExpression) {
            val status = classifyLambdaCompositionContext(cur)
            if (status != null) return status
        }
        if (cur is KtClassOrObject && cur !is KtObjectDeclaration) return false
        cur = cur.parent
    }
    return false
}

private fun classifyLambdaCompositionContext(lambda: KtLambdaExpression): Boolean? {
    val valArg = lambda.parent as? KtValueArgument
    val argName = valArg?.getArgumentName()?.asName?.asString()
    if (argName != null && NON_COMPOSITION_ARG_PREFIXES.any { argName.startsWith(it) }) {
        return false
    }
    val call = PsiTreeUtil.getParentOfType(lambda, KtCallExpression::class.java)
    val callee = call?.calleeExpression?.text ?: return false
    if (callee in NON_COMPOSITION_LAMBDA_CALLS) return false
    if ((callee == "Layout" || callee == "SubcomposeLayout") && argName != "content") {
        return false
    }
    if (callee in INLINE_TRANSPARENT_LAMBDAS) return null
    if (callee.firstOrNull()?.isUpperCase() == true) return null
    return false
}

internal fun checkSimplifiableCallChain(
    expr: KtDotQualifiedExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val outerCall = expr.selectorExpression as? KtCallExpression ?: return
    val outerName = outerCall.calleeExpression?.text ?: return
    val innerDot = expr.receiverExpression as? KtDotQualifiedExpression ?: return
    val innerCall = innerDot.selectorExpression as? KtCallExpression ?: return
    val innerName = innerCall.calleeExpression?.text ?: return

    val innerHasLambda = innerCall.lambdaArguments.isNotEmpty() || innerCall.valueArguments.size == 1
    val outerHasNoArgs = outerCall.valueArguments.isEmpty() && outerCall.lambdaArguments.isEmpty()

    val replacement = when {
        innerName == "filter" && innerHasLambda && outerHasNoArgs && outerName in SIMPLIFIABLE_FILTER_FOLLOWERS ->
            "$outerName { ... }"
        innerName == "map" && innerHasLambda && outerHasNoArgs && outerName == "filterNotNull" ->
            "mapNotNull { ... }"
        innerName == "map" && innerHasLambda && outerHasNoArgs && outerName == "flatten" ->
            "flatMap { ... }"
        innerName == "sortedBy" && innerHasLambda && outerHasNoArgs && outerName in SIMPLIFIABLE_SORTED_BY_FOLLOWERS ->
            if (outerName == "first") "minBy { ... }" else "minByOrNull { ... }"
        innerName == "sortedByDescending" && innerHasLambda && outerHasNoArgs && outerName in SIMPLIFIABLE_SORTED_BY_FOLLOWERS ->
            if (outerName == "first") "maxBy { ... }" else "maxByOrNull { ... }"
        else -> null
    } ?: return

    emit(
        expr,
        "SimplifiableCallChain",
        "WEAK WARNING",
        "style",
        "Call chain '$innerName { ... }.$outerName()' can be simplified to '$replacement'",
    )
}

internal fun checkSimpleRedundantLet(
    expr: KtQualifiedExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val call = expr.selectorExpression as? KtCallExpression ?: return
    if (call.calleeExpression?.text != "let") return
    val lambda = call.lambdaArguments.singleOrNull()?.getLambdaExpression()
        ?: (call.valueArguments.singleOrNull()?.getArgumentExpression() as? KtLambdaExpression)
        ?: return
    val bodyStmts = lambda.bodyExpression?.statements ?: return
    if (bodyStmts.size != 1) return
    val paramName = lambda.valueParameters.singleOrNull()?.name ?: "it"
    val singleText = bodyStmts[0].text.trim()
    if (singleText == paramName) {
        emit(
            call,
            "SimpleRedundantLet",
            "WEAK WARNING",
            "style",
            "Redundant '.let { $paramName }' call can be removed",
        )
    }
}

internal fun checkThrowableNotThrown(
    stmt: KtExpression,
    isLast: Boolean,
    isUnitBlock: Boolean,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (isLast && !isUnitBlock) return
    val call = when (stmt) {
        is KtCallExpression -> stmt
        is KtDotQualifiedExpression -> stmt.selectorExpression as? KtCallExpression
        else -> null
    } ?: return
    val name = call.calleeExpression?.text ?: return
    if (name.firstOrNull()?.isUpperCase() != true) return
    if (!name.endsWith("Exception") && !name.endsWith("Error") && name != "Throwable") return
    emit(
        stmt,
        "KotlinThrowableNotThrown",
        "WARNING",
        "bug",
        "Throwable instance '$name(...)' is created but not thrown",
    )
}

internal fun checkEnumValuesDeprecated(
    expr: KtDotQualifiedExpression,
    index: RepoIndex,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val call = expr.selectorExpression as? KtCallExpression ?: return
    if (call.calleeExpression?.text != "values") return
    if (call.valueArguments.isNotEmpty() || call.lambdaArguments.isNotEmpty()) return
    val recvName = (expr.receiverExpression as? KtNameReferenceExpression)?.getReferencedName() ?: return
    if (recvName in index.enumClassNames || recvName in index.classpath.enumClasses) {
        emit(
            call,
            "EnumValuesSoftDeprecate",
            "WEAK WARNING",
            "style",
            "'$recvName.values()' should be replaced with '$recvName.entries'",
        )
    }
}

internal fun checkNaNEquality(
    expr: KtBinaryExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val op = expr.operationToken
    if (op != KtTokens.EQEQ && op != KtTokens.EXCLEQ && op != KtTokens.EQEQEQ && op != KtTokens.EXCLEQEQEQ) return
    val lText = expr.left?.text?.trim() ?: return
    val rText = expr.right?.text?.trim() ?: return
    val isNaN = lText == "Double.NaN" || lText == "Float.NaN" || rText == "Double.NaN" || rText == "Float.NaN"
    if (isNaN) {
        emit(
            expr,
            "ConvertNaNEquality",
            "WARNING",
            "bug",
            "Comparing with NaN using '${expr.operationReference.text}' is always ${if (op == KtTokens.EQEQ || op == KtTokens.EQEQEQ) "false" else "true"}; use '.isNaN()'",
        )
    }
}

internal fun checkDuplicateSetOrMapArgs(
    call: KtCallExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val name = call.calleeExpression?.text ?: return
    val args = call.valueArguments
    if (args.size < 2) return
    if (name in SET_FACTORY_NAMES) {
        val seen = HashSet<String>()
        for (arg in args) {
            val expr = arg.getArgumentExpression() ?: continue
            if (!isPureKeyExpr(expr)) continue
            val key = expr.text.trim()
            if (!seen.add(key)) {
                emit(
                    arg,
                    "DuplicateArgumentsInSetOfAndMapOfFunctions",
                    "WARNING",
                    "bug",
                    "Duplicate element '$key' in '$name(...)'",
                )
            }
        }
    } else if (name in MAP_FACTORY_NAMES) {
        val seen = HashSet<String>()
        for (arg in args) {
            val pairExpr = arg.getArgumentExpression() as? KtBinaryExpression ?: continue
            if (pairExpr.operationReference.text != "to") continue
            val keyExpr = pairExpr.left ?: continue
            if (!isPureKeyExpr(keyExpr)) continue
            val key = keyExpr.text.trim()
            if (!seen.add(key)) {
                emit(
                    keyExpr,
                    "DuplicateArgumentsInSetOfAndMapOfFunctions",
                    "WARNING",
                    "bug",
                    "Duplicate key '$key' in '$name(...)'",
                )
            }
        }
    }
}

private fun isPureKeyExpr(expr: KtExpression): Boolean =
    when (expr) {
        is KtConstantExpression, is KtNameReferenceExpression -> true
        is KtStringTemplateExpression -> expr.entries.none { it is KtStringTemplateEntryWithExpression }
        is KtDotQualifiedExpression ->
            expr.receiverExpression is KtNameReferenceExpression && expr.selectorExpression is KtNameReferenceExpression
        else -> false
    }

internal fun checkSizeCheckShortcuts(
    expr: KtBinaryExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val op = expr.operationToken
    if (op != KtTokens.EQEQ && op != KtTokens.EXCLEQ && op != KtTokens.GT && op != KtTokens.LT) return
    val l = expr.left ?: return
    val r = expr.right ?: return
    val sizeCheck = when {
        r.text.trim() == "0" && isSizeOrLengthExpr(l) -> l to true
        l.text.trim() == "0" && isSizeOrLengthExpr(r) -> r to false
        else -> return
    }
    val sizeExpr = sizeCheck.first
    val zeroOnRight = sizeCheck.second
    when {
        op == KtTokens.EQEQ -> emit(
            expr,
            "ReplaceSizeZeroCheckWithIsEmpty",
            "WEAK WARNING",
            "style",
            "'${sizeExpr.text.trim()} == 0' can be replaced with '.isEmpty()'",
        )
        op == KtTokens.EXCLEQ || (op == KtTokens.GT && zeroOnRight) || (op == KtTokens.LT && !zeroOnRight) -> emit(
            expr,
            "ReplaceSizeCheckWithIsNotEmpty",
            "WEAK WARNING",
            "style",
            "'${expr.text.trim()}' can be replaced with '.isNotEmpty()'",
        )
    }
}

private fun isSizeOrLengthExpr(expr: KtExpression): Boolean {
    val dot = expr as? KtDotQualifiedExpression ?: return false
    return when (val sel = dot.selectorExpression) {
        is KtNameReferenceExpression -> sel.getReferencedName() in setOf("size", "length")
        is KtCallExpression ->
            sel.calleeExpression?.text == "count" && sel.valueArguments.isEmpty() && sel.lambdaArguments.isEmpty()
        else -> false
    }
}

internal fun checkPrefixNegations(
    expr: KtPrefixExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.operationToken != KtTokens.EXCL) return
    val base = unwrapParens(expr.baseExpression) ?: return
    if (base is KtPrefixExpression && base.operationToken == KtTokens.EXCL) {
        emit(expr, "KotlinDoubleNegation", "WEAK WARNING", "style", "Redundant double negation '!!'")
        return
    }
    val dot = base as? KtDotQualifiedExpression ?: return
    val call = dot.selectorExpression as? KtCallExpression ?: return
    if (call.valueArguments.isNotEmpty() || call.lambdaArguments.isNotEmpty()) return
    when (call.calleeExpression?.text) {
        "isEmpty" -> emit(
            expr,
            "ReplaceNegatedIsEmptyWithIsNotEmpty",
            "WEAK WARNING",
            "style",
            "'!${dot.text}' can be replaced with '.isNotEmpty()'",
        )
        "isNotEmpty" -> emit(
            expr,
            "ReplaceNegatedIsEmptyWithIsNotEmpty",
            "WEAK WARNING",
            "style",
            "'!${dot.text}' can be replaced with '.isEmpty()'",
        )
    }
}

internal fun checkToStringInTemplate(
    entry: KtBlockStringTemplateEntry,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val dot = entry.expression as? KtDotQualifiedExpression ?: return
    val call = dot.selectorExpression as? KtCallExpression ?: return
    if (call.calleeExpression?.text == "toString" && call.valueArguments.isEmpty() && call.lambdaArguments.isEmpty()) {
        emit(
            call,
            "RemoveToStringInStringTemplate",
            "WEAK WARNING",
            "style",
            "Redundant '.toString()' call inside string template",
        )
    }
}

internal fun checkEmptyControlFlowBody(
    expr: KtExpression,
    body: KtExpression?,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val block = body as? KtBlockExpression ?: return
    if (block.statements.isNotEmpty()) return
    if (PsiTreeUtil.findChildOfType(block, PsiComment::class.java) != null) return
    emit(
        block,
        "ControlFlowWithEmptyBody",
        "WARNING",
        "warning",
        "Control flow statement '${expr.text.substringBefore('{').trim()}' has an empty body",
    )
}
