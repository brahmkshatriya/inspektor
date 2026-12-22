package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.kdoc.psi.impl.KDocLink
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

private val NON_RECEIVER_LAMBDA_CALLS = setOf(
    "let", "also", "use", "takeIf", "takeUnless", "getOrElse", "getOrPut",
    "onSuccess", "onFailure", "ifEmpty", "ifBlank", "repeat", "synchronized",
    "withLock", "withPermit", "runCatching", "runCatchingNonCancellation",
    "map", "mapNotNull", "mapIndexed", "mapIndexedNotNull", "mapTo", "mapNotNullTo",
    "flatMap", "flatMapTo", "filter", "filterNot", "filterIndexed", "filterNotNull", "filterTo",
    "forEach", "forEachIndexed", "any", "all", "none", "count",
    "first", "firstOrNull", "last", "lastOrNull", "find", "findLast", "single", "singleOrNull",
    "sortedBy", "sortedByDescending", "sortedWith", "distinctBy", "groupBy", "associateBy",
    "associate", "associateWith", "partition", "fold", "reduce", "sumOf", "maxByOrNull", "minByOrNull",
    "remember", "rememberUpdatedState", "derivedStateOf", "DisposableEffect", "SideEffect",
    "clickable", "combinedClickable", "onClick", "onCheckedChange", "onValueChange",
    "onDismissRequest", "onGloballyPositioned", "onSizeChanged", "onPlaced",
)

private val COROUTINE_SCOPE_LAMBDA_CALLS = setOf(
    "launch", "async", "withContext", "withTimeout", "withTimeoutOrNull",
    "coroutineScope", "supervisorScope", "runBlocking", "LaunchedEffect",
)

private val UNKNOWN_RECEIVER_TYPE_NAMES = setOf("Any", "Unit", "Nothing", "Object")

private val FUNCTION_TYPE_SUFFIXES = listOf("Callback", "Handler", "Listener", "Action", "Factory", "Provider")

private val ENTRY_ANN_NAMES_FOR_CTOR = setOf(
    "Serializable", "Keep", "JsExport", "WasmExport", "Parcelize", "Entity", "Inject",
)

data class FunctionSig(
    val minArity: Int,
    val maxArity: Int,
    val paramSimpleTypes: List<String?>,
    val startOffset: Int,
    val endOffset: Int,
    val relPath: String,
)

data class CallSite(
    val name: String,
    val relPath: String,
    val module: String,
    val isScript: Boolean,
    val offset: Int,
    val argCount: Int,
    val argSimpleTypes: List<String?>,
    val isQualified: Boolean,
    val receiverSimpleType: String?,
    val enclosingClasses: Set<String>,
    val enclosingReceiverTypes: Set<String>,
    val hasUnknownReceiverScope: Boolean,
    val isLocalShadowed: Boolean,
)

data class PropReadSite(
    val name: String,
    val relPath: String,
    val module: String,
    val isScript: Boolean,
    val offset: Int,
    val isQualified: Boolean,
    val receiverSimpleType: String?,
    val enclosingClasses: Set<String>,
    val enclosingReceiverTypes: Set<String>,
    val hasUnknownReceiverScope: Boolean,
    val isLocalShadowed: Boolean,
)

data class KDocRef(
    val ownerHint: String?,
    val memberName: String,
    val module: String,
)

class SymbolUsageIndex {
    val callsByName = HashMap<String, ArrayList<CallSite>>()
    val propReadsByName = HashMap<String, ArrayList<PropReadSite>>()
    val kdocRefsByName = HashMap<String, ArrayList<KDocRef>>()

    fun addCall(site: CallSite) {
        callsByName.getOrPut(site.name) { ArrayList() }.add(site)
    }

    fun addPropRead(site: PropReadSite) {
        propReadsByName.getOrPut(site.name) { ArrayList() }.add(site)
    }

    fun addKDocRef(ref: KDocRef) {
        kdocRefsByName.getOrPut(ref.memberName) { ArrayList() }.add(ref)
    }
}

internal fun buildFunctionSig(fn: KtNamedFunction, relPath: String = ""): FunctionSig {
    val params = fn.valueParameters
    val hasVararg = params.any { it.isVarArg }
    val minArity = params.count { !it.hasDefaultValue() && !it.isVarArg }
    val maxArity = if (hasVararg) Int.MAX_VALUE else params.size
    val paramTypes = params.map { p ->
        val raw = p.typeReference?.text?.trim() ?: return@map null
        normalizeKnownTypeName(raw)
    }
    return FunctionSig(
        minArity = minArity,
        maxArity = maxArity,
        paramSimpleTypes = paramTypes,
        startOffset = fn.textRange.startOffset,
        endOffset = fn.textRange.endOffset,
        relPath = relPath,
    )
}

