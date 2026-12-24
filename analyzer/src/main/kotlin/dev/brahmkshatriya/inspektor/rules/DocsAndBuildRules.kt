package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.kdoc.psi.impl.KDocLink
import org.jetbrains.kotlin.psi.*
import java.io.File

// Pure Kotlin language keywords & special implicit identifiers (external APIs come from ClasspathIndex)
internal val KOTLIN_LANG_KEYWORDS = setOf(
    "true", "false", "null", "this", "super", "it", "field", "value",
    "Any", "Unit", "Nothing",
)


internal val IDENT_TOKEN_RE = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")


private fun RuleChecker.collectKDocScopeNames(kdoc: KDoc): Pair<Set<String>, Set<String>> {
    val scope = HashSet<String>()
    val paramNames = HashSet<String>()

    fun addClassMembers(cls: KtClassOrObject) {
        cls.name?.let { scope.add(it) }
        for (tp in cls.typeParameters) tp.name?.let { scope.add(it) }
        for (p in cls.primaryConstructorParameters) p.name?.let { scope.add(it) }
        for (d in cls.declarations) {
            if (d is KtNamedDeclaration) d.name?.let { scope.add(it) }
            if (d is KtObjectDeclaration && d.isCompanion()) {
                for (cd in d.declarations) {
                    if (cd is KtNamedDeclaration) cd.name?.let { scope.add(it) }
                }
            }
        }
    }

    val owner = kdoc.owner
    if (owner is KtCallableDeclaration) {
        owner.name?.let { scope.add(it) }
        for (tp in owner.typeParameters) tp.name?.let { scope.add(it) }
        for (p in owner.valueParameters) {
            p.name?.let {
                scope.add(it)
                paramNames.add(it)
            }
        }
    } else if (owner is KtClassOrObject) {
        addClassMembers(owner)
    } else if (owner is KtTypeAlias) {
        owner.name?.let { scope.add(it) }
        for (tp in owner.typeParameters) tp.name?.let { scope.add(it) }
    }

    var parent: PsiElement? = owner?.parent
    while (parent != null && parent !is KtFile) {
        if (parent is KtClassOrObject) {
            addClassMembers(parent)
        } else if (parent is KtCallableDeclaration) {
            for (tp in parent.typeParameters) tp.name?.let { scope.add(it) }
            for (p in parent.valueParameters) p.name?.let { scope.add(it) }
        }
        parent = parent.parent
    }
    return scope to paramNames
}


internal fun RuleChecker.checkOptInAnnotation(
    ann: KtAnnotationEntry,
    scopeTokens: Set<String>,
    fileImports: List<String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    if (ann.shortName?.asString() != "OptIn") return
    val args = ann.valueArgumentList?.arguments ?: return
    for (arg in args) {
        val raw = arg.getArgumentExpression()?.text ?: continue
        val marker = raw.removeSuffix("::class").substringAfterLast('.').trim()
        if (marker.isEmpty()) continue
        // Kotlin/Native language-level cinterop opt-in covers all platform.* & kotlinx.cinterop.* bindings
        if (marker == "ExperimentalForeignApi" &&
            fileImports.any { it.startsWith("kotlinx.cinterop") || it.startsWith("platform.") }
        ) {
            continue
        }
        val symbols = index.classpath.optInMarkerSymbols[marker]
        if (symbols.isNullOrEmpty()) continue
        val used = scopeTokens.any { it in symbols }
        if (!used) {
            emit(
                arg,
                "UnnecessaryOptInAnnotation",
                "WEAK WARNING",
                "style",
                "The opt-in annotation '$marker' appears redundant: no matching experimental API is used",
            )
        }
    }
}


