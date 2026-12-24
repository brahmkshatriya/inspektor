package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private val ARRAY_TYPES = setOf(
    "Array", "ByteArray", "ShortArray", "IntArray", "LongArray",
    "FloatArray", "DoubleArray", "BooleanArray", "CharArray",
    "UByteArray", "UShortArray", "UIntArray", "ULongArray",
)

private val SUSPEND_BUILDER_NAMES = setOf(
    "launch", "async", "withContext", "withTimeout", "withTimeoutOrNull",
    "coroutineScope", "supervisorScope", "runBlocking", "LaunchedEffect",
    "produce", "actor", "flow", "callbackFlow", "channelFlow",
)

private val CLEANUP_CALL_NAMES = setOf(
    "close", "closeNow", "cancel", "cancelAndJoin", "stop", "shutdown",
    "release", "dispose", "delete", "flush", "cleanup", "closeHostServices",
)

private val COMPOSE_DRAW_LAMBDAS = setOf(
    "drawBehind", "drawWithContent", "drawWithCache", "onDrawBehind",
    "onDrawWithContent", "Canvas", "graphicsLayer",
)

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


private val SET_FACTORY_NAMES = setOf("setOf", "mutableSetOf", "hashSetOf", "linkedSetOf")
private val MAP_FACTORY_NAMES = setOf("mapOf", "mutableMapOf", "hashMapOf", "linkedMapOf")

internal fun RuleChecker.checkArrayInDataClass(
    klass: KtClass,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (!klass.isData()) return
    val arrayParams = klass.primaryConstructorParameters.filter { p ->
        if (!p.hasValOrVar()) return@filter false
        val baseType = p.typeReference?.text?.substringBefore('<')?.replace("?", "")?.trim()
        baseType in ARRAY_TYPES
    }
    if (arrayParams.isEmpty()) return
    val decls = klass.declarations.filterIsInstance<KtNamedFunction>()
    val hasEquals = decls.any { it.name == "equals" && it.hasModifier(KtTokens.OVERRIDE_KEYWORD) }
    val hasHashCode = decls.any { it.name == "hashCode" && it.hasModifier(KtTokens.OVERRIDE_KEYWORD) }
    if (!hasEquals || !hasHashCode) {
        for (p in arrayParams) {
            emit(
                p.nameIdentifier ?: p,
                "ArrayInDataClass",
                "WARNING",
                "bug",
                "Property '${p.name}' has array type '${p.typeReference?.text}' in data class '${klass.name}' without overriding equals()/hashCode()",
            )
        }
    }
}

internal fun RuleChecker.checkStringReferentialEquality(
    expr: KtBinaryExpression,
    types: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val tok = expr.operationToken
    if (tok != KtTokens.EQEQEQ && tok != KtTokens.EXCLEQEQEQ) return
    val left = expr.left ?: return
    val right = expr.right ?: return
    fun isStringExpr(e: KtExpression): Boolean {
        if (e is KtStringTemplateExpression) return true
        if (e is KtNameReferenceExpression) {
            val t = types[e.getReferencedName()]?.replace("?", "")?.trim()
            return t == "String"
        }
        return false
    }
    if (isStringExpr(left) || isStringExpr(right)) {
        emit(expr, "StringReferentialEquality", "WARNING", "bug", "Strings compared using referential equality ('${expr.operationReference.text}'); use '==' / '!='")
    }
}

internal fun RuleChecker.checkEmptyRange(
    expr: KtBinaryExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val op = expr.operationReference.text
    if (op != ".." && op != "until" && op != "downTo") return
    val a = expr.left?.text?.replace("_", "")?.removeSuffix("L")?.toLongOrNull() ?: return
    val b = expr.right?.text?.replace("_", "")?.removeSuffix("L")?.toLongOrNull() ?: return
    val empty = when (op) {
        ".." -> a > b
        "until" -> a >= b
        "downTo" -> a < b
        else -> false
    }
    if (empty) emit(expr, "EmptyRange", "WARNING", "bug", "Range '${expr.text}' is always empty")
}