private val STDLIB_DIRECT_SUPERTYPES: Map<String, Set<String>> = mapOf(
    "MutableList" to setOf("List", "MutableCollection"),
    "ArrayList" to setOf("MutableList", "List", "MutableCollection"),
    "ArrayDeque" to setOf("MutableList", "List", "MutableCollection"),
    "List" to setOf("Collection"),
    "MutableSet" to setOf("Set", "MutableCollection"),
    "HashSet" to setOf("MutableSet", "Set", "MutableCollection"),
    "LinkedHashSet" to setOf("MutableSet", "Set", "MutableCollection"),
    "Set" to setOf("Collection"),
    "MutableCollection" to setOf("Collection", "MutableIterable"),
    "Collection" to setOf("Iterable"),
    "MutableIterable" to setOf("Iterable"),
    "MutableMap" to setOf("Map"),
    "HashMap" to setOf("MutableMap", "Map"),
    "LinkedHashMap" to setOf("MutableMap", "Map"),
    "String" to setOf("CharSequence"),
    "StringBuilder" to setOf("CharSequence"),
)

internal fun finalizeHierarchyAndOverloads(index: RepoIndex) {
    for ((sub, sups) in STDLIB_DIRECT_SUPERTYPES) {
        index.classSupertypes.getOrPut(sub) { HashSet() }.addAll(sups)
    }
    for (sub in index.classSupertypes.keys) {
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        index.classSupertypes[sub]?.let { queue.addAll(it) }
        while (queue.isNotEmpty()) {
            val sup = queue.removeFirst()
            if (!visited.add(sup)) continue
            index.classSubtypes.getOrPut(sup) { HashSet() }.add(sub)
            index.classSupertypes[sup]?.let { queue.addAll(it) }
        }
    }
    val snapshot = index.overriddenMembers.toList()
    for (entry in snapshot) {
        val dot = entry.indexOf('.')
        if (dot <= 0) continue
        val cls = entry.substring(0, dot)
        val member = entry.substring(dot + 1)
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        index.classSupertypes[cls]?.let { queue.addAll(it) }
        while (queue.isNotEmpty()) {
            val sup = queue.removeFirst()
            if (!visited.add(sup)) continue
            index.overriddenMembers.add("$sup.$member")
            index.classSupertypes[sup]?.let { queue.addAll(it) }
        }
    }
}

internal fun collectFileUsages(pf: ParsedFile, index: RepoIndex) {
    val ktFile = pf.ktFile
    val fileTypes = buildFileTopLevelTypes(ktFile)
    val importedMemberOwners = HashMap<String, String>()
    val starImportedOwners = HashSet<String>()
    collectImportedObjectOwners(ktFile, importedMemberOwners, starImportedOwners)

    ktFile.accept(object : KtTreeVisitorVoid() {
        override fun visitImportDirective(importDirective: KtImportDirective) = Unit
        override fun visitPackageDirective(directive: KtPackageDirective) = Unit

        override fun visitCallExpression(expression: KtCallExpression) {
            recordCallSite(pf, expression, fileTypes, importedMemberOwners, starImportedOwners, index)
            super.visitCallExpression(expression)
        }

        override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
            recordCallableRefSite(pf, expression, fileTypes, importedMemberOwners, starImportedOwners, index)
            super.visitCallableReferenceExpression(expression)
        }

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            recordSimpleNameRead(pf, expression, fileTypes, importedMemberOwners, starImportedOwners, index)
            super.visitSimpleNameExpression(expression)
        }

        override fun visitElement(element: PsiElement) {
            if (element is KDocLink) {
                recordKDocLinkRef(pf, element, index)
            }
            super.visitElement(element)
        }
    })
}

private fun buildFileTopLevelTypes(ktFile: KtFile): Map<String, String> {
    val fileTypes = HashMap<String, String>()
    for (decl in ktFile.declarations) {
        val prop = decl as? KtProperty ?: continue
        val n = prop.name ?: continue
        val t = prop.typeReference?.text?.trim() ?: inferSimpleInitializerType(prop.initializer) ?: continue
        fileTypes[n] = t
    }
    return fileTypes
}

private fun collectImportedObjectOwners(
    ktFile: KtFile,
    memberOwners: MutableMap<String, String>,
    starOwners: MutableSet<String>,
) {
    for (imp in ktFile.importDirectives) {
        val fqn = imp.importedFqName?.asString() ?: continue
        val segs = fqn.split('.')
        if (imp.isAllUnder) {
            val last = segs.lastOrNull() ?: continue
            if (last.firstOrNull()?.isUpperCase() == true) starOwners.add(last)
            continue
        }
        if (segs.size < 2) continue
        val owner = segs[segs.size - 2]
        val member = imp.aliasName ?: segs.last()
        if (owner.firstOrNull()?.isUpperCase() == true) {
            memberOwners[member] = owner
        }
    }
}

