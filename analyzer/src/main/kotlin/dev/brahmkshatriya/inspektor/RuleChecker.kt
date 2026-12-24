package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.psi.*

// Inline scope/collection lambdas that preserve the enclosing suspend context
internal val INLINE_TRANSPARENT_LAMBDAS = setOf(
    "let", "run", "also", "apply", "with", "use", "repeat", "synchronized",
    "withLock", "withPermit", "forEach", "forEachIndexed", "map", "mapNotNull",
    "flatMap", "filter", "filterNot", "any", "all", "none", "first", "firstOrNull",
    "find", "fold", "reduce", "sumOf", "buildList", "buildSet", "buildMap", "buildString",
    "measureTime", "measureTimedValue", "takeIf", "takeUnless", "getOrPut", "getOrElse",
)


// KMP hierarchy mapping: sourceSet -> targets it covers
private val SOURCE_SET_COVERAGE: Map<String, Set<String>> = mapOf(
    "commonMain" to emptySet(),
    "jvmAndroidMain" to setOf("jvm", "android"),
    "desktopMain" to setOf("jvm", "linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64"),
    "desktopNativeMain" to setOf("linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64"),
    "nativeMain" to setOf("linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64", "iosArm64", "iosSimulatorArm64", "iosX64"),
    "appleMain" to setOf("macosArm64", "macosX64", "iosArm64", "iosSimulatorArm64", "iosX64"),
    "iosMain" to setOf("iosArm64", "iosSimulatorArm64", "iosX64"),
    "macosMain" to setOf("macosArm64", "macosX64"),
    "linuxMain" to setOf("linuxX64", "linuxArm64"),
    "linuxWindowsMain" to setOf("linuxX64", "linuxArm64", "mingwX64"),
    "mingwMain" to setOf("mingwX64"),
    "webMain" to setOf("wasmJs", "js"),
    "socketMain" to setOf("jvm", "linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64", "iosArm64", "iosSimulatorArm64", "iosX64"),
    "nonAndroidMain" to setOf("jvm", "linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64", "iosArm64", "iosSimulatorArm64", "iosX64", "wasmJs", "wasmWasi", "js"),
    "nonJvmMain" to setOf("linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64", "iosArm64", "iosSimulatorArm64", "iosX64", "wasmJs", "wasmWasi", "js"),
    "skiaTargetMain" to setOf("jvm", "linuxX64", "linuxArm64", "macosArm64", "macosX64", "mingwX64", "iosArm64", "iosSimulatorArm64", "iosX64", "wasmJs", "js"),
    "jvmMain" to setOf("jvm"),
    "androidMain" to setOf("android"),
    "iosArm64Main" to setOf("iosArm64"),
    "iosSimulatorArm64Main" to setOf("iosSimulatorArm64"),
    "iosX64Main" to setOf("iosX64"),
    "linuxX64Main" to setOf("linuxX64"),
    "linuxArm64Main" to setOf("linuxArm64"),
    "macosArm64Main" to setOf("macosArm64"),
    "macosX64Main" to setOf("macosX64"),
    "mingwX64Main" to setOf("mingwX64"),
    "wasmJsMain" to setOf("wasmJs"),
    "wasmWasiMain" to setOf("wasmWasi"),
    "jsMain" to setOf("js"),
    "main" to setOf("jvm", "android"),
)

