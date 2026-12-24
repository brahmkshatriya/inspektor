package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.psi.*

private data class QualifiedCandidate(
    val element: PsiElement,
    val qualPkg: String,
    val simpleName: String,
    val targetFqn: String,
    val displayRef: String,
    val fullRefFqn: String,
)


internal fun RuleChecker.checkUnnecessaryQualifiedNames(
    pf: ParsedFile,
    pkg: String,
    fileTopLevelNames: Set<String>,
    fileImports: List<KtImportDirective>,
    starImportedPkgs: Set<String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val importedFqnBySimple = HashMap<String, String>()
    for (imp in fileImports) {
        if (imp.isAllUnder) continue
        val fqn = imp.importedFqName?.asString() ?: continue
        val short = imp.aliasName ?: imp.importedFqName?.shortName()?.asString() ?: continue
        importedFqnBySimple[short] = fqn
    }
    val samePkgNames = index.packageDeclaredNames[pkg] ?: emptySet()
    val defaultAutoImported = buildDefaultAutoImportedNames()
    val qualifiedScan = collectQualifiedCandidates(
        pf.ktFile,
        fileTopLevelNames,
        importedFqnBySimple,
        samePkgNames,
    )
    val candidates = qualifiedScan.first
    val unqualifiedUsed = qualifiedScan.second
    if (candidates.isEmpty()) return

    val fqnsBySimple = HashMap<String, HashSet<String>>()
    for (c in candidates) {
        fqnsBySimple.getOrPut(c.simpleName) { HashSet() }.add(c.targetFqn)
    }

    for (c in candidates) {
        if ((fqnsBySimple[c.simpleName]?.size ?: 0) > 1) continue
        val msg = evaluateQualifiedCandidate(
            candidate = c,
            pkg = pkg,
            fileTopLevelNames = fileTopLevelNames,
            importedFqnBySimple = importedFqnBySimple,
            starImportedPkgs = starImportedPkgs,
            samePkgNames = samePkgNames,
            defaultAutoImported = defaultAutoImported,
            unqualifiedUsed = unqualifiedUsed,
        ) ?: continue
        emit(c.element, "UnnecessaryQualifiedName", "WARNING", "warning", msg)
    }
}

private fun RuleChecker.buildDefaultAutoImportedNames(): Set<String> {
    val cp = index.classpath
    val names = HashSet<String>(cp.defaultImportedClasses.size + cp.defaultImportedTopLevelSymbols.size)
    names.addAll(cp.defaultImportedClasses)
    names.addAll(cp.defaultImportedTopLevelSymbols)
    return names
}

private fun RuleChecker.isShadowedJavaLangType(simpleName: String): Boolean {
    if (simpleName == "Object") return true
    val cp = index.classpath
    return DEFAULT_IMPORTED_PACKAGES.any { pkg ->
        pkg != "java.lang" && simpleName in (cp.externalClassesByPkg[pkg] ?: emptySet())
    }
}

private fun RuleChecker.collectQualifiedCandidates(
    ktFile: KtFile,
    fileTopLevelNames: Set<String>,
    importedFqnBySimple: Map<String, String>,
    samePkgNames: Set<String>,
): Pair<List<QualifiedCandidate>, Set<String>> {
    val candidates = ArrayList<QualifiedCandidate>()
    val unqualifiedUsed = HashSet<String>()
    val candidateRootOffsets = HashSet<Int>()

    ktFile.accept(object : KtTreeVisitorVoid() {
        override fun visitPackageDirective(directive: KtPackageDirective) = Unit

        override fun visitImportDirective(importDirective: KtImportDirective) = Unit

        override fun visitUserType(type: KtUserType) {
            if (type.parent !is KtUserType) {
                recordUserType(type, fileTopLevelNames, importedFqnBySimple, candidates, unqualifiedUsed)
            }
            super.visitUserType(type)
        }

        override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
            val parentDot = expression.parent as? KtDotQualifiedExpression
            if (parentDot == null || parentDot.receiverExpression !== expression) {
                val found = extractDotExprCandidate(expression, fileTopLevelNames, importedFqnBySimple, samePkgNames)
                if (found != null) {
                    candidates.add(found.first)
                    candidateRootOffsets.add(found.second)
                }
            }
            super.visitDotQualifiedExpression(expression)
        }

        override fun visitReferenceExpression(expression: KtReferenceExpression) {
            if (expression is KtNameReferenceExpression &&
                expression.textRange.startOffset !in candidateRootOffsets &&
                isUnqualifiedNameReference(expression)
            ) {
                unqualifiedUsed.add(expression.getReferencedName())
            }
            super.visitReferenceExpression(expression)
        }
    })

    return candidates to unqualifiedUsed
}