private fun recordCallSite(
    pf: ParsedFile,
    call: KtCallExpression,
    fileTypes: Map<String, String>,
    importedMemberOwners: Map<String, String>,
    starImportedOwners: Set<String>,
    index: RepoIndex,
) {
    val callee = call.calleeExpression as? KtNameReferenceExpression ?: return
    val name = callee.getReferencedName()
    val qualParent = call.parent as? KtQualifiedExpression
    val isQualified = qualParent != null && qualParent.selectorExpression === call
    val recvType = if (isQualified) {
        resolveReceiverSimpleType(qualParent.receiverExpression, fileTypes, index)
    } else {
        importedMemberOwners[name]
    }
    val effectiveQualified = isQualified || importedMemberOwners.containsKey(name)
    val args = call.valueArguments
    val hasSpread = args.any { it.isSpread }
    val argCount = if (hasSpread) -1 else args.size
    val argTypes = if (hasSpread) {
        emptyList()
    } else {
        args.map { va ->
            if (va.isNamed()) null else resolveExprSimpleType(va.getArgumentExpression(), fileTypes, index)
        }
    }
    val scope = if (effectiveQualified) {
        EmptyScopeContext
    } else {
        collectUnqualifiedScopeContext(call, name, fileTypes, starImportedOwners, index)
    }
    index.usageIndex.addCall(
        CallSite(
            name = name,
            relPath = pf.relPath,
            module = pf.module,
            isScript = pf.isScript,
            offset = call.textRange.startOffset,
            argCount = argCount,
            argSimpleTypes = argTypes,
            isQualified = effectiveQualified,
            receiverSimpleType = recvType,
            enclosingClasses = scope.enclosingClasses,
            enclosingReceiverTypes = scope.enclosingReceiverTypes,
            hasUnknownReceiverScope = scope.hasUnknownReceiver,
            isLocalShadowed = scope.isLocalShadowed,
        )
    )
}

private fun recordCallableRefSite(
    pf: ParsedFile,
    expr: KtCallableReferenceExpression,
    fileTypes: Map<String, String>,
    importedMemberOwners: Map<String, String>,
    starImportedOwners: Set<String>,
    index: RepoIndex,
) {
    val name = expr.callableReference.getReferencedName()
    val recvExpr = expr.receiverExpression
    val isQualified = recvExpr != null || importedMemberOwners.containsKey(name)
    val recvType = if (recvExpr != null) {
        resolveReceiverSimpleType(recvExpr, fileTypes, index)
    } else {
        importedMemberOwners[name]
    }
    val scope = if (isQualified) {
        EmptyScopeContext
    } else {
        collectUnqualifiedScopeContext(expr, name, fileTypes, starImportedOwners, index)
    }
    index.usageIndex.addCall(
        CallSite(
            name = name,
            relPath = pf.relPath,
            module = pf.module,
            isScript = pf.isScript,
            offset = expr.textRange.startOffset,
            argCount = -1,
            argSimpleTypes = emptyList(),
            isQualified = isQualified,
            receiverSimpleType = recvType,
            enclosingClasses = scope.enclosingClasses,
            enclosingReceiverTypes = scope.enclosingReceiverTypes,
            hasUnknownReceiverScope = scope.hasUnknownReceiver,
            isLocalShadowed = scope.isLocalShadowed,
        )
    )
    index.usageIndex.addPropRead(
        PropReadSite(
            name = name,
            relPath = pf.relPath,
            module = pf.module,
            isScript = pf.isScript,
            offset = expr.textRange.startOffset,
            isQualified = isQualified,
            receiverSimpleType = recvType,
            enclosingClasses = scope.enclosingClasses,
            enclosingReceiverTypes = scope.enclosingReceiverTypes,
            hasUnknownReceiverScope = scope.hasUnknownReceiver,
            isLocalShadowed = scope.isLocalShadowed,
        )
    )
}

