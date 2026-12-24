package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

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

