package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private val UPPER_SNAKE_RE = Regex("""^_?[A-Z][A-Z0-9_]*$""")

private val REDUNDANT_TYPE_ARG_CALLS = setOf(
    "compareBy", "compareByDescending", "listOf", "mutableListOf",
    "setOf", "mutableSetOf", "mapOf", "mutableMapOf", "arrayOf", "Pair", "Triple",
)

private val EMPTY_FACTORY_CALLS = setOf("emptyList", "emptySet", "emptyMap", "emptySequence", "emptyArray")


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


private val SIMPLIFIABLE_FILTER_FOLLOWERS = setOf(
    "first", "firstOrNull", "last", "lastOrNull",
    "single", "singleOrNull", "any", "none", "count",
)

private val SIMPLIFIABLE_SORTED_BY_FOLLOWERS = setOf("first", "firstOrNull")


private data class ComparisonRange(
    val lesser: KtExpression,
    val greater: KtExpression,
    val strict: Boolean,
) {
    fun inverted(): ComparisonRange = ComparisonRange(greater, lesser, !strict)
}


internal fun RuleChecker.checkDestructuring(
    dd: KtDestructuringDeclaration,
    types: Map<String, String>,
    mapVars: Set<String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    // Ignore already using square brackets (Kotlin 2.5 syntax `[a, b]`)
    val txt = dd.text.trimStart()
    if (txt.startsWith("[") || dd.text.contains("val [") || dd.text.contains("var [")) return
    val entries = dd.entries.mapNotNull { it.name }
    if (entries.size < 2) return

    // Detect Map / .entries / .groupBy destructuring -> CustomComponentDestructuringMigration
    val init = dd.initializer
    val parentFor = dd.parent?.parent as? KtForExpression
    val parentLambda = dd.parent?.parent?.parent as? KtLambdaExpression
    val sourceText = when {
        init != null -> init.text
        parentFor != null -> parentFor.loopRange?.text ?: ""
        parentLambda != null -> {
            val outerDot = PsiTreeUtil.getParentOfType(parentLambda, KtDotQualifiedExpression::class.java)
            outerDot?.receiverExpression?.text ?: ""
        }
        else -> ""
    }
    val isMapSource = sourceText.contains(".entries") ||
        sourceText.contains(".groupBy") ||
        sourceText.contains("Map") ||
        sourceText.trim() in mapVars ||
        (sourceText.trim().substringBefore('.') in mapVars && !sourceText.contains(".values") && !sourceText.contains(".keys"))
    if (isMapSource) {
        if (entries != listOf("key", "value")) {
            emit(
                dd,
                "CustomComponentDestructuringMigration",
                "WEAK WARNING",
                "style",
                "Position-based destructuring of Map/Entry (${entries.joinToString(", ")}) should use square brackets '[${entries.joinToString(", ")}]'",
            )
        }
        return
    }

    if (entries.all { it == "_" }) return
    val typeName = resolveDestructuringTypeName(init, types, index)
    val params = typeName?.let { index.dataClassParams[it] ?: BUILTIN_POSITIONAL_PARAMS[it] }
    if (params != null && params.size >= entries.size) {
        val prefix = params.take(entries.size)
        val hasMismatch = entries.withIndex().any { (idx, entryName) ->
            entryName != "_" && entryName != prefix[idx]
        }
        if (hasMismatch) {
            emit(
                dd,
                "DestructingShortFormNameMismatch",
                "WARNING",
                "bug",
                "Position-based destructuring (${entries.joinToString(", ")}) does not match '$typeName' properties (${prefix.joinToString(", ")})",
            )
        }
    } else if ((parentFor != null || dd.parent is KtParameter) && entries !in STANDARD_MATCHING_DESTRUCTURING_TUPLES) {
        // Position-based destructuring on non-Map pairs/tuples in loops/lambdas
        emit(
            dd,
            "DestructingShortFormNameMismatch",
            "WEAK WARNING",
            "style",
            "Position-based destructuring (${entries.joinToString(", ")}) should use square brackets or matching names",
        )
    }
}