private fun recordSimpleNameRead(
    pf: ParsedFile,
    expr: KtSimpleNameExpression,
    fileTypes: Map<String, String>,
    importedMemberOwners: Map<String, String>,
    starImportedOwners: Set<String>,
    index: RepoIndex,
) {
    if (expr is KtOperationReferenceExpression) {
        val opName = expr.getReferencedName()
        if (opName.firstOrNull()?.isLetter() == true) {
            val bin = expr.parent as? KtBinaryExpression ?: return
            val recvType = resolveReceiverSimpleType(bin.left, fileTypes, index)
            index.usageIndex.addCall(
                CallSite(
                    name = opName,
                    relPath = pf.relPath,
                    module = pf.module,
                    isScript = pf.isScript,
                    offset = expr.textRange.startOffset,
                    argCount = 1,
                    argSimpleTypes = listOf(resolveExprSimpleType(bin.right, fileTypes, index)),
                    isQualified = true,
                    receiverSimpleType = recvType,
                    enclosingClasses = emptySet(),
                    enclosingReceiverTypes = emptySet(),
                    hasUnknownReceiverScope = false,
                    isLocalShadowed = false,
                )
            )
        }
        return
    }
    val parent = expr.parent
    if (parent is KtValueArgumentName || parent is KtUserType) return
    if (parent is KtCallExpression && parent.calleeExpression === expr) return
    if (parent is KtCallableReferenceExpression && parent.callableReference === expr) return
    val name = expr.getReferencedName()
    val qualParent = parent as? KtQualifiedExpression
    val isQualified = qualParent != null && qualParent.selectorExpression === expr
    val effectiveQualified = isQualified || importedMemberOwners.containsKey(name)
    val recvType = if (isQualified) {
        resolveReceiverSimpleType(qualParent.receiverExpression, fileTypes, index)
    } else {
        importedMemberOwners[name]
    }
    val scope = if (effectiveQualified) {
        EmptyScopeContext
    } else {
        collectUnqualifiedScopeContext(expr, name, fileTypes, starImportedOwners, index)
    }
    index.usageIndex.addPropRead(
        PropReadSite(
            name = name,
            relPath = pf.relPath,
            module = pf.module,
            isScript = pf.isScript,
            offset = expr.textRange.startOffset,
            isQualified = effectiveQualified,
            receiverSimpleType = recvType,
            enclosingClasses = scope.enclosingClasses,
            enclosingReceiverTypes = scope.enclosingReceiverTypes,
            hasUnknownReceiverScope = scope.hasUnknownReceiver,
            isLocalShadowed = scope.isLocalShadowed,
        )
    )
}

private fun recordKDocLinkRef(pf: ParsedFile, link: KDocLink, index: RepoIndex) {
    val raw = link.getLinkText().trim()
    if (raw.isEmpty() || raw.contains("://")) return
    val segs = raw.split('.').map { it.substringBefore('(').trim() }.filter { it.isNotEmpty() }
    if (segs.isEmpty()) return
    val memberName = segs.last()
    if (segs.size == 1) {
        val kdoc = PsiTreeUtil.getParentOfType(link, KDoc::class.java)
        val owner = kdoc?.owner
        if (owner is KtCallableDeclaration && owner.valueParameters.any { it.name == memberName }) {
            return
        }
        if (owner is KtClass && owner.primaryConstructorParameters.any { !it.hasValOrVar() && it.name == memberName }) {
            return
        }
    }
    val ownerHint = if (segs.size >= 2 && segs[segs.size - 2].firstOrNull()?.isUpperCase() == true) {
        segs[segs.size - 2]
    } else if (segs.size == 1) {
        resolveDeclOwnerName(PsiTreeUtil.getParentOfType(link, KtClassOrObject::class.java))
    } else {
        null
    }
    index.usageIndex.addKDocRef(KDocRef(ownerHint = ownerHint, memberName = memberName, module = pf.module))
}

private data class ScopeContext(
    val enclosingClasses: Set<String>,
    val enclosingReceiverTypes: Set<String>,
    val hasUnknownReceiver: Boolean,
    val isLocalShadowed: Boolean,
)

private val EmptyScopeContext = ScopeContext(emptySet(), emptySet(), false, false)