internal fun RuleChecker.checkKDoc(
    kdoc: KDoc,
    pkg: String,
    fileTopLevelNames: Set<String>,
    importedNames: Set<String>,
    starImportedPkgs: Set<String>,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val pkgNames = index.packageDeclaredNames[pkg] ?: emptySet()
    val kdocScope = collectKDocScopeNames(kdoc)
    val ownerScopeNames = kdocScope.first
    val ownerParamNames = kdocScope.second
    val cp = index.classpath
    val links = PsiTreeUtil.findChildrenOfType(kdoc, KDocLink::class.java)
    for (link in links) {
        val raw = link.getLinkText().trim()
        if (raw.isEmpty() || raw.contains("http://") || raw.contains("https://")) continue
        if (link.parent?.text?.contains("](") == true) continue
        val segs = raw.split('.').map { it.substringBefore('(').trim() }
        val first = segs.firstOrNull() ?: continue
        val last = segs.lastOrNull() ?: continue
        if (first.isEmpty() || !first[0].isLetter()) continue

        // 1. Fully-qualified reference whose class+member or package+top-level symbol exist in repo or scanned classpath
        val isFqn = segs.size >= 2 && first[0].isLowerCase() && first !in ownerParamNames && first !in ownerScopeNames
        if (isFqn) {
            val hasRepoClass = segs.any { it.isNotEmpty() && it[0].isUpperCase() && it in index.kotlinClassNames }
            if (hasRepoClass && (last in index.allDeclaredNames || last == "copy" || last in OPERATOR_AND_DELEGATE_IMPORTS)) {
                continue
            }
            val parentPkg = segs.dropLast(1).joinToString(".")
            if (parentPkg in index.packageDeclaredNames && last in (index.packageDeclaredNames[parentPkg] ?: emptySet())) {
                continue
            }
            if (parentPkg in cp.externalPackages &&
                (last in cp.externalClasses || last in cp.externalTopLevelSymbols)
            ) {
                continue
            }
            val hasExtClass = segs.any { it.isNotEmpty() && it[0].isUpperCase() && it in cp.externalClasses }
            val pkgPart = segs.takeWhile { it.isNotEmpty() && it[0].isLowerCase() }.joinToString(".")
            if (pkgPart in cp.externalPackages && (hasExtClass || last in cp.externalClasses || last in cp.externalTopLevelSymbols)) {
                continue
            }
            if (pkgPart in index.packageDeclaredNames && (hasRepoClass || last in (index.packageDeclaredNames[pkgPart] ?: emptySet()))) {
                continue
            }
            emit(link, "KDocUnresolvedReference", "WARNING", "bug", "Cannot resolve KDoc link '$raw'")
            continue
        }

        // 2. Qualified member link (`Type.member` or invalid `param.member` / `Type.prop.prop2`)
        if (segs.size >= 2) {
            // KDoc cannot dereference a value parameter (`[param.prop]`)
            if (first in ownerParamNames) {
                emit(link, "KDocUnresolvedReference", "WARNING", "bug", "Cannot resolve KDoc link '$raw' (cannot dereference parameter '$first')")
                continue
            }
            // KDoc cannot chain through a property/method return type (`[Type.prop.nested]`)
            if (segs.size >= 3 && first[0].isUpperCase() && segs[1].isNotEmpty() && segs[1][0].isLowerCase()) {
                emit(link, "KDocUnresolvedReference", "WARNING", "bug", "Cannot resolve KDoc link '$raw' (KDoc cannot chain through member '${segs[1]}')")
                continue
            }
        }

        // 3. Simple or member reference whose leading symbol must be in enclosing scope, top-level file/pkg, imports, or default Kotlin imports
        val inStarImport = starImportedPkgs.any { sp ->
            first in (cp.externalClassesByPkg[sp] ?: emptySet()) ||
                first in (cp.externalTopLevelByPkg[sp] ?: emptySet()) ||
                first in (index.packageDeclaredNames[sp] ?: emptySet())
        }
        if (first in ownerScopeNames ||
            first in fileTopLevelNames ||
            first in importedNames ||
            first in pkgNames ||
            inStarImport ||
            first in KOTLIN_LANG_KEYWORDS ||
            first in cp.defaultImportedClasses ||
            first in cp.defaultImportedTopLevelSymbols
        ) {
            continue
        }

        emit(link, "KDocUnresolvedReference", "WARNING", "bug", "Cannot resolve KDoc link '$raw'")
    }
}