internal fun RuleChecker.checkSelfAssignment(
    expr: KtBinaryExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.operationToken != KtTokens.EQ) return
    val left = expr.left ?: return
    val right = expr.right ?: return
    if (left !is KtNameReferenceExpression && left !is KtDotQualifiedExpression) return
    if (left is KtDotQualifiedExpression && left.receiverExpression is KtThisExpression) return
    val lt = left.text.replace(Regex("\\s+"), "")
    val rt = right.text.replace(Regex("\\s+"), "")
    if (lt == rt) emit(expr, "SelfAssignment", "WARNING", "bug", "Variable '$lt' is assigned to itself")
}

internal fun RuleChecker.checkRecursivePropertyAccessor(
    prop: KtProperty,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val name = prop.name ?: return
    if (prop.receiverTypeReference != null) return
    val getter = prop.getter
    val getterBody = getter?.bodyExpression
    if (getter != null && getterBody != null && !prop.hasDelegate()) {
        getterBody.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (expression.getReferencedName() != name) return
                val parent = expression.parent
                if (parent is KtDotQualifiedExpression && parent.selectorExpression == expression) return
                if (parent is KtSafeQualifiedExpression && parent.selectorExpression == expression) return
                if (parent is KtCallExpression && parent.calleeExpression == expression) return
                if (parent is KtDotQualifiedExpression && parent.receiverExpression == expression) return
                emit(expression, "RecursivePropertyAccessor", "WARNING", "bug", "Recursive property accessor for '$name' (did you mean 'field'?)")
            }
        })
    }
}


internal fun RuleChecker.checkBigDecimalEquals(
    expr: KtBinaryExpression,
    types: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.operationToken != KtTokens.EQEQ && expr.operationToken != KtTokens.EXCLEQ) return
    val l = (expr.left as? KtNameReferenceExpression)?.getReferencedName()
    val r = (expr.right as? KtNameReferenceExpression)?.getReferencedName()
    val lt = l?.let { types[it] } ?: ""
    val rt = r?.let { types[it] } ?: ""
    if (lt.contains("BigDecimal") || rt.contains("BigDecimal")) {
        emit(expr, "KotlinBigDecimalEquals", "WARNING", "bug", "BigDecimal compared with '${expr.operationReference.text}' (ignores scale only via compareTo() == 0)")
    }
}

internal fun RuleChecker.checkCoroutineCalls(
    call: KtCallExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val name = call.calleeExpression?.text ?: return
    val parent = call.parent

    if (name == "withContext") {
        val argText = call.valueArguments.firstOrNull()?.getArgumentExpression()?.text ?: ""
        if (argText.contains("Job(") || argText.contains("SupervisorJob(")) {
            emit(call, "CoroutineContextWithJob", "WARNING", "bug", "Passing a Job/SupervisorJob directly to withContext() breaks structured concurrency")
        }
    }
    if (name == "runBlocking" && isInsideSuspend(call)) {
        emit(call, "RunBlockingInSuspendFunction", "WARNING", "bug", "Calling runBlocking inside a suspend function blocks the coroutine dispatcher thread")
    }
    if (name == "suspendCoroutine") {
        emit(call, "SuspendCoroutineLacksCancellationGuarantees", "WARNING", "bug", "Use suspendCancellableCoroutine instead of suspendCoroutine for proper cancellation support")
    }
    if ((name == "launch" || name == "async") && parent is KtDotQualifiedExpression) {
        if (parent.receiverExpression.text == "GlobalScope") {
            emit(parent, "GlobalScopeUsage", "WARNING", "bug", "Avoid GlobalScope.$name; bind coroutines to a structured CoroutineScope")
        }
    }
    if (name == "forEach") {
        val lambda = call.lambdaArguments.firstOrNull()?.getLambdaExpression()
            ?: call.valueArguments.firstOrNull()?.getArgumentExpression() as? KtLambdaExpression
        if ((lambda?.bodyExpression?.text ?: "").contains(".join()")) {
            emit(call, "ForEachJoinOnCollectionOfJob", "WARNING", "bug", "Consider replacing '.forEach { ...join() }' with '.joinAll()'")
        }
    }
    if (name == "map") {
        val lambda = call.lambdaArguments.firstOrNull()?.getLambdaExpression()
            ?: call.valueArguments.firstOrNull()?.getArgumentExpression() as? KtLambdaExpression
        if ((lambda?.bodyExpression?.text ?: "").contains(".await()")) {
            emit(call, "MapAwaitOnCollectionOfDeferred", "WARNING", "bug", "Consider replacing '.map { ...await() }' with '.awaitAll()'")
        }
    }
}