private fun collectUnqualifiedScopeContext(
    anchor: PsiElement,
    name: String,
    fileTypes: Map<String, String>,
    starImportedOwners: Set<String>,
    index: RepoIndex,
): ScopeContext {
    val classes = HashSet<String>()
    val receivers = HashSet<String>(starImportedOwners)
    var unknownReceiver = false
    var shadowed = false

    var child: PsiElement = anchor
    var cur: PsiElement? = anchor.parent
    while (cur != null && cur !is KtFile) {
        when (cur) {
            is KtBlockExpression -> {
                if (!shadowed && hasPrecedingLocalDecl(cur, child, name)) {
                    shadowed = true
                }
            }
            is KtNamedFunction -> {
                if (!shadowed && cur.valueParameters.any { it.name == name }) shadowed = true
                cur.receiverTypeReference?.text?.let(::normalizeKnownTypeName)?.let { receivers.add(it) }
            }
            is KtForExpression -> {
                if (!shadowed && matchesForDeclName(cur, name)) shadowed = true
            }
            is KtCatchClause -> {
                if (!shadowed && cur.catchParameter?.name == name) shadowed = true
            }
            is KtFunctionLiteral -> {
                if (!shadowed && matchesLambdaParamName(cur, name)) shadowed = true
                val lambda = cur.parent as? KtLambdaExpression
                if (lambda != null) {
                    val outcome = resolveLambdaReceiverScope(lambda, fileTypes, index)
                    if (outcome == null) {
                        unknownReceiver = true
                    } else {
                        receivers.addAll(outcome)
                    }
                }
            }
            is KtClassOrObject -> {
                if (cur is KtObjectDeclaration && cur.isObjectLiteral()) {
                    for (st in cur.superTypeListEntries) {
                        st.typeReference?.text?.let(::normalizeKnownTypeName)?.let { classes.add(it) }
                    }
                } else {
                    resolveDeclOwnerName(cur)?.let { classes.add(it) }
                    cur.name?.let { classes.add(it) }
                }
            }
        }
        child = cur
        cur = cur.parent
    }
    return ScopeContext(classes, receivers, unknownReceiver, shadowed)
}

private fun hasPrecedingLocalDecl(block: KtBlockExpression, child: PsiElement, name: String): Boolean {
    val stmts = block.statements
    val idx = stmts.indexOfFirst { it === child || PsiTreeUtil.isAncestor(it, child, false) }
    val limit = if (idx >= 0) idx else stmts.size
    for (i in 0 until limit) {
        val st = stmts[i]
        when (st) {
            is KtProperty -> if (st.name == name) return true
            is KtNamedFunction -> if (st.name == name) return true
            is KtDestructuringDeclaration -> if (st.entries.any { it.name == name }) return true
        }
    }
    return false
}

private fun matchesForDeclName(forExpr: KtForExpression, name: String): Boolean {
    if (forExpr.loopParameter?.name == name) return true
    return forExpr.destructuringDeclaration?.entries?.any { it.name == name } == true
}

private fun matchesLambdaParamName(lit: KtFunctionLiteral, name: String): Boolean {
    for (p in lit.valueParameters) {
        if (p.name == name) return true
        if (p.destructuringDeclaration?.entries?.any { it.name == name } == true) return true
    }
    return false
}

/**
 * Returns the set of implicit receiver types introduced by [lambda] (empty set when it introduces
 * no receiver), or `null` when the lambda may introduce an unknown receiver scope.
 */
private fun resolveLambdaReceiverScope(
    lambda: KtLambdaExpression,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): Set<String>? {
    val parentArg = lambda.parent as? KtValueArgument
    if (parentArg != null && parentArg.isNamed()) {
        val argName = parentArg.getArgumentName()?.asName?.asString() ?: ""
        if (argName.startsWith("on") && argName.length > 2 && argName[2].isUpperCase()) {
            return emptySet()
        }
    }
    val call = PsiTreeUtil.getParentOfType(lambda, KtCallExpression::class.java)
    if (call == null) {
        val prop = lambda.parent as? KtProperty
        val propRecv = prop?.typeReference?.text?.let(::extractLambdaReceiverType)
        return if (propRecv != null) setOf(propRecv) else emptySet()
    }
    val callee = call.calleeExpression?.text ?: return null
    if (callee in NON_RECEIVER_LAMBDA_CALLS) return emptySet()
    if (callee in COROUTINE_SCOPE_LAMBDA_CALLS) return setOf("CoroutineScope")
    if (callee == "apply" || callee == "run") {
        val dot = call.parent as? KtQualifiedExpression
        if (dot != null && dot.selectorExpression === call) {
            val t = resolveReceiverSimpleType(dot.receiverExpression, fileTypes, index) ?: return null
            return setOf(t)
        }
        return emptySet()
    }
    if (callee == "with") {
        val firstArg = call.valueArguments.firstOrNull()?.getArgumentExpression() ?: return null
        val t = resolveReceiverSimpleType(firstArg, fileTypes, index) ?: return null
        return setOf(t)
    }
    val knownRecvs = index.lambdaReceiverTypes[callee]
    if (!knownRecvs.isNullOrEmpty()) return knownRecvs
    if (callee in index.kotlinClassNames || callee in index.classpath.externalClasses) return emptySet()
    // An external library function cannot declare a lambda receiver typed as a repo class
    if (callee in index.classpath.externalTopLevelSymbols && callee !in index.declaredFunctions) return emptySet()
    return null
}