internal fun RuleChecker.checkForDestructuring(
    forExpr: KtForExpression,
    mapVars: Set<String>,
    types: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val loopParam = forExpr.loopParameter ?: return
    if (loopParam.destructuringDeclaration != null) return
    val pName = loopParam.name ?: return
    val body = forExpr.body ?: return

    val propsAccessed = HashSet<String>()
    var usedStandalone = false
    body.accept(object : KtTreeVisitorVoid() {
        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (expression.getReferencedName() != pName) return
            val parent = expression.parent
            if (parent is KtDotQualifiedExpression && parent.receiverExpression == expression) {
                val sel = parent.selectorExpression
                val propName = when (sel) {
                    is KtNameReferenceExpression -> sel.getReferencedName()
                    else -> null
                }
                if (propName != null) {
                    propsAccessed.add(propName)
                } else {
                    usedStandalone = true
                }
            } else {
                usedStandalone = true
            }
        }
    })
    if (usedStandalone || propsAccessed.isEmpty()) return
    if (propsAccessed.size == 1) {
        val elemDataClass = resolveForLoopElementDataClass(forExpr.loopRange, types, index) ?: return
        val dcParams = index.dataClassParams[elemDataClass] ?: return
        val accessed = propsAccessed.first()
        if (accessed in dcParams && (dcParams.size <= 10 || dcParams.indexOf(accessed) < 5)) {
            emit(
                loopParam,
                "DestructuringDeclaration",
                "WEAK WARNING",
                "style",
                "Loop variable '$pName' only accesses '$accessed' on data class '$elemDataClass'; consider using destructuring declaration",
            )
        }
        return
    }
    val isPair = propsAccessed == setOf("first", "second")
    val isEntry = propsAccessed == setOf("key", "value")
    val rangeName = forExpr.loopRange?.text?.trim() ?: ""
    val isKnownData = rangeName in mapVars ||
        resolveForLoopElementDataClass(forExpr.loopRange, types, index) != null ||
        types[rangeName]?.let { t ->
            val elem = t.substringAfter('<').substringBefore('>').trim()
            elem in index.dataClassParams
        } == true || index.dataClassParams.values.any { params ->
            propsAccessed.all { it in params }
        }
    if (isPair || isEntry || isKnownData) {
        emit(
            loopParam,
            "DestructuringDeclaration",
            "WEAK WARNING",
            "style",
            "Loop variable '$pName' accesses properties (${propsAccessed.sorted().joinToString(", ")}); consider using destructuring declaration",
        )
    }
}


internal fun RuleChecker.checkNullableHashCodeElvis(
    expr: KtBinaryExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.operationToken != KtTokens.ELVIS) return
    if (expr.right?.text?.trim() != "0") return
    var left = expr.left ?: return
    while (left is KtParenthesizedExpression) {
        left = left.expression ?: return
    }
    val safe = left as? KtSafeQualifiedExpression ?: return
    val call = safe.selectorExpression as? KtCallExpression ?: return
    if (call.calleeExpression?.text != "hashCode" || call.valueArguments.isNotEmpty()) return
    val recv = safe.receiverExpression
    if (recv is KtSafeQualifiedExpression) return
    emit(
        expr,
        "NullableHashCode",
        "WEAK WARNING",
        "style",
        "Nullable value 'hashCode()' can be simplified to '${recv.text}.hashCode()'",
    )
}

internal fun RuleChecker.checkAndroidUseKtx(
    expr: KtDotQualifiedExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val recv = expr.receiverExpression.text.trim()
    val sel = expr.selectorExpression as? KtCallExpression ?: return
    val callName = sel.calleeExpression?.text ?: return
    when {
        recv == "Uri" && callName == "parse" ->
            emit(expr, "AndroidLintUseKtx", "WARNING", "bug", "Use the KTX extension function 'String.toUri()' instead of 'Uri.parse(...)'")
        recv == "Color" && callName == "parseColor" ->
            emit(expr, "AndroidLintUseKtx", "WARNING", "bug", "Use the KTX extension function 'String.toColorInt()' instead of 'Color.parseColor(...)'")
        recv == "Html" && callName == "fromHtml" ->
            emit(expr, "AndroidLintUseKtx", "WARNING", "bug", "Use the KTX extension function 'String.parseAsHtml()' instead of 'Html.fromHtml(...)'")
        callName == "apply" && expr.text.contains(".edit()") ->
            emit(expr, "AndroidLintUseKtx", "WARNING", "bug", "Use the KTX extension function 'SharedPreferences.edit { ... }' instead")
    }
}