private fun RuleChecker.isInsideSuspend(el: PsiElement): Boolean {
    var cur: PsiElement? = el.parent
    while (cur != null) {
        if (cur is KtNamedFunction) {
            return cur.hasModifier(KtTokens.SUSPEND_KEYWORD)
        }
        if (cur is KtLambdaExpression) {
            val call = PsiTreeUtil.getParentOfType(cur, KtCallExpression::class.java)
            val cname = call?.calleeExpression?.text
            if (cname == "awaitClose" || cname == "onDispose" || cname == "DisposableEffect") return false
            if (cname != null && cname in SUSPEND_BUILDER_NAMES) return true
            // Non-inline / non-suspend callback lambdas (e.g. setCookie { ... }) cannot suspend
            if (cname != null && cname !in INLINE_TRANSPARENT_LAMBDAS &&
                cname !in index.suspendFunctions && cname !in index.classpath.suspendFunctions
            ) {
                return false
            }
        }
        cur = cur.parent
    }
    return false
}

private fun RuleChecker.isInsideNonCancellableOrFinally(el: PsiElement): Boolean {
    var cur: PsiElement? = el.parent
    while (cur != null) {
        if (cur is KtFinallySection) return true
        if (cur is KtCallExpression && cur.calleeExpression?.text == "withContext") {
            val arg = cur.valueArguments.firstOrNull()?.getArgumentExpression()?.text ?: ""
            if (arg.contains("NonCancellable")) return true
        }
        if (cur is KtNamedFunction) break
        cur = cur.parent
    }
    return false
}

internal fun RuleChecker.isAlwaysTerminating(stmt: KtExpression): Boolean {
    if (stmt is KtReturnExpression || stmt is KtThrowExpression ||
        stmt is KtBreakExpression || stmt is KtContinueExpression
    ) return true
    if (stmt is KtCallExpression) {
        val c = stmt.calleeExpression?.text
        if (c == "error" || c == "TODO") return true
    }
    return false
}