internal fun resolveReceiverSimpleType(
    expr: KtExpression?,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): String? {
    val u = unwrapParensForUsage(expr) ?: return null
    if (u is KtNameReferenceExpression) {
        val n = u.getReferencedName()
        if (n.firstOrNull()?.isUpperCase() == true &&
            (n in index.kotlinClassNames || n in index.classpath.externalClasses)
        ) {
            return normalizeKnownTypeName(n)
        }
    }
    if (u is KtThisExpression) {
        val owner = resolveEnclosingThisType(u)
        return owner?.let(::normalizeKnownTypeName)
    }
    val raw = inferLocalExprSimpleType(u, fileTypes, index, strict = true) ?: return null
    return normalizeKnownTypeName(raw)
}

private fun resolveExprSimpleType(
    expr: KtExpression?,
    fileTypes: Map<String, String>,
    index: RepoIndex,
): String? {
    val raw = inferLocalExprSimpleType(expr, fileTypes, index, strict = true) ?: return null
    return normalizeKnownTypeName(raw)
}

internal fun resolveEnclosingThisType(anchor: PsiElement): String? {
    var cur: PsiElement? = anchor.parent
    while (cur != null && cur !is KtFile) {
        if (cur is KtNamedFunction && cur.receiverTypeReference != null) {
            return cur.receiverTypeReference?.text?.trim()
        }
        if (cur is KtClassOrObject && !(cur is KtObjectDeclaration && cur.isObjectLiteral())) {
            return resolveDeclOwnerName(cur)
        }
        cur = cur.parent
    }
    return null
}

internal fun normalizeKnownTypeName(rawType: String): String? {
    val withoutGenerics = rawType.substringBefore('<').removeSuffix("?").trim().removeSuffix(".Companion")
    val simple = withoutGenerics.substringAfterLast('.')
    if (simple.isEmpty() || !simple[0].isUpperCase()) return null
    if (simple.length == 1) return null // Generic type parameter like T, R, E
    if (simple in UNKNOWN_RECEIVER_TYPE_NAMES) return null
    return simple
}

private fun unwrapParensForUsage(expr: KtExpression?): KtExpression? {
    var cur = expr
    while (cur is KtParenthesizedExpression) cur = cur.expression
    return cur
}

private fun isModuleReachable(declModule: String, siteModule: String, siteIsScript: Boolean, index: RepoIndex): Boolean {
    if (declModule in index.gradlePluginModules) {
        return siteModule == declModule || siteIsScript
    }
    return true
}

private fun isTypeCompatible(actualType: String, declaredOwner: String, index: RepoIndex): Boolean {
    if (actualType == declaredOwner) return true
    if (index.isSubtypeOrSame(actualType, declaredOwner)) return true
    if (index.isSubtypeOrSame(declaredOwner, actualType)) return true
    return false
}

private fun isCompatibleWithOverload(
    fnSig: FunctionSig,
    overloads: List<FunctionSig>,
    site: CallSite,
    index: RepoIndex,
): Boolean {
    if (overloads.size <= 1 || site.argCount < 0 || site.argSimpleTypes.isEmpty()) return true
    var hasMismatch = false
    for (i in site.argSimpleTypes.indices) {
        val argType = site.argSimpleTypes[i] ?: continue
        val paramType = fnSig.paramSimpleTypes.getOrNull(i) ?: continue
        if (!isTypeCompatible(argType, paramType, index)) {
            hasMismatch = true
            break
        }
    }
    if (!hasMismatch) return true
    val anotherMatches = overloads.any { other ->
        if (other.relPath == fnSig.relPath && other.startOffset == fnSig.startOffset) return@any false
        if (site.argCount !in other.minArity..other.maxArity) return@any false
        site.argSimpleTypes.withIndex().all { (idx, argType) ->
            val pType = other.paramSimpleTypes.getOrNull(idx)
            argType == null || pType == null || isTypeCompatible(argType, pType, index)
        }
    }
    return !anotherMatches
}

internal fun isFunctionUsed(
    pf: ParsedFile,
    fn: KtNamedFunction,
    index: RepoIndex,
): Boolean {
    val name = fn.name ?: return true
    val isPrivate = fn.hasModifier(KtTokens.PRIVATE_KEYWORD)
    val ownerCls = if (fn.isTopLevel) null else PsiTreeUtil.getParentOfType(fn, KtClassOrObject::class.java)
    val ownerName = resolveDeclOwnerName(ownerCls)
    val extRecv = fn.receiverTypeReference?.text?.let(::normalizeKnownTypeName)
    val fnSig = buildFunctionSig(fn, pf.relPath)
    val overloads = index.functionOverloads["${ownerName ?: ""}.$name"].orEmpty()

    if (!isPrivate && hasMatchingKDocRef(pf.module, ownerName, name, index)) return true

    val sites = index.usageIndex.callsByName[name] ?: return false
    for (site in sites) {
        if (isPrivate && site.relPath != pf.relPath) continue
        if (!isModuleReachable(pf.module, site.module, site.isScript, index)) continue
        if (site.relPath == pf.relPath && site.offset in fnSig.startOffset..fnSig.endOffset) continue
        if (site.argCount >= 0 && site.argCount !in fnSig.minArity..fnSig.maxArity) continue
        if (!matchesCallTarget(ownerName, extRecv, site, index)) continue
        if (!isCompatibleWithOverload(fnSig, overloads, site, index)) continue
        return true
    }
    return false
}