private fun RuleChecker.isPlatformTypeExpression(expr: KtExpression?, types: Map<String, String>): Boolean {
    var cur = expr ?: return false
    while (cur is KtParenthesizedExpression) {
        cur = cur.expression ?: return false
    }
    val dot = cur as? KtDotQualifiedExpression ?: return false
    val memberName = when (val sel = dot.selectorExpression) {
        is KtCallExpression -> sel.calleeExpression?.text
        is KtNameReferenceExpression -> sel.getReferencedName()
        else -> null
    } ?: return false
    val platformMembers = index.classpath.javaPlatformMembers
    if (platformMembers.isEmpty()) return false

    val recv = dot.receiverExpression
    val recvText = recv.text.trim()
    val lastSeg = recvText.substringAfterLast('.')
    if (lastSeg.isNotEmpty() && lastSeg[0].isUpperCase()) {
        if ("$lastSeg.$memberName" in platformMembers) return true
        val parts = recvText.split('.')
        if (parts.size >= 2) {
            val twoSeg = "${parts[parts.size - 2]}.${parts[parts.size - 1]}"
            if ("$twoSeg.$memberName" in platformMembers) return true
        }
    } else if (recv is KtNameReferenceExpression) {
        val varType = types[recv.getReferencedName()]?.substringBefore('<')?.replace("?", "")?.trim()
        if (!varType.isNullOrEmpty() && "$varType.$memberName" in platformMembers) return true
    }
    return false
}