private fun RuleChecker.recordUserType(
    type: KtUserType,
    fileTopLevelNames: Set<String>,
    importedFqnBySimple: Map<String, String>,
    candidates: MutableList<QualifiedCandidate>,
    unqualifiedUsed: MutableSet<String>,
) {
    if (type.qualifier == null) {
        type.referencedName?.let { unqualifiedUsed.add(it) }
    } else {
        extractUserTypeCandidate(type, fileTopLevelNames, importedFqnBySimple)?.let(candidates::add)
    }
}

private fun RuleChecker.isUnqualifiedNameReference(expr: KtNameReferenceExpression): Boolean {
    val parent = expr.parent
    if (parent is KtUserType || parent is KtValueArgumentName) return false
    if (parent is KtQualifiedExpression && parent.selectorExpression === expr) return false
    if (parent is KtCallableReferenceExpression &&
        parent.callableReference === expr &&
        parent.receiverExpression != null
    ) {
        return false
    }
    if (parent is KtCallExpression && parent.calleeExpression === expr) {
        val gp = parent.parent
        if (gp is KtQualifiedExpression && gp.selectorExpression === parent) return false
    }
    return true
}

private fun RuleChecker.extractUserTypeCandidate(
    userType: KtUserType,
    fileTopLevelNames: Set<String>,
    importedFqnBySimple: Map<String, String>,
): QualifiedCandidate? {
    val chain = ArrayList<KtUserType>()
    var cur: KtUserType? = userType
    while (cur != null) {
        chain.add(cur)
        cur = cur.qualifier
    }
    chain.reverse()
    if (chain.size < 2) return null

    val names = chain.map { it.referencedName ?: return null }
    val first = names[0]
    if (first.isEmpty() || !first[0].isLowerCase()) return null
    if (chain[0].typeArgumentList != null) return null
    if (first in fileTopLevelNames || first in importedFqnBySimple) return null
    if (first in collectEnclosingScopeNames(userType)) return null

    val typeIdx = resolveUserTypeSplit(chain, names) ?: return null
    val qualPkg = names.subList(0, typeIdx).joinToString(".")
    val simpleName = names[typeIdx]
    val fullRefFqn = names.joinToString(".")
    return QualifiedCandidate(
        element = userType,
        qualPkg = qualPkg,
        simpleName = simpleName,
        targetFqn = "$qualPkg.$simpleName",
        displayRef = fullRefFqn,
        fullRefFqn = fullRefFqn,
    )
}

private fun RuleChecker.resolveUserTypeSplit(chain: List<KtUserType>, names: List<String>): Int? {
    for (pkgLen in (names.size - 1) downTo 1) {
        if ((0 until pkgLen).any { chain[it].typeArgumentList != null }) continue
        val candidatePkg = names.subList(0, pkgLen).joinToString(".")
        if (candidatePkg in index.packageDeclaredNames ||
            candidatePkg in index.classpath.externalPackages ||
            candidatePkg in index.importedPackages
        ) {
            return pkgLen
        }
    }
    for (i in 1 until names.size) {
        if (chain[i - 1].typeArgumentList != null) return null
        val seg = names[i]
        val isTypeLike = seg.firstOrNull()?.isUpperCase() == true || chain[i].typeArgumentList != null
        if (isTypeLike) return i
    }
    if ((0 until names.lastIndex).any { chain[it].typeArgumentList != null }) return null
    return names.lastIndex
}