private fun matchesCallTarget(
    ownerName: String?,
    extRecv: String?,
    site: CallSite,
    index: RepoIndex,
): Boolean {
    if (extRecv != null) {
        if (site.isQualified) {
            return site.receiverSimpleType == null || isTypeCompatible(site.receiverSimpleType, extRecv, index)
        }
        return !site.isLocalShadowed
    }
    if (ownerName == null) {
        if (site.isQualified) return site.receiverSimpleType == null
        return !site.isLocalShadowed
    }
    if (site.isQualified) {
        return site.receiverSimpleType == null || isTypeCompatible(site.receiverSimpleType, ownerName, index)
    }
    if (site.isLocalShadowed) return false
    if (site.hasUnknownReceiverScope) return true
    if (site.enclosingClasses.any { isTypeCompatible(it, ownerName, index) }) return true
    if (site.enclosingReceiverTypes.any { isTypeCompatible(it, ownerName, index) }) return true
    return false
}

internal fun isPropertyUsed(
    pf: ParsedFile,
    decl: PsiElement,
    ownerName: String?,
    extRecv: String?,
    name: String,
    typeText: String?,
    isPrivate: Boolean,
    index: RepoIndex,
): Boolean {
    if (!isPrivate && hasMatchingKDocRef(pf.module, ownerName, name, index)) return true
    val declStart = decl.textRange.startOffset
    val declEnd = decl.textRange.endOffset

    val reads = index.usageIndex.propReadsByName[name].orEmpty()
    for (site in reads) {
        if (isPrivate && site.relPath != pf.relPath) continue
        if (!isModuleReachable(pf.module, site.module, site.isScript, index)) continue
        if (site.relPath == pf.relPath && site.offset in declStart..declEnd) continue
        if (matchesPropTarget(ownerName, extRecv, site, index)) return true
    }

    val isCallableProp = typeText != null && (
        typeText.contains("->") || FUNCTION_TYPE_SUFFIXES.any { typeText.substringBefore('<').removeSuffix("?").endsWith(it) }
    )
    if (isCallableProp) {
        val calls = index.usageIndex.callsByName[name].orEmpty()
        for (site in calls) {
            if (isPrivate && site.relPath != pf.relPath) continue
            if (!isModuleReachable(pf.module, site.module, site.isScript, index)) continue
            if (site.relPath == pf.relPath && site.offset in declStart..declEnd) continue
            if (matchesCallTarget(ownerName, extRecv, site, index)) return true
        }
    }
    return false
}

private fun matchesPropTarget(
    ownerName: String?,
    extRecv: String?,
    site: PropReadSite,
    index: RepoIndex,
): Boolean {
    if (extRecv != null) {
        if (site.isQualified) {
            return site.receiverSimpleType == null || isTypeCompatible(site.receiverSimpleType, extRecv, index)
        }
        return !site.isLocalShadowed
    }
    if (ownerName == null) {
        if (site.isQualified) return site.receiverSimpleType == null
        return !site.isLocalShadowed
    }
    if (site.isQualified) {
        return site.receiverSimpleType == null || isTypeCompatible(site.receiverSimpleType, ownerName, index)
    }
    if (site.isLocalShadowed) return false
    if (site.hasUnknownReceiverScope) return true
    if (site.enclosingClasses.any { isTypeCompatible(it, ownerName, index) }) return true
    if (site.enclosingReceiverTypes.any { isTypeCompatible(it, ownerName, index) }) return true
    return false
}

private fun hasMatchingKDocRef(
    declModule: String,
    ownerName: String?,
    memberName: String,
    index: RepoIndex,
): Boolean {
    val refs = index.usageIndex.kdocRefsByName[memberName] ?: return false
    for (ref in refs) {
        if (!isModuleReachable(declModule, ref.module, siteIsScript = false, index)) continue
        if (ownerName == null) {
            if (ref.ownerHint == null) return true
        } else {
            if (ref.ownerHint != null && isTypeCompatible(ref.ownerHint, ownerName, index)) return true
        }
    }
    return false
}