internal fun RuleChecker.checkHasPlatformTypeProp(
    prop: KtProperty,
    types: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (prop.isLocal || prop.typeReference != null) return
    if (prop.hasModifier(KtTokens.PRIVATE_KEYWORD)) return
    if (prop.hasModifier(KtTokens.CONST_KEYWORD) || prop.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return
    if (isPlatformTypeExpression(prop.initializer, types)) {
        emit(
            prop.nameIdentifier ?: prop,
            "HasPlatformType",
            "WEAK WARNING",
            "style",
            "Declaration '${prop.name}' has type inferred from a platform call; specify type explicitly",
        )
    }
}

internal fun RuleChecker.checkHasPlatformType(
    fn: KtNamedFunction,
    types: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (fn.hasBlockBody() || fn.typeReference != null) return
    if (fn.hasModifier(KtTokens.PRIVATE_KEYWORD) || fn.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return
    if (isPlatformTypeExpression(fn.bodyExpression, types)) {
        emit(
            fn.nameIdentifier ?: fn,
            "HasPlatformType",
            "WEAK WARNING",
            "style",
            "Function '${fn.name}' has return type inferred from a platform call; specify type explicitly",
        )
    }
}

internal fun RuleChecker.checkRemoveExplicitTypeArgsProp(
    prop: KtProperty,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (prop.typeReference == null) return
    val call = prop.initializer as? KtCallExpression ?: return
    if (call.typeArgumentList == null) return
    val cname = call.calleeExpression?.text ?: return
    if (cname in EMPTY_FACTORY_CALLS) {
        emit(
            call.typeArgumentList ?: call,
            "RemoveExplicitTypeArguments",
            "WEAK WARNING",
            "style",
            "Explicit type arguments on '$cname' can be inferred from property type",
        )
    }
}

internal fun RuleChecker.checkRemoveExplicitTypeArgsCall(
    call: KtCallExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val typeArgs = call.typeArgumentList ?: return
    val cname = call.calleeExpression?.text ?: return
    val hasArgs = call.valueArguments.isNotEmpty() || call.lambdaArguments.isNotEmpty()
    if ((cname in REDUNDANT_TYPE_ARG_CALLS && hasArgs) || isConcreteCompositionLocalTypeArg(call)) {
        emit(
            typeArgs,
            "RemoveExplicitTypeArguments",
            "WEAK WARNING",
            "style",
            "Explicit type arguments '${typeArgs.text}' on '$cname' can be inferred",
        )
    }
}


internal fun RuleChecker.checkConvertLongToDuration(
    call: KtCallExpression,
    fileTypes: Map<String, String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val name = call.calleeExpression?.text ?: return
    if (name != "delay" && name != "withTimeout" && name != "withTimeoutOrNull") return
    val arg = call.valueArguments.firstOrNull()?.getArgumentExpression() ?: return
    if (isLongArgumentForDuration(arg, fileTypes, index)) {
        emit(call, "ConvertLongToDuration", "WEAK WARNING", "style", "Legacy Long overload '$name(${arg.text})' can be converted to Duration")
    }
}

internal fun RuleChecker.checkReplacePutWithAssignment(
    expr: KtDotQualifiedExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val call = expr.selectorExpression as? KtCallExpression ?: return
    if (call.calleeExpression?.text == "put" && call.valueArguments.size == 2) {
        val recv = expr.receiverExpression.text.lowercase()
        if (recv.contains("bundle") || recv.contains("intent") || recv.contains("values") ||
            recv.contains("editor") || recv.contains("prefs") || recv.contains("json") ||
            recv.contains("header") || recv.contains("builder") || recv.contains("cache")
        ) return
        emit(call.calleeExpression ?: call, "ReplacePutWithAssignment", "WEAK WARNING", "style", "Call to 'put(k, v)' can often be replaced with indexed assignment 'map[k] = v'")
    }
}

internal fun RuleChecker.checkConstPropertyName(
    prop: KtProperty,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (!prop.hasModifier(KtTokens.CONST_KEYWORD)) return
    val name = prop.name ?: return
    if (!UPPER_SNAKE_RE.matches(name)) {
        emit(prop.nameIdentifier ?: prop, "ConstPropertyName", "WEAK WARNING", "style", "const val '$name' should use UPPER_SNAKE_CASE")
    }
}

internal fun RuleChecker.checkRedundantIf(
    expr: KtIfExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val thenText = expr.then?.let { unwrapBlockSingle(it) } ?: return
    val elseText = expr.`else`?.let { unwrapBlockSingle(it) } ?: return
    val thenBool = thenText == "true" || thenText == "false"
    val elseBool = elseText == "true" || elseText == "false"
    if (thenBool && elseBool) {
        emit(expr, "RedundantIf", "WEAK WARNING", "style", "Redundant 'if' statement returning boolean literals")
    } else if (thenBool || elseBool) {
        // `if (cond) expr else false/true` or `if (cond) true/false else expr`
        val other = if (thenBool) elseText else thenText
        if (!other.startsWith("return ") && !other.startsWith("throw ") && !other.contains('\n')) {
            emit(expr, "RedundantIf", "WEAK WARNING", "style", "Redundant 'if' expression can be simplified with boolean operator")
        }
    }
}

internal fun RuleChecker.checkIfThenToElvis(
    expr: KtIfExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val cond = expr.condition as? KtBinaryExpression ?: return
    val thenText = expr.then?.let { unwrapBlockSingle(it) } ?: return
    val elseText = expr.`else`?.let { unwrapBlockSingle(it) } ?: return
    val l = cond.left?.text?.trim() ?: return
    val r = cond.right?.text?.trim() ?: return
    if (r != "null") return
    val op = cond.operationToken
    val target = when (op) {
        KtTokens.EXCLEQ -> thenText
        KtTokens.EQEQ -> elseText
        else -> return
    }
    val matchesElvis = target == l || target.startsWith("$l.") || target.startsWith("$l?.")
    if (matchesElvis) {
        emit(expr, "IfThenToElvis", "WEAK WARNING", "style", "if-expression can be simplified using Elvis operator '?:'")
    }
}

internal fun RuleChecker.checkReplaceIsEmptyWithIfEmpty(
    expr: KtIfExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val cond = expr.condition as? KtDotQualifiedExpression ?: return
    val sel = (cond.selectorExpression as? KtCallExpression)?.calleeExpression?.text ?: return
    val recv = cond.receiverExpression.text.trim()
    val thenText = expr.then?.let { unwrapBlockSingle(it) } ?: return
    val elseText = expr.`else`?.let { unwrapBlockSingle(it) } ?: return
    if ((sel == "isEmpty" && elseText == recv) || (sel == "isNotEmpty" && thenText == recv)) {
        emit(expr, "ReplaceIsEmptyWithIfEmpty", "WEAK WARNING", "style", "Can be replaced with '.ifEmpty { ... }'")
    }
}

private fun RuleChecker.extractWhenSubjectCandidate(e: KtExpression?): String? {
    return when (e) {
        is KtBinaryExpression -> when (e.operationToken) {
            KtTokens.EQEQ, KtTokens.IN_KEYWORD, KtTokens.NOT_IN -> e.left?.text?.trim()
            KtTokens.ANDAND -> extractWhenSubjectCandidate(e.left)
            else -> null
        }
        is KtIsExpression -> e.leftHandSide.text.trim()
        else -> null
    }
}

internal fun RuleChecker.checkIntroduceWhenSubject(
    expr: KtWhenExpression,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (expr.subjectExpression != null) return
    val entries = expr.entries.filter { !it.isElse }
    if (entries.size < 2) return
    val subjects = entries.map { entry ->
        val cond = entry.conditions.singleOrNull() as? KtWhenConditionWithExpression ?: return
        extractWhenSubjectCandidate(cond.expression) ?: return
    }
    if (subjects.distinct().size == 1 && subjects.first().isNotEmpty()) {
        emit(expr, "IntroduceWhenSubject", "WEAK WARNING", "style", "Introduce '${subjects.first()}' as subject of 'when'")
    }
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

internal fun unwrapParens(expr: KtExpression?): KtExpression? {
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