private fun RuleChecker.extractDotExprCandidate(
    expr: KtDotQualifiedExpression,
    fileTopLevelNames: Set<String>,
    importedFqnBySimple: Map<String, String>,
    samePkgNames: Set<String>,
): Pair<QualifiedCandidate, Int>? {
    val exprs = ArrayList<KtExpression>()
    var cur: KtExpression = expr
    while (cur is KtDotQualifiedExpression) {
        cur.selectorExpression?.let { exprs.add(it) }
        cur = cur.receiverExpression
    }
    exprs.add(cur)
    exprs.reverse()

    val rootRef = exprs.firstOrNull() as? KtNameReferenceExpression ?: return null
    val rootName = rootRef.getReferencedName()
    if (rootName.isEmpty() || !rootName[0].isLowerCase() || rootName in KOTLIN_LANG_KEYWORDS) return null

    val names = ArrayList<String>()
    var callIndex = -1
    for ((i, part) in exprs.withIndex()) {
        if (part is KtNameReferenceExpression) {
            names.add(part.getReferencedName())
        } else if (part is KtCallExpression) {
            val callee = (part.calleeExpression as? KtNameReferenceExpression)?.getReferencedName()
            if (callee != null) {
                names.add(callee)
                callIndex = i
            }
            break
        } else {
            break
        }
    }
    if (names.size < 2) return null

    if (rootName in fileTopLevelNames || rootName in importedFqnBySimple || rootName in samePkgNames) {
        return null
    }
    val enclosingNames = collectEnclosingScopeNames(expr)
    if (rootName in enclosingNames) return null

    val symIdx = resolveDotExprSplit(names, callIndex) ?: return null
    val qualPkg = names.subList(0, symIdx).joinToString(".")
    val simpleName = names[symIdx]
    val targetFqn = "$qualPkg.$simpleName"
    var endDisplay = symIdx + 1
    while (endDisplay < names.size && endDisplay != callIndex && names[endDisplay].firstOrNull()?.isUpperCase() == true) {
        endDisplay++
    }
    val displayRef = names.subList(0, endDisplay).joinToString(".")
    val candidate = QualifiedCandidate(
        element = expr,
        qualPkg = qualPkg,
        simpleName = simpleName,
        targetFqn = targetFqn,
        displayRef = displayRef,
        fullRefFqn = displayRef,
    )
    return candidate to rootRef.textRange.startOffset
}

private fun RuleChecker.resolveDotExprSplit(names: List<String>, callIndex: Int): Int? {
    val maxPkgLen = if (callIndex >= 0) callIndex else names.size - 1
    if (maxPkgLen < 1) return null

    for (pkgLen in maxPkgLen downTo 1) {
        val qualPkg = names.subList(0, pkgLen).joinToString(".")
        val simpleName = names[pkgLen]
        if (matchesKnownPackageSymbol(qualPkg, simpleName, pkgLen)) {
            return pkgLen
        }
    }
    return null
}

private fun RuleChecker.matchesKnownPackageSymbol(qualPkg: String, simpleName: String, pkgLen: Int): Boolean {
    val repoDecls = index.packageDeclaredNames[qualPkg]
    if (repoDecls != null && simpleName in repoDecls) {
        if (pkgLen == 1 && qualPkg != "kotlin" && simpleName.firstOrNull()?.isUpperCase() != true) {
            return false
        }
        return true
    }
    val cp = index.classpath
    if (qualPkg in cp.externalPackages) {
        if (pkgLen == 1 && qualPkg != "kotlin") return false
        val classes = cp.externalClassesByPkg[qualPkg]
        val topLevels = cp.externalTopLevelByPkg[qualPkg]
        if (classes != null && simpleName in classes) return true
        if (topLevels != null && simpleName in topLevels) return true
    }
    if (pkgLen >= 2 && qualPkg in index.importedPackages) {
        val importedSyms = index.importedSymbolsByPkg[qualPkg]
        if (importedSyms != null && simpleName in importedSyms) return true
        if (simpleName.firstOrNull()?.isUpperCase() == true) return true
    }
    return false
}