internal fun checkUnusedPrimaryConstructorProperties(
    pf: ParsedFile,
    klass: KtClass,
    index: RepoIndex,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (pf.isTest || pf.isScript) return
    if (klass.isData() || klass.isAnnotation() || klass.isInterface()) return
    if (klass.hasModifier(KtTokens.EXPECT_KEYWORD) ||
        klass.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
        klass.hasModifier(KtTokens.VALUE_KEYWORD) ||
        klass.hasModifier(KtTokens.INLINE_KEYWORD)
    ) return
    if (klass.annotationEntries.any { it.shortName?.asString() in ENTRY_ANN_NAMES_FOR_CTOR }) return
    val className = klass.name ?: return
    val isAppModule = !index.isLibraryModule(pf.module)

    for (param in klass.primaryConstructorParameters) {
        if (!param.hasValOrVar()) continue
        val name = param.name ?: continue
        if (name.startsWith("_")) continue
        if (param.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            param.hasModifier(KtTokens.OPEN_KEYWORD) ||
            param.hasModifier(KtTokens.ABSTRACT_KEYWORD)
        ) continue
        if (param.annotationEntries.any { it.shortName?.asString() in ENTRY_ANN_NAMES_FOR_CTOR }) continue
        val isPrivate = param.hasModifier(KtTokens.PRIVATE_KEYWORD)
        val isInternal = param.hasModifier(KtTokens.INTERNAL_KEYWORD)
        if (!isPrivate && !isInternal && !isAppModule) continue
        val typeText = param.typeReference?.text?.trim()
        if (!isPropertyUsed(pf, param, className, null, name, typeText, isPrivate, index)) {
            emit(
                param.nameIdentifier ?: param,
                "UnusedSymbol",
                "WARNING",
                "unused",
                "Property '$name' is never used",
            )
        }
    }
}

internal fun isImportShadowedByClassMember(
    pf: ParsedFile,
    short: String,
    importedFqn: String,
    index: RepoIndex,
): Boolean {
    if (short.isEmpty() || !short[0].isLowerCase()) return false
    val memberArities = index.classpath.externalClassMemberArities
    if (memberArities.isEmpty()) return false
    val ktFile = pf.ktFile
    val fileTopTypes = buildFileTopLevelTypes(ktFile)
    val importedTypeFqns = HashMap<String, String>()
    val starPkgs = ArrayList<String>()
    for (imp in ktFile.importDirectives) {
        val fqn = imp.importedFqName?.asString() ?: continue
        if (imp.isAllUnder) {
            starPkgs.add(fqn)
        } else {
            val alias = imp.aliasName ?: imp.importedFqName?.shortName()?.asString() ?: continue
            importedTypeFqns[alias] = fqn
        }
    }
    val importParent = importedFqn.substringBeforeLast('.', "")
    var sawUsage = false
    var allShadowed = true

    ktFile.accept(object : KtTreeVisitorVoid() {
        override fun visitImportDirective(importDirective: KtImportDirective) = Unit
        override fun visitPackageDirective(directive: KtPackageDirective) = Unit

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (!allShadowed) return
            if (expression.getReferencedName() != short) return
            if (expression.parent is KtValueArgumentName) return
            val call = expression.parent as? KtCallExpression
            val qual = call?.parent as? KtQualifiedExpression
            if (call == null || call.calleeExpression !== expression || qual == null || qual.selectorExpression !== call) {
                allShadowed = false
                return
            }
            val recvSimple = resolveReceiverSimpleType(qual.receiverExpression, fileTopTypes, index)
            if (recvSimple == null) {
                allShadowed = false
                return
            }
            val recvFqn = resolveImportedTypeFqn(recvSimple, importedTypeFqns, starPkgs, index)
            if (recvFqn == null || recvFqn == importParent) {
                allShadowed = false
                return
            }
            val argCount = call.valueArguments.size
            if ("$recvFqn.$short#$argCount" !in memberArities) {
                allShadowed = false
                return
            }
            sawUsage = true
        }
    })
    return sawUsage && allShadowed
}

private fun resolveImportedTypeFqn(
    simpleName: String,
    importedTypeFqns: Map<String, String>,
    starPkgs: List<String>,
    index: RepoIndex,
): String? {
    importedTypeFqns[simpleName]?.let { return it }
    for (pkg in starPkgs) {
        if (simpleName in (index.classpath.externalClassesByPkg[pkg] ?: emptySet())) {
            return "$pkg.$simpleName"
        }
    }
    for (pkg in DEFAULT_IMPORTED_PACKAGES) {
        if (simpleName in (index.classpath.externalClassesByPkg[pkg] ?: emptySet())) {
            return "$pkg.$simpleName"
        }
    }
    return null
}