class RuleChecker(
    internal val index: RepoIndex,
    internal val maxIndent: Int = DEFAULT_MAX_INDENT,
) {


    fun checkFile(pf: ParsedFile, out: MutableList<Finding>) {
        val ktFile = pf.ktFile
        val pkg = ktFile.packageFqName.asString()
        val fileTopLevelNames = collectFileTopLevelNames(ktFile)
        val fileImports = ktFile.importDirectives

        val importedNames = HashSet<String>()
        val starImportedPkgs = HashSet<String>()
        for (imp in fileImports) {
            if (imp.isAllUnder) {
                imp.importedFqName?.asString()?.let { starImportedPkgs.add(it) }
            } else {
                val alias = imp.aliasName
                val short = alias ?: imp.importedFqName?.shortName()?.asString()
                if (short != null) importedNames.add(short)
            }
        }

        val filePropertyTypes = HashMap<String, String>()
        for (prop in PsiTreeUtil.findChildrenOfType(ktFile, KtProperty::class.java)) {
            val n = prop.name ?: continue
            val t = prop.typeReference?.text?.trim() ?: continue
            filePropertyTypes[n] = t
        }
        for (param in PsiTreeUtil.findChildrenOfType(ktFile, KtParameter::class.java)) {
            val n = param.name ?: continue
            val t = param.typeReference?.text?.trim() ?: continue
            filePropertyTypes.putIfAbsent(n, t)
        }

        val fileMapVars = index.fileMapVars[pf.relPath] ?: emptySet()
        val frequentlyChangingSimpleNames = HashSet<String>().apply {
            for (k in index.classpath.frequentlyChangingMembers) add(k.substringAfterLast('.'))
            for (k in index.frequentlyChangingMembers) add(k.substringAfterLast('.'))
        }

        fun emit(el: PsiElement, rule: String, severity: String, category: String, msg: String) {
            if (isSuppressed(el, rule)) return
            out.add(Finding(rule, severity, category, pf.relPath, pf.lineOf(el), msg))
        }

        // 1. Unused imports
        if (!pf.isScript) {
            checkUnusedImports(pf, fileImports, ::emit)
        }

        // 2. File-level @file:OptIn(...)
        val fileImportTexts = fileImports.mapNotNull { it.importedFqName?.asString() }
        val fileBodyTokens by lazy { collectScopeTokensForOptIn(ktFile) }
        ktFile.fileAnnotationList?.annotationEntries?.forEach { ann ->
            checkOptInAnnotation(ann, fileBodyTokens, fileImportTexts, ::emit)
        }

        // 3. Gradle script task missing description
        if (pf.relPath.endsWith(".gradle.kts")) {
            checkGradleTasks(pf, ::emit)
        }

        // 3b. Maximum indentation depth
        if (!pf.isScript && maxIndent > 0) {
            checkMaxIndentationDepth(pf, ::emit)
        }

        // 3c. Inline package-qualified references that can be imported
        if (!pf.isScript) {
            checkUnnecessaryQualifiedNames(pf, pkg, fileTopLevelNames, fileImports, starImportedPkgs, ::emit)
        }

        // 3d. File-local constant-argument detection on private functions
        if (!pf.isScript && !pf.isTest) {
            checkSameParameterValueInScope(ktFile, ::emit)
        }

        // 4. PSI traversal
        ktFile.accept(object : KtTreeVisitorVoid() {

            override fun visitAnnotationEntry(annotationEntry: KtAnnotationEntry) {
                if (PsiTreeUtil.getParentOfType(annotationEntry, KtFileAnnotationList::class.java) == null) {
                    val owner = PsiTreeUtil.getParentOfType(
                        annotationEntry,
                        KtNamedFunction::class.java,
                        KtClassOrObject::class.java,
                        KtProperty::class.java,
                    )
                    if (owner != null) {
                        val tokens = collectScopeTokensForOptIn(owner, skipAnnotation = annotationEntry)
                        checkOptInAnnotation(annotationEntry, tokens, fileImportTexts, ::emit)
                    } else {
                        checkOptInAnnotation(annotationEntry, fileBodyTokens, fileImportTexts, ::emit)
                    }
                }
                super.visitAnnotationEntry(annotationEntry)
            }

            override fun visitClass(klass: KtClass) {
                checkArrayInDataClass(klass, ::emit)
                checkUnusedClassOrObject(pf, klass, ::emit)
                checkUnusedPrimaryConstructorProperties(pf, klass, index, ::emit)
                checkCanBePrimaryConstructorProperty(klass, ::emit)
                checkCanBeParameter(klass, ::emit)
                super.visitClass(klass)
            }

            override fun visitObjectDeclaration(declaration: KtObjectDeclaration) {
                if (!declaration.isObjectLiteral() && !declaration.isCompanion()) {
                    checkUnusedClassOrObject(pf, declaration, ::emit)
                }
                super.visitObjectDeclaration(declaration)
            }

            override fun visitNamedFunction(function: KtNamedFunction) {
                checkUnusedFunction(pf, function, ::emit)
                checkUnusedParameters(function, ::emit)
                checkUnusedReceiver(function, pkg, importedNames, starImportedPkgs, ::emit)
                checkEmptyMethod(function, ::emit)
                checkSameReturnValue(function, ::emit)
                checkRedundantSuspend(function, filePropertyTypes, ::emit)
                checkHasPlatformType(function, filePropertyTypes, ::emit)
                super.visitNamedFunction(function)
            }

            override fun visitProperty(property: KtProperty) {
                checkConstPropertyName(property, ::emit)
                checkUnusedProperty(pf, property, ::emit)
                checkRecursivePropertyAccessor(property, ::emit)
                checkHasPlatformTypeProp(property, filePropertyTypes, ::emit)
                checkRemoveExplicitTypeArgsProp(property, ::emit)
                checkSameReturnValuePropertyGetter(property, ::emit)
                super.visitProperty(property)
            }

            override fun visitDestructuringDeclaration(destructuringDeclaration: KtDestructuringDeclaration) {
                checkDestructuring(destructuringDeclaration, filePropertyTypes, fileMapVars, ::emit)
                super.visitDestructuringDeclaration(destructuringDeclaration)
            }

            override fun visitForExpression(expression: KtForExpression) {
                checkForDestructuring(expression, fileMapVars, filePropertyTypes, ::emit)
                checkReplaceManualRangeWithIndicesCalls(expression, ::emit)
                checkEmptyControlFlowBody(expression, expression.body, ::emit)
                super.visitForExpression(expression)
            }

            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                checkNullableHashCodeElvis(expression, ::emit)
                checkStringReferentialEquality(expression, filePropertyTypes, ::emit)
                checkEmptyRange(expression, ::emit)
                checkSelfAssignment(expression, ::emit)
                checkTwoComparisonsToRangeExpanded(expression, filePropertyTypes, index, ::emit)
                checkBigDecimalEquals(expression, filePropertyTypes, ::emit)
                checkNaNEquality(expression, ::emit)
                checkSizeCheckShortcuts(expression, ::emit)
                super.visitBinaryExpression(expression)
            }

            override fun visitLambdaExpression(lambdaExpression: KtLambdaExpression) {
                checkSuspiciousCallableReferenceInLambda(lambdaExpression, ::emit)
                super.visitLambdaExpression(lambdaExpression)
            }

            override fun visitPrefixExpression(expression: KtPrefixExpression) {
                checkPrefixNegations(expression, ::emit)
                super.visitPrefixExpression(expression)
            }

            override fun visitBlockStringTemplateEntry(entry: KtBlockStringTemplateEntry) {
                checkToStringInTemplate(entry, ::emit)
                super.visitBlockStringTemplateEntry(entry)
            }

            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                checkReplacePutWithAssignment(expression, ::emit)
                checkAndroidUseKtx(expression, ::emit)
                checkFrequentlyChangingRead(expression, index, filePropertyTypes, frequentlyChangingSimpleNames, ::emit)
                checkSimplifiableCallChain(expression, ::emit)
                checkSimpleRedundantLet(expression, ::emit)
                checkEnumValuesDeprecated(expression, index, ::emit)
                super.visitDotQualifiedExpression(expression)
            }

            override fun visitSafeQualifiedExpression(expression: KtSafeQualifiedExpression) {
                checkFrequentlyChangingRead(expression, index, filePropertyTypes, frequentlyChangingSimpleNames, ::emit)
                checkSimpleRedundantLet(expression, ::emit)
                super.visitSafeQualifiedExpression(expression)
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                checkCoroutineCalls(expression, ::emit)
                checkSuspiciousImplicitCoroutineScopeReceiverAccess(expression, ::emit)
                checkConvertLongToDuration(expression, filePropertyTypes, ::emit)
                checkRemoveExplicitTypeArgsCall(expression, ::emit)
                checkDuplicateSetOrMapArgs(expression, ::emit)
                super.visitCallExpression(expression)
            }

            override fun visitBlockExpression(expression: KtBlockExpression) {
                checkBlockStatements(pf, expression, ::emit)
                super.visitBlockExpression(expression)
            }

            override fun visitIfExpression(expression: KtIfExpression) {
                checkDeadBranch(expression, ::emit)
                checkRedundantIf(expression, ::emit)
                checkIfThenToElvis(expression, ::emit)
                checkIfThenToSafeAccess(expression, ::emit)
                checkReplaceIsEmptyWithIfEmpty(expression, ::emit)
                checkEmptyControlFlowBody(expression, expression.then, ::emit)
                checkEmptyControlFlowBody(expression, expression.`else`, ::emit)
                super.visitIfExpression(expression)
            }

            override fun visitWhileExpression(expression: KtWhileExpression) {
                if (expression.condition?.text?.trim() == "false") {
                    expression.body?.let {
                        emit(it, "KotlinUnreachableCode", "WARNING", "bug", "Unreachable code inside 'while (false)'")
                    }
                }
                checkEmptyControlFlowBody(expression, expression.body, ::emit)
                super.visitWhileExpression(expression)
            }

            override fun visitWhenExpression(expression: KtWhenExpression) {
                checkIntroduceWhenSubject(expression, ::emit)
                super.visitWhenExpression(expression)
            }

            override fun visitCatchSection(catchClause: KtCatchClause) {
                checkSwallowedCancellation(catchClause, ::emit)
                super.visitCatchSection(catchClause)
            }

            override fun visitElement(element: PsiElement) {
                if (element is KDoc) {
                    checkKDoc(element, pkg, fileTopLevelNames, importedNames, starImportedPkgs, ::emit)
                }
                super.visitElement(element)
            }
        })
    }

    fun checkExpectActualCoverage(out: MutableList<Finding>, scope: AnalysisScope = AnalysisScope()) {
        for (exp in index.expectDecls) {
            if (exp.suppressed) continue
            if (!scope.matchesPath(exp.relPath) ||
                !scope.matchesModule(exp.module, exp.relPath) ||
                !scope.matchesPackage(exp.pkg)
            ) {
                continue
            }
            val requiredTargets: Set<String>
            val covered: Set<String>
            if (index.hasKmpModel) {
                if (exp.requiredTargets.size < 2) continue
                requiredTargets = exp.requiredTargets
                covered = index.actualTargets[Triple(exp.module, exp.pkg, exp.name)] ?: emptySet()
            } else {
                val allTargets = index.moduleTargets[exp.module] ?: continue
                requiredTargets = if (exp.sourceSet == "commonMain") {
                    allTargets
                } else {
                    val subset = SOURCE_SET_COVERAGE[exp.sourceSet] ?: continue
                    allTargets.filter { it in subset }.toSet()
                }
                if (requiredTargets.size < 2) continue
                val actualSets = index.actualSourceSets[Triple(exp.module, exp.pkg, exp.name)] ?: emptySet()
                val cov = HashSet<String>()
                for (ss in actualSets) {
                    cov.addAll(SOURCE_SET_COVERAGE[ss] ?: emptySet())
                    if (ss.endsWith("Main")) cov.add(ss.removeSuffix("Main"))
                }
                covered = cov
            }
            val missing = requiredTargets.filter { it !in covered }.sorted()
            if (missing.isNotEmpty()) {
                out.add(
                    Finding(
                        rule = "KotlinNoActualForExpect",
                        severity = "ERROR",
                        category = "error",
                        file = exp.relPath,
                        line = exp.line,
                        message = "No actual for expect '${exp.name}' in target(s): ${missing.joinToString(", ")}",
                    )
                )
            }
        }
    }

    private fun collectFileTopLevelNames(ktFile: KtFile): Set<String> {
        val names = HashSet<String>()
        for (decl in ktFile.declarations) {
            if (decl is KtNamedDeclaration) decl.name?.let { names.add(it) }
        }
        return names
    }

}