internal fun RuleChecker.checkBlockStatements(
    pf: ParsedFile,
    block: KtBlockExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val stmts = block.statements
    val parentFn = block.parent as? KtNamedFunction
    val isFnBlock = parentFn != null && parentFn.hasBlockBody()
    val isUnitBlock = isFnBlock || block.parent is KtForExpression || block.parent is KtWhileExpression

    val enclosingLambdaCall = (block.parent as? KtFunctionLiteral)?.let { lit ->
        val lambda = lit.parent as? KtLambdaExpression
        PsiTreeUtil.getParentOfType(lambda, KtCallExpression::class.java)?.calleeExpression?.text
    }
    val isGradlePluginsBlock = pf.isScript && enclosingLambdaCall == "plugins"
    val isComposeDrawBlock = enclosingLambdaCall != null && enclosingLambdaCall in COMPOSE_DRAW_LAMBDAS

    var terminated = false
    for ((i, stmt) in stmts.withIndex()) {
        val isLast = i == stmts.lastIndex

        // KotlinUnreachableCode
        if (terminated) {
            emit(stmt, "KotlinUnreachableCode", "WARNING", "bug", "Unreachable code")
            continue
        }
        if (isAlwaysTerminating(stmt)) {
            terminated = true
        }

        // UnusedUnaryOperator (non-last statement in block, OR last in Unit fn block — NOT lambda return)
        if (stmt is KtPrefixExpression &&
            (stmt.operationToken == KtTokens.PLUS || stmt.operationToken == KtTokens.MINUS) &&
            ((!isLast && block.parent !is KtFunctionLiteral) || (isLast && isFnBlock))
        ) {
            emit(stmt, "UnusedUnaryOperator", "WARNING", "bug", "Unary operator '${stmt.operationReference.text}' result is unused")
        }

        // UnusedExpression (pure literal/var/non-assign binary op dropped as statement)
        val skipStateRead = isComposeDrawBlock && stmt is KtNameReferenceExpression
        if (!isGradlePluginsBlock && !skipStateRead &&
            (!isLast || isFnBlock) && block.parent !is KtClassInitializer && isPureUnusedExpression(stmt)
        ) {
            emit(stmt, "UnusedExpression", "WARNING", "bug", "Expression '${stmt.text.take(40)}' is unused")
        }

        // DeferredResultUnused / UnusedFlow
        val call = when (stmt) {
            is KtCallExpression -> stmt
            is KtDotQualifiedExpression -> stmt.selectorExpression as? KtCallExpression
            else -> null
        }
        val cname = call?.calleeExpression?.text
        if (cname == "async" && (!isLast || isUnitBlock)) {
            emit(stmt, "DeferredResultUnused", "WARNING", "bug", "Result of 'async' is discarded; use 'launch' or call '.await()'")
        }
        if (cname in setOf("flow", "flowOf", "callbackFlow", "channelFlow") && (!isLast || isUnitBlock)) {
            emit(stmt, "UnusedFlow", "WARNING", "bug", "Flow constructed by '$cname' is never collected")
        }
        checkThrowableNotThrown(stmt, isLast, isUnitBlock, emit)

        // Local variable checks: UnnecessaryVariable, UnusedVariable, CanBeVal, FoldInitializerAndIfToElvis
        if (stmt is KtProperty && stmt.isLocal) {
            checkLocalProperty(stmt, stmts.subList(i + 1, stmts.size), emit)
            checkFoldInitializerAndIfToElvis(stmt, stmts.getOrNull(i + 1), emit)
        }

        // RedundantIf: `if (cond) return true/false` immediately followed by `return ...`
        if (stmt is KtIfExpression && stmt.`else` == null && i + 1 < stmts.size) {
            val thenExpr = stmt.then?.let { unwrapBlockSingle(it) }
            val nextStmt = stmts[i + 1]
            if ((thenExpr == "return true" || thenExpr == "return false") && nextStmt is KtReturnExpression) {
                val retVal = nextStmt.returnedExpression?.text?.trim()
                val sameConstReturn = (thenExpr == "return true" && retVal == "true") ||
                    (thenExpr == "return false" && retVal == "false")
                if (retVal != null && !sameConstReturn) {
                    emit(stmt, "RedundantIf", "WEAK WARNING", "style", "Redundant 'if' statement can be combined with the following return")
                }
            }
        }
    }
}

internal fun RuleChecker.checkLocalProperty(
    stmt: KtProperty,
    remaining: List<KtExpression>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val pName = stmt.name ?: return
    if (pName.startsWith("_")) return

    val next = remaining.firstOrNull()
    val emittedDirectReturn = !stmt.isVar && next is KtReturnExpression && next.returnedExpression?.text == pName
    if (emittedDirectReturn) {
        emit(stmt.nameIdentifier ?: stmt, "UnnecessaryVariable", "WEAK WARNING", "style", "Variable '$pName' can be returned directly")
    }

    val localUsage = scanLocalVarUsage(pName, remaining)
    val used = localUsage.first
    val mutated = localUsage.second
    if (!used && !stmt.hasDelegate()) {
        emit(stmt.nameIdentifier ?: stmt, "UnusedVariable", "WARNING", "unused", "Variable '$pName' is never used")
    }
    if (used && !emittedDirectReturn) {
        checkLocalExactCopy(stmt, pName, remaining, emit)
    }
    if (stmt.isVar && stmt.initializer != null && !mutated && used && !stmt.hasDelegate()) {
        emit(stmt.valOrVarKeyword, "CanBeVal", "WARNING", "style", "Variable '$pName' is never modified, so it can be declared using 'val'")
    }
}