private fun RuleChecker.evaluateQualifiedCandidate(
    candidate: QualifiedCandidate,
    pkg: String,
    fileTopLevelNames: Set<String>,
    importedFqnBySimple: Map<String, String>,
    starImportedPkgs: Set<String>,
    samePkgNames: Set<String>,
    defaultAutoImported: Set<String>,
    unqualifiedUsed: Set<String>,
): String? {
    val simple = candidate.simpleName
    val qualPkg = candidate.qualPkg
    val targetFqn = candidate.targetFqn
    val displayRef = candidate.displayRef

    if (qualPkg == "java.lang" && isShadowedJavaLangType(simple)) return null

    val lastSegment = candidate.fullRefFqn.substringAfterLast('.')
    if (lastSegment != simple && importedFqnBySimple[lastSegment] == candidate.fullRefFqn) {
        return "Redundant package qualifier '$qualPkg' on '$displayRef' ('${candidate.fullRefFqn}' is already imported)"
    }

    val enclosingDecls = collectEnclosingScopeNames(candidate.element)
    if (simple in fileTopLevelNames || simple in enclosingDecls) return null

    val existingImport = importedFqnBySimple[simple]
    if (existingImport != null) {
        if (existingImport == targetFqn) {
            return "Redundant package qualifier '$qualPkg' on '$displayRef' ('$targetFqn' is already imported)"
        }
        return null
    }

    if (qualPkg == pkg) {
        return "Redundant package qualifier '$qualPkg' on '$displayRef' (already in package '$pkg')"
    }
    if (simple in samePkgNames) return null

    if (qualPkg in DEFAULT_IMPORTED_PACKAGES) {
        if (starImportedPkgs.any { sp -> sp != qualPkg && isSymbolKnownInPkg(sp, simple) }) return null
        return "Redundant package qualifier '$qualPkg' on '$displayRef' (auto-imported by default)"
    }
    if (simple in defaultAutoImported) return null

    if (starImportedPkgs.any { sp -> sp != qualPkg && isSymbolKnownInPkg(sp, simple) }) return null
    if (qualPkg in starImportedPkgs) {
        return "Redundant package qualifier '$qualPkg' on '$displayRef' (already imported via '$qualPkg.*')"
    }
    if (simple in unqualifiedUsed) return null

    return "Import '$targetFqn' instead of using package-qualified '$displayRef' inline"
}

private fun RuleChecker.isSymbolKnownInPkg(pkgName: String, simpleName: String): Boolean {
    val cp = index.classpath
    return simpleName in (index.packageDeclaredNames[pkgName] ?: emptySet()) ||
        simpleName in (cp.externalClassesByPkg[pkgName] ?: emptySet()) ||
        simpleName in (cp.externalTopLevelByPkg[pkgName] ?: emptySet())
}

private fun RuleChecker.collectEnclosingScopeNames(el: PsiElement): Set<String> {
    val names = HashSet<String>()
    val targetOffset = el.textRange.startOffset
    var cur: PsiElement? = el.parent
    while (cur != null && cur !is KtFile) {
        addEnclosingElementNames(cur, targetOffset, names)
        cur = cur.parent
    }
    return names
}

private fun RuleChecker.addEnclosingElementNames(cur: PsiElement, targetOffset: Int, out: MutableSet<String>) {
    when (cur) {
        is KtBlockExpression -> addPrecedingBlockNames(cur, targetOffset, out)
        is KtFunctionLiteral -> {
            for (p in cur.valueParameters) {
                p.name?.let { out.add(it) }
                p.destructuringDeclaration?.entries?.forEach { it.name?.let { n -> out.add(n) } }
            }
        }
        is KtCallableDeclaration -> {
            cur.valueParameters.forEach { it.name?.let { n -> out.add(n) } }
            cur.typeParameters.forEach { it.name?.let { n -> out.add(n) } }
            (cur as? KtNamedDeclaration)?.name?.let { out.add(it) }
        }
        is KtForExpression -> {
            cur.loopParameter?.name?.let { out.add(it) }
            cur.destructuringDeclaration?.entries?.forEach { it.name?.let { n -> out.add(n) } }
        }
        is KtCatchClause -> cur.catchParameter?.name?.let { out.add(it) }
        is KtClassOrObject -> addClassScopeNames(cur, out)
    }
}

private fun RuleChecker.addPrecedingBlockNames(block: KtBlockExpression, targetOffset: Int, out: MutableSet<String>) {
    for (st in block.statements) {
        if (st.textRange.startOffset >= targetOffset) break
        when (st) {
            is KtProperty -> st.name?.let { out.add(it) }
            is KtDestructuringDeclaration -> st.entries.forEach { it.name?.let { n -> out.add(n) } }
            is KtNamedFunction -> st.name?.let { out.add(it) }
            is KtClassOrObject -> st.name?.let { out.add(it) }
        }
    }
}

private fun RuleChecker.addClassScopeNames(cls: KtClassOrObject, out: MutableSet<String>) {
    cls.name?.let { out.add(it) }
    cls.typeParameters.forEach { it.name?.let { n -> out.add(n) } }
    cls.primaryConstructorParameters.forEach { it.name?.let { n -> out.add(n) } }
    for (d in cls.declarations) {
        if (d is KtNamedDeclaration) d.name?.let { out.add(it) }
        if (d is KtObjectDeclaration && d.isCompanion()) {
            d.declarations.forEach { cd -> if (cd is KtNamedDeclaration) cd.name?.let { out.add(it) } }
        }
    }
}