internal fun RuleChecker.checkMaxIndentationDepth(
    pf: ParsedFile,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    val offendersByOwner = LinkedHashMap<PsiElement, MutableList<Pair<PsiElement, Int>>>()

    fun record(el: PsiElement) {
        if (!pf.isFirstNonWsOnLine(el)) return
        val depth = pf.indentLevelOf(el)
        if (depth <= maxIndent) return
        val owner = findIndentationOwner(el, pf.ktFile)
        offendersByOwner.getOrPut(owner) { ArrayList() }.add(el to depth)
    }

    pf.ktFile.accept(object : KtTreeVisitorVoid() {
        override fun visitBlockExpression(expression: KtBlockExpression) {
            for (stmt in expression.statements) record(stmt)
            super.visitBlockExpression(expression)
        }

        override fun visitWhenExpression(expression: KtWhenExpression) {
            for (entry in expression.entries) record(entry)
            super.visitWhenExpression(expression)
        }

        override fun visitIfExpression(expression: KtIfExpression) {
            if (expression.parent !is KtValueArgument) {
                expression.then?.takeIf { it !is KtBlockExpression }?.let(::record)
                expression.`else`?.takeIf { it !is KtBlockExpression }?.let(::record)
            }
            super.visitIfExpression(expression)
        }

        override fun visitLoopExpression(loopExpression: KtLoopExpression) {
            loopExpression.body?.takeIf { it !is KtBlockExpression }?.let(::record)
            super.visitLoopExpression(loopExpression)
        }
    })

    for ((owner, hits) in offendersByOwner) {
        val first = hits.minByOrNull { it.first.textRange.startOffset }?.first ?: continue
        val deepest = hits.maxOf { it.second }
        val label = indentationOwnerLabel(owner)
        emit(
            first,
            "MaxIndentationDepth",
            "WARNING",
            "warning",
            "Indentation$label reaches $deepest levels (max $maxIndent); extract a helper function or composable",
        )
    }
}

private fun RuleChecker.findIndentationOwner(el: PsiElement, fallback: KtFile): PsiElement {
    var cur: PsiElement? = el.parent
    while (cur != null && cur !is KtFile) {
        when (cur) {
            is KtNamedFunction,
            is KtPropertyAccessor,
            is KtSecondaryConstructor,
            is KtClassInitializer,
            -> return cur
            is KtProperty -> if (!cur.isLocal) return cur
        }
        cur = cur.parent
    }
    return fallback
}

private fun RuleChecker.indentationOwnerLabel(owner: PsiElement): String = when (owner) {
    is KtNamedFunction -> owner.name?.let { " in '$it'" } ?: ""
    is KtProperty -> owner.name?.let { " in '$it'" } ?: ""
    is KtClassInitializer -> " in 'init'"
    else -> ""
}


internal fun RuleChecker.checkGradleTasks(
    pf: ParsedFile,
    emit: (PsiElement, String, String, String, String) -> Unit,
) {
    for (call in PsiTreeUtil.findChildrenOfType(pf.ktFile, KtCallExpression::class.java)) {
        if (call.calleeExpression?.text != "register") continue
        val parent = call.parent as? KtDotQualifiedExpression ?: continue
        if (!parent.receiverExpression.text.endsWith("tasks")) continue
        val body = call.lambdaArguments.firstOrNull()?.getLambdaExpression()?.bodyExpression ?: continue
        if (!body.text.contains("description")) {
            emit(call, "TaskMissingDescription", "WEAK WARNING", "style", "Registered Gradle task is missing a 'description'")
        }
    }
}


private val BROAD_KEEP_RE = Regex("""^-keep\s+(class|interface|enum)\s+(\*\*|\*\.\*|\S+\.\*\*)\s*\{\s*\*;\s*\}""")

fun checkProguardFile(relPath: String, file: File, out: MutableList<Finding>) {
    val lines = runCatching { file.readLines() }.getOrElse { return }
    for ((idx, raw) in lines.withIndex()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) continue
        if (BROAD_KEEP_RE.matches(line) ||
            (line.startsWith("-keep ") && line.contains("**") && line.contains("{ *; }") && !line.contains("@"))
        ) {
            out.add(
                Finding(
                    rule = "ExpensiveKeepRuleInspection",
                    severity = "WARNING",
                    category = "warning",
                    file = relPath,
                    line = idx + 1,
                    message = "Broad ProGuard/R8 keep rule may prevent shrinking: $line",
                )
            )
        }
    }
}