private fun RuleChecker.scanLocalVarUsage(name: String, stmts: List<KtExpression>): Pair<Boolean, Boolean> {
    var used = false
    var mutated = false
    val visitor = object : KtTreeVisitorVoid() {
        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (expression.getReferencedName() != name) return
            val parent = expression.parent
            if (parent is KtDotQualifiedExpression && parent.selectorExpression == expression) return
            if (parent is KtSafeQualifiedExpression && parent.selectorExpression == expression) return
            if (parent is KtValueArgumentName) return
            used = true
            if (isMutatingUsage(expression, parent)) mutated = true
        }
    }
    for (s in stmts) s.accept(visitor)
    return used to mutated
}

private fun RuleChecker.isMutatingUsage(expression: KtSimpleNameExpression, parent: PsiElement?): Boolean {
    if (parent is KtBinaryExpression && parent.left == expression) {
        val tok = parent.operationToken
        return tok == KtTokens.EQ || tok == KtTokens.PLUSEQ || tok == KtTokens.MINUSEQ ||
            tok == KtTokens.MULTEQ || tok == KtTokens.DIVEQ || tok == KtTokens.PERCEQ
    }
    return parent is KtUnaryExpression &&
        (parent.operationToken == KtTokens.PLUSPLUS || parent.operationToken == KtTokens.MINUSMINUS)
}

private fun RuleChecker.isPureUnusedExpression(stmt: KtExpression): Boolean {
    return when (stmt) {
        is KtConstantExpression -> true
        is KtStringTemplateExpression -> true
        is KtNameReferenceExpression -> true
        is KtBinaryExpression -> stmt.operationToken in setOf(
            KtTokens.PLUS, KtTokens.MINUS, KtTokens.MUL, KtTokens.DIV, KtTokens.PERC,
            KtTokens.EQEQ, KtTokens.EXCLEQ, KtTokens.EQEQEQ, KtTokens.EXCLEQEQEQ,
            KtTokens.LT, KtTokens.GT, KtTokens.LTEQ, KtTokens.GTEQ, KtTokens.ANDAND, KtTokens.OROR,
        )
        else -> false
    }
}

internal fun RuleChecker.checkDeadBranch(
    expr: KtIfExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val cond = expr.condition?.text?.trim() ?: return
    if (cond == "false") {
        expr.then?.let { emit(it, "KotlinUnreachableCode", "WARNING", "bug", "Unreachable code in 'if (false)' branch") }
    } else if (cond == "true") {
        expr.`else`?.let { emit(it, "KotlinUnreachableCode", "WARNING", "bug", "Unreachable code in 'else' branch of 'if (true)'") }
    }
}

internal fun RuleChecker.checkSwallowedCancellation(
    catchClause: KtCatchClause,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (!isInsideSuspend(catchClause)) return
    if (isInsideNonCancellableOrFinally(catchClause)) return
    val paramType = catchClause.catchParameter?.typeReference?.text?.trim() ?: return
    if (paramType != "Exception" && paramType != "Throwable" &&
        !paramType.endsWith(".Exception") && !paramType.endsWith(".Throwable")
    ) return
    val tryExpr = catchClause.parent as? KtTryExpression ?: return

    // Skip if an earlier sibling catch clause on the same try already catches CancellationException
    for (sibling in tryExpr.catchClauses) {
        if (sibling === catchClause) break
        val sibType = sibling.catchParameter?.typeReference?.text?.trim() ?: ""
        if (sibType == "CancellationException" || sibType.endsWith(".CancellationException")) {
            return
        }
    }

    val cpSuspend = index.classpath.suspendFunctions
    var tryHasSuspendCall = false
    var tryHasNonCleanupCall = false
    tryExpr.tryBlock.accept(object : KtTreeVisitorVoid() {
        override fun visitCallExpression(expression: KtCallExpression) {
            val c = expression.calleeExpression?.text ?: return
            if (c in index.suspendFunctions || c in cpSuspend) {
                tryHasSuspendCall = true
                if (c !in CLEANUP_CALL_NAMES) tryHasNonCleanupCall = true
            }
            super.visitCallExpression(expression)
        }
    })
    if (!tryHasSuspendCall || !tryHasNonCleanupCall) return
    val body = catchClause.catchBody ?: return
    val bodyText = body.text
    if (bodyText.contains("CancellationException") ||
        bodyText.contains("ensureActive") ||
        bodyText.contains("currentCoroutineContext")
    ) return
    val pName = catchClause.catchParameter?.name ?: "e"
    if (Regex("""\bthrow\s+$pName\b""").containsMatchIn(bodyText)) return
    emit(
        catchClause.catchParameter ?: catchClause,
        "SwallowedCancellationException",
        "WARNING",
        "bug",
        "Catching '$paramType' inside a suspend function without rethrowing CancellationException can break cancellation",
    )
}

internal fun RuleChecker.checkRedundantSuspend(
    fn: KtNamedFunction,
    fileTypes: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (!fn.hasModifier(KtTokens.SUSPEND_KEYWORD)) return
    if (!fn.hasModifier(KtTokens.PRIVATE_KEYWORD) && !fn.hasModifier(KtTokens.INTERNAL_KEYWORD)) return
    if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
        fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
        fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
        fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
        fn.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
        isInsideInterface(fn)
    ) return
    val body = fn.bodyExpression ?: return
    if (fn.valueParameters.any { it.typeReference?.text?.contains("suspend") == true }) return
    if (fn.receiverTypeReference?.text?.contains("suspend") == true) return
    val cpSuspend = index.classpath.suspendFunctions
    var hasSuspendCall = false
    body.accept(object : KtTreeVisitorVoid() {
        override fun visitCallExpression(expression: KtCallExpression) {
            val parentDot = expression.parent as? KtDotQualifiedExpression
            if (parentDot != null && parentDot.selectorExpression === expression &&
                isLikelyNonSuspendCloseCall(parentDot, fileTypes, index)
            ) {
                super.visitCallExpression(expression)
                return
            }
            val c = expression.calleeExpression?.text ?: return
            if (c in index.suspendFunctions || c in cpSuspend || isSuspendTypedCallable(expression, c, fileTypes)) {
                hasSuspendCall = true
            }
            super.visitCallExpression(expression)
        }

        override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
            if (isLikelyNonSuspendCloseCall(expression, fileTypes, index)) {
                super.visitDotQualifiedExpression(expression)
                return
            }
            val sel = (expression.selectorExpression as? KtCallExpression)?.calleeExpression?.text
            if (sel != null && (sel in index.suspendFunctions || sel in cpSuspend)) hasSuspendCall = true
            super.visitDotQualifiedExpression(expression)
        }

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            val n = expression.getReferencedName()
            if (n == "invoke") hasSuspendCall = true
            super.visitSimpleNameExpression(expression)
        }
    })
    if (!hasSuspendCall) {
        val mod = fn.modifierList?.getModifier(KtTokens.SUSPEND_KEYWORD) ?: fn
        emit(mod, "RedundantSuspendModifier", "WARNING", "style", "Function '${fn.name}' may have a redundant 'suspend' modifier")
    }
}

private fun RuleChecker.isSuspendTypedCallable(
    call: KtCallExpression,
    calleeName: String,
    fileTypes: Map<String, String>,
): Boolean {
    val varType = resolveVarType(call, calleeName, fileTypes, index)
    if (varType != null && varType.contains("suspend")) return true
    // Also check `for (listener in listeners) listener(...)` where `listeners` is a collection of suspend lambdas
    val enclosingFor = PsiTreeUtil.getParentOfType(call, KtForExpression::class.java)
    if (enclosingFor != null && enclosingFor.loopParameter?.name == calleeName) {
        val rangeName = (enclosingFor.loopRange as? KtNameReferenceExpression)?.getReferencedName()
        if (rangeName != null) {
            val rangeType = resolveVarType(enclosingFor, rangeName, fileTypes, index)
            if (rangeType != null && rangeType.contains("suspend")) return true
        }
    }
    return false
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
