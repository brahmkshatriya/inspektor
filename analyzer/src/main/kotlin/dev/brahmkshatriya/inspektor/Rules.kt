package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.kdoc.psi.impl.KDocLink
import org.jetbrains.kotlin.lexer.KtSingleValueToken
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import java.io.File

private val ARRAY_TYPES = setOf(
    "Array", "ByteArray", "ShortArray", "IntArray", "LongArray",
    "FloatArray", "DoubleArray", "BooleanArray", "CharArray",
    "UByteArray", "UShortArray", "UIntArray", "ULongArray",
)

private val OPERATOR_AND_DELEGATE_IMPORTS = setOf(
    "getValue", "setValue", "provideDelegate",
    "plus", "minus", "times", "div", "rem",
    "plusAssign", "minusAssign", "timesAssign", "divAssign", "remAssign",
    "get", "set", "contains", "invoke", "iterator",
    "unaryPlus", "unaryMinus", "not", "inc", "dec",
    "rangeTo", "rangeUntil", "compareTo",
    "equals", "hashCode", "toString",
    "component1", "component2", "component3", "component4", "component5",
    "component6", "component7", "component8", "component9", "component10",
    "by",
)

// Pure Kotlin language keywords & special implicit identifiers (external APIs come from ClasspathIndex)
private val KOTLIN_LANG_KEYWORDS = setOf(
    "true", "false", "null", "this", "super", "it", "field", "value",
    "Any", "Unit", "Nothing",
)

private val ENTRY_ANNOTATIONS = setOf(
    "Test", "Before", "BeforeEach", "After", "AfterEach", "BeforeClass", "AfterClass",
    "Preview", "Composable", "Serializable", "Keep", "JsExport", "JsName", "WasmExport", "CName", "Export",
    "JvmStatic", "JvmOverloads", "JvmName", "JvmField", "PublishedApi", "TaskAction",
    "OptIn", "RequiresOptIn", "Suppress", "Deprecated", "Provides", "Binds", "Inject",
    "HiltAndroidApp", "AndroidEntryPoint", "Parcelize", "Entity", "Dao", "Query",
    "Database", "TypeConverter", "Migration", "MainThread", "UiThread", "WorkerThread",
)

private val ANDROID_COMPONENT_SUPERTYPES = setOf(
    "Activity", "ComponentActivity", "AppCompatActivity", "FragmentActivity",
    "Service", "IntentService", "JobIntentService", "TileService", "MediaBrowserServiceCompat",
    "BroadcastReceiver", "ContentProvider", "Application", "Worker", "CoroutineWorker",
)

private val UPPER_SNAKE_RE = Regex("""^_?[A-Z][A-Z0-9_]*$""")
private val IDENT_TOKEN_RE = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")

private val SUSPEND_BUILDER_NAMES = setOf(
    "launch", "async", "withContext", "withTimeout", "withTimeoutOrNull",
    "coroutineScope", "supervisorScope", "runBlocking", "LaunchedEffect",
    "produce", "actor", "flow", "callbackFlow", "channelFlow",
)

// Inline scope/collection lambdas that preserve the enclosing suspend context
internal val INLINE_TRANSPARENT_LAMBDAS = setOf(
    "let", "run", "also", "apply", "with", "use", "repeat", "synchronized",
    "withLock", "withPermit", "forEach", "forEachIndexed", "map", "mapNotNull",
    "flatMap", "filter", "filterNot", "any", "all", "none", "first", "firstOrNull",
    "find", "fold", "reduce", "sumOf", "buildList", "buildSet", "buildMap", "buildString",
    "measureTime", "measureTimedValue", "takeIf", "takeUnless", "getOrPut", "getOrElse",
)

private val CLEANUP_CALL_NAMES = setOf(
    "close", "closeNow", "cancel", "cancelAndJoin", "stop", "shutdown",
    "release", "dispose", "delete", "flush", "cleanup", "closeHostServices",
)

private val COMPOSE_DRAW_LAMBDAS = setOf(
    "drawBehind", "drawWithContent", "drawWithCache", "onDrawBehind",
    "onDrawWithContent", "Canvas", "graphicsLayer",
)

private val REDUNDANT_TYPE_ARG_CALLS = setOf(
    "compareBy", "compareByDescending", "listOf", "mutableListOf",
    "setOf", "mutableSetOf", "mapOf", "mutableMapOf", "arrayOf", "Pair", "Triple",
)

private val EMPTY_FACTORY_CALLS = setOf("emptyList", "emptySet", "emptyMap", "emptySequence", "emptyArray")

private data class QualifiedCandidate(
    val element: PsiElement,
    val qualPkg: String,
    val simpleName: String,
    val targetFqn: String,
    val displayRef: String,
    val fullRefFqn: String,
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
    private val index: RepoIndex,
    private val maxIndent: Int = DEFAULT_MAX_INDENT,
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

    private fun collectKDocScopeNames(kdoc: KDoc): Pair<Set<String>, Set<String>> {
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

    private fun hasEntryAnnotation(decl: KtAnnotated): Boolean =
        decl.annotationEntries.any { it.shortName?.asString() in ENTRY_ANNOTATIONS }

    private fun isInsideInterface(fn: KtNamedFunction): Boolean {
        val parentClass = fn.parent?.parent as? KtClass ?: return false
        return parentClass.isInterface()
    }

    private fun implementsGradlePlugin(decl: KtClassOrObject): Boolean =
        decl.superTypeListEntries.any { entry ->
            val t = entry.typeReference?.text?.trim() ?: ""
            t.startsWith("Plugin<") || t.contains(".Plugin<")
        }

    private fun extendsAndroidComponent(decl: KtClassOrObject): Boolean =
        decl.superTypeListEntries.any { entry ->
            val raw = entry.typeReference?.text?.substringBefore('<')?.trim()?.substringAfterLast('.') ?: ""
            raw in ANDROID_COMPONENT_SUPERTYPES
        }

    private fun checkOptInAnnotation(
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

    private fun checkUnusedImports(
        pf: ParsedFile,
        imports: List<KtImportDirective>,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (imports.isEmpty()) return
        val fileRefCounts = index.fileLocalRefCounts[pf.relPath] ?: emptyMap()
        val kdocAndCodeTokens = HashSet<String>(fileRefCounts.keys)
        for (kdoc in PsiTreeUtil.findChildrenOfType(pf.ktFile, KDoc::class.java)) {
            for (m in IDENT_TOKEN_RE.findAll(kdoc.text)) {
                kdocAndCodeTokens.add(m.value)
            }
        }
        var implicitSyntax: FileImplicitSyntaxUsage? = null
        for (imp in imports) {
            if (imp.isAllUnder) continue
            val alias = imp.aliasName
            val fqn = imp.importedFqName?.asString() ?: ""
            val short = alias ?: imp.importedFqName?.shortName()?.asString() ?: continue
            if (alias == null && fqn.contains("kotlin.coroutines.")) continue
            val explicitlyReferenced = short in kdocAndCodeTokens &&
                !(alias == null && isImportShadowedByClassMember(pf, short, fqn, index))
            if (explicitlyReferenced) continue
            val componentIndex = if (alias == null && short.startsWith("component")) {
                short.removePrefix("component").toIntOrNull()?.takeIf { it > 0 }
            } else {
                null
            }
            if (alias == null && (short in OPERATOR_AND_DELEGATE_IMPORTS || componentIndex != null)) {
                val syntax = implicitSyntax ?: collectImplicitSyntaxUsage(pf.ktFile).also { implicitSyntax = it }
                if (syntax.supports(short, fqn, componentIndex)) continue
            }
            emit(
                imp,
                "KotlinUnusedImport",
                "WARNING",
                "unused",
                "Unused import directive '${fqn.ifEmpty { short }}'",
            )
        }
    }

    private class FileImplicitSyntaxUsage(
        val hasAnyPropertyDelegate: Boolean,
        val hasNonLazyPropertyDelegate: Boolean,
        val hasMutablePropertyDelegate: Boolean,
        val hasIndexedGet: Boolean,
        val hasIndexedSet: Boolean,
        val binaryTokens: Set<KtSingleValueToken>,
        val unaryTokens: Set<KtSingleValueToken>,
        val hasContains: Boolean,
        val hasForLoop: Boolean,
        val hasCall: Boolean,
        val hasWhenSubject: Boolean,
        val hasStringTemplate: Boolean,
        val maxDestructuringEntries: Int,
    ) {
        fun supports(short: String, fqn: String, componentIndex: Int?): Boolean {
            if (componentIndex != null) return maxDestructuringEntries >= componentIndex
            return when (short) {
                "getValue" -> if (fqn == "androidx.compose.runtime.getValue") {
                    hasNonLazyPropertyDelegate
                } else {
                    hasAnyPropertyDelegate
                }
                "setValue" -> hasMutablePropertyDelegate
                "provideDelegate" -> hasAnyPropertyDelegate
                "get" -> hasIndexedGet
                "set" -> hasIndexedSet
                "plus" -> KtTokens.PLUS in binaryTokens || KtTokens.PLUSEQ in binaryTokens
                "minus" -> KtTokens.MINUS in binaryTokens || KtTokens.MINUSEQ in binaryTokens
                "times" -> KtTokens.MUL in binaryTokens || KtTokens.MULTEQ in binaryTokens
                "div" -> KtTokens.DIV in binaryTokens || KtTokens.DIVEQ in binaryTokens
                "rem" -> KtTokens.PERC in binaryTokens || KtTokens.PERCEQ in binaryTokens
                "plusAssign" -> KtTokens.PLUSEQ in binaryTokens
                "minusAssign" -> KtTokens.MINUSEQ in binaryTokens
                "timesAssign" -> KtTokens.MULTEQ in binaryTokens
                "divAssign" -> KtTokens.DIVEQ in binaryTokens
                "remAssign" -> KtTokens.PERCEQ in binaryTokens
                "contains" -> hasContains
                "iterator" -> hasForLoop
                "invoke" -> hasCall
                "unaryPlus" -> KtTokens.PLUS in unaryTokens
                "unaryMinus" -> KtTokens.MINUS in unaryTokens
                "not" -> KtTokens.EXCL in unaryTokens
                "inc" -> KtTokens.PLUSPLUS in unaryTokens
                "dec" -> KtTokens.MINUSMINUS in unaryTokens
                "rangeTo" -> KtTokens.RANGE in binaryTokens
                "rangeUntil" -> KtTokens.RANGE_UNTIL in binaryTokens
                "compareTo" -> KtTokens.LT in binaryTokens || KtTokens.GT in binaryTokens ||
                    KtTokens.LTEQ in binaryTokens || KtTokens.GTEQ in binaryTokens
                "equals" -> KtTokens.EQEQ in binaryTokens || KtTokens.EXCLEQ in binaryTokens || hasWhenSubject
                "toString" -> hasStringTemplate
                "hashCode" -> false
                "by" -> hasAnyPropertyDelegate
                else -> false
            }
        }
    }

    private fun collectImplicitSyntaxUsage(ktFile: KtFile): FileImplicitSyntaxUsage {
        var hasAnyDelegate = false
        var hasNonLazyDelegate = false
        var hasMutableDelegate = false
        var hasIndexedGet = false
        var hasIndexedSet = false
        val binaryTokens = HashSet<KtSingleValueToken>()
        val unaryTokens = HashSet<KtSingleValueToken>()
        var hasContains = false
        var hasForLoop = false
        var hasCall = false
        var hasWhenSubject = false
        var hasStringTemplate = false
        var maxDestructuringEntries = 0

        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitImportDirective(importDirective: KtImportDirective) = Unit
            override fun visitPackageDirective(directive: KtPackageDirective) = Unit

            override fun visitPropertyDelegate(delegate: KtPropertyDelegate) {
                super.visitPropertyDelegate(delegate)
                hasAnyDelegate = true
                val expr = delegate.expression
                val isBareLazy = expr is KtCallExpression && expr.calleeExpression?.text == "lazy"
                if (!isBareLazy) hasNonLazyDelegate = true
                if ((delegate.parent as? KtProperty)?.isVar == true) hasMutableDelegate = true
            }

            override fun visitArrayAccessExpression(expression: KtArrayAccessExpression) {
                super.visitArrayAccessExpression(expression)
                val parent = expression.parent
                val op = if (parent is KtBinaryExpression && parent.left == expression) {
                    parent.operationToken
                } else {
                    null
                }
                val isAssignLhs = op == KtTokens.EQ || op == KtTokens.PLUSEQ || op == KtTokens.MINUSEQ ||
                    op == KtTokens.MULTEQ || op == KtTokens.DIVEQ || op == KtTokens.PERCEQ
                val isIncDec = parent is KtUnaryExpression &&
                    (parent.operationToken == KtTokens.PLUSPLUS || parent.operationToken == KtTokens.MINUSMINUS)
                if (isAssignLhs || isIncDec) hasIndexedSet = true
                if (op != KtTokens.EQ) hasIndexedGet = true
            }

            override fun visitBinaryExpression(expression: KtBinaryExpression) {
                super.visitBinaryExpression(expression)
                val tok = expression.operationToken
                if (tok is KtSingleValueToken) {
                    binaryTokens.add(tok)
                    if (tok == KtTokens.IN_KEYWORD || tok == KtTokens.NOT_IN) hasContains = true
                }
            }

            override fun visitUnaryExpression(expression: KtUnaryExpression) {
                super.visitUnaryExpression(expression)
                val tok = expression.operationToken
                if (tok is KtSingleValueToken) {
                    unaryTokens.add(tok)
                }
            }

            override fun visitWhenConditionInRange(condition: KtWhenConditionInRange) {
                super.visitWhenConditionInRange(condition)
                hasContains = true
            }

            override fun visitWhenExpression(expression: KtWhenExpression) {
                super.visitWhenExpression(expression)
                if (expression.subjectExpression != null) hasWhenSubject = true
            }

            override fun visitForExpression(expression: KtForExpression) {
                super.visitForExpression(expression)
                hasForLoop = true
            }

            override fun visitCallExpression(expression: KtCallExpression) {
                super.visitCallExpression(expression)
                hasCall = true
            }

            override fun visitStringTemplateEntry(entry: KtStringTemplateEntry) {
                super.visitStringTemplateEntry(entry)
                if (entry !is KtLiteralStringTemplateEntry) hasStringTemplate = true
            }

            override fun visitDestructuringDeclaration(destructuringDeclaration: KtDestructuringDeclaration) {
                super.visitDestructuringDeclaration(destructuringDeclaration)
                val count = destructuringDeclaration.entries.size
                if (count > maxDestructuringEntries) maxDestructuringEntries = count
            }
        })

        return FileImplicitSyntaxUsage(
            hasAnyPropertyDelegate = hasAnyDelegate,
            hasNonLazyPropertyDelegate = hasNonLazyDelegate,
            hasMutablePropertyDelegate = hasMutableDelegate,
            hasIndexedGet = hasIndexedGet,
            hasIndexedSet = hasIndexedSet,
            binaryTokens = binaryTokens,
            unaryTokens = unaryTokens,
            hasContains = hasContains,
            hasForLoop = hasForLoop,
            hasCall = hasCall,
            hasWhenSubject = hasWhenSubject,
            hasStringTemplate = hasStringTemplate,
            maxDestructuringEntries = maxDestructuringEntries,
        )
    }

    private fun checkUnusedClassOrObject(
        pf: ParsedFile,
        decl: KtClassOrObject,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        val name = decl.name ?: return
        if (name.startsWith("_") || pf.isTest) return
        if (decl.hasModifier(KtTokens.EXPECT_KEYWORD) || decl.hasModifier(KtTokens.ACTUAL_KEYWORD)) return
        if (decl.hasModifier(KtTokens.OVERRIDE_KEYWORD)) return
        if (hasEntryAnnotation(decl) || implementsGradlePlugin(decl) || extendsAndroidComponent(decl)) return
        if (name in index.manifestOrProguardReferenced) return

        val isPrivate = decl.hasModifier(KtTokens.PRIVATE_KEYWORD)
        val isInternal = decl.hasModifier(KtTokens.INTERNAL_KEYWORD)
        val isAppPublic = !isPrivate && !isInternal && !index.isLibraryModule(pf.module) && decl.isTopLevel()
        if (!isPrivate && !isInternal && !isAppPublic) return

        val refs = if (isPrivate) index.fileRefCount(pf.relPath, name) else index.globalRefCount(name)
        if (refs == 0) {
            val kind = if (decl is KtObjectDeclaration) "Object" else "Class"
            emit(decl.nameIdentifier ?: decl, "UnusedSymbol", "WARNING", "unused", "$kind '$name' is never used")
        }
    }

    private fun isInsideInterfaceOrSerializableClass(decl: KtDeclaration): Boolean {
        val parentClass = decl.parent?.parent as? KtClass ?: return false
        if (parentClass.isInterface()) return true
        if (parentClass.annotationEntries.any { it.shortName?.asString() == "Serializable" }) return true
        return false
    }

    private fun checkUnusedFunction(
        pf: ParsedFile,
        fn: KtNamedFunction,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (fn.isLocal) return
        val name = fn.name ?: return
        if (name == "main" || name.startsWith("_") || pf.isTest || pf.isScript) return
        if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            fn.hasModifier(KtTokens.OPERATOR_KEYWORD) ||
            fn.hasModifier(KtTokens.INFIX_KEYWORD) ||
            fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
            fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            fn.hasModifier(KtTokens.EXTERNAL_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            fn.hasModifier(KtTokens.ACTUAL_KEYWORD)
        ) return
        if (hasEntryAnnotation(fn)) return
        if (name in index.manifestOrProguardReferenced) return

        val isPrivate = fn.hasModifier(KtTokens.PRIVATE_KEYWORD)
        val isInternal = fn.hasModifier(KtTokens.INTERNAL_KEYWORD)
        val isAppDecl = !index.isLibraryModule(pf.module)
        if (!isPrivate && !isInternal && !isAppDecl) return

        val parentClass = fn.parent?.parent as? KtClass
        if (parentClass != null && parentClass.isInterface()) {
            if (!isAppDecl || parentClass.hasModifier(KtTokens.EXPECT_KEYWORD) ||
                parentClass.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
                hasEntryAnnotation(parentClass)
            ) return
            val ifaceName = parentClass.name ?: return
            if ("$ifaceName.$name" in index.overriddenMembers) return
        }

        if (!isFunctionUsed(pf, fn, index)) {
            emit(fn.nameIdentifier ?: fn, "UnusedSymbol", "WARNING", "unused", "Function '$name' is never used")
        }
    }

    private fun checkUnusedProperty(
        pf: ParsedFile,
        prop: KtProperty,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (prop.isLocal) return
        val name = prop.name ?: return
        if (name.startsWith("_") || name == "serialVersionUID" || pf.isTest || pf.isScript) return
        if (prop.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            prop.hasModifier(KtTokens.OPEN_KEYWORD) ||
            prop.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            prop.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            prop.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
            isInsideInterfaceOrSerializableClass(prop)
        ) return
        if (hasEntryAnnotation(prop)) return

        val isPrivate = prop.hasModifier(KtTokens.PRIVATE_KEYWORD)
        val isInternal = prop.hasModifier(KtTokens.INTERNAL_KEYWORD)
        val isAppDecl = !index.isLibraryModule(pf.module)
        if (!isPrivate && !isInternal && !isAppDecl) return

        val ownerCls = if (prop.isTopLevel) null else PsiTreeUtil.getParentOfType(prop, KtClassOrObject::class.java)
        val ownerName = resolveDeclOwnerName(ownerCls)
        val extRecv = prop.receiverTypeReference?.text?.let(::normalizeKnownTypeName)
        val typeText = prop.typeReference?.text?.trim()
        if (!isPropertyUsed(pf, prop, ownerName, extRecv, name, typeText, isPrivate, index)) {
            emit(prop.nameIdentifier ?: prop, "UnusedSymbol", "WARNING", "unused", "Property '$name' is never used")
        }
    }

    private fun checkUnusedParameters(
        fn: KtNamedFunction,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        val body = fn.bodyExpression ?: return
        if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
            fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            fn.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
            fn.hasModifier(KtTokens.EXTERNAL_KEYWORD) ||
            fn.hasModifier(KtTokens.OPERATOR_KEYWORD) ||
            isInsideInterface(fn)
        ) return
        if (fn.name == "main") return
        val params = fn.valueParameters
        if (params.isEmpty()) return

        val used = HashSet<String>()
        body.accept(object : KtTreeVisitorVoid() {
            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (expression.parent is KtValueArgumentName) return
                used.add(expression.getReferencedName())
                super.visitSimpleNameExpression(expression)
            }
        })
        for (p in params) {
            val name = p.name ?: continue
            if (name.startsWith("_")) continue
            if (name !in used) {
                emit(p.nameIdentifier ?: p, "unused", "WARNING", "unused", "Parameter '$name' is never used")
            }
        }
    }

    private fun checkUnusedReceiver(
        fn: KtNamedFunction,
        pkg: String,
        importedNames: Set<String>,
        starImportedPkgs: Set<String>,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        val receiver = fn.receiverTypeReference ?: return
        val body = fn.bodyExpression ?: return
        if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
            fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            fn.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
            fn.hasModifier(KtTokens.OPERATOR_KEYWORD)
        ) return
        val recText = receiver.text.replace("?", "").trim()
        if (recText.endsWith("Scope") ||
            recText == "Modifier" ||
            recText == "DrawScope" ||
            recText.endsWith(".Companion") ||
            recText == "Companion"
        ) return

        val cp = index.classpath
        val knownNames = HashSet<String>()
        for (p in fn.valueParameters) p.name?.let { knownNames.add(it) }
        // Only treat an explicit import as non-receiver if it's known to be a NON-extension top-level symbol or class
        for (impName in importedNames) {
            if (impName in cp.nonExtensionTopLevelSymbols ||
                impName in index.nonExtensionTopLevelSymbols ||
                impName in cp.externalClasses ||
                impName in index.kotlinClassNames
            ) {
                knownNames.add(impName)
            }
        }
        knownNames.addAll(KOTLIN_LANG_KEYWORDS)
        // Enclosing class non-extension declarations
        PsiTreeUtil.getParentOfType(fn, KtClassOrObject::class.java)?.let { cls ->
            for (d in cls.declarations) {
                if (d is KtNamedDeclaration && (d !is KtCallableDeclaration || d.receiverTypeReference == null)) {
                    d.name?.let { knownNames.add(it) }
                }
            }
        }
        // Same-package non-extension top-level declarations
        index.nonExtensionTopLevelByPkg[pkg]?.let { knownNames.addAll(it) }
        for (sp in starImportedPkgs) {
            cp.nonExtensionTopLevelByPkg[sp]?.let { knownNames.addAll(it) }
            index.nonExtensionTopLevelByPkg[sp]?.let { knownNames.addAll(it) }
        }

        var mayUseReceiver = false
        body.accept(object : KtTreeVisitorVoid() {
            override fun visitThisExpression(expression: KtThisExpression) {
                mayUseReceiver = true
            }

            override fun visitProperty(property: KtProperty) {
                property.name?.let { knownNames.add(it) }
                super.visitProperty(property)
            }

            override fun visitParameter(parameter: KtParameter) {
                parameter.name?.let { knownNames.add(it) }
                super.visitParameter(parameter)
            }

            override fun visitDestructuringDeclarationEntry(entry: KtDestructuringDeclarationEntry) {
                entry.name?.let { knownNames.add(it) }
                super.visitDestructuringDeclarationEntry(entry)
            }

            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                if (mayUseReceiver) return
                val parent = expression.parent
                if (parent is KtDotQualifiedExpression && parent.selectorExpression == expression) return
                if (parent is KtSafeQualifiedExpression && parent.selectorExpression == expression) return
                if (parent is KtCallExpression) {
                    val gp = parent.parent
                    if (gp is KtDotQualifiedExpression && gp.selectorExpression == parent) return
                    if (gp is KtSafeQualifiedExpression && gp.selectorExpression == parent) return
                }
                // Skip named argument names (`foo = bar`)
                if (parent is KtValueArgumentName) return
                val n = expression.getReferencedName()
                if (n.isNotEmpty() && n[0].isUpperCase()) return // type/object reference
                if (n !in knownNames && n !in cp.defaultNonExtensionTopLevelSymbols) {
                    mayUseReceiver = true
                }
                super.visitSimpleNameExpression(expression)
            }
        })

        if (!mayUseReceiver) {
            emit(
                receiver,
                "UnusedReceiverParameter",
                "WARNING",
                "unused",
                "Receiver parameter '${receiver.text}' is never used",
            )
        }
    }

    private fun checkEmptyMethod(
        fn: KtNamedFunction,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
            fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            fn.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
            isInsideInterface(fn)
        ) return
        val block = fn.bodyBlockExpression ?: return
        if (block.statements.isEmpty()) {
            if (block.text.contains("//") || block.text.contains("/*")) return
            val name = fn.name ?: return
            emit(fn.nameIdentifier ?: fn, "EmptyMethod", "WARNING", "unused", "Function '$name' has an empty body")
        }
    }

    private fun checkSameReturnValue(
        fn: KtNamedFunction,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (fn.hasModifier(KtTokens.OVERRIDE_KEYWORD) ||
            fn.hasModifier(KtTokens.OPEN_KEYWORD) ||
            fn.hasModifier(KtTokens.ABSTRACT_KEYWORD) ||
            fn.hasModifier(KtTokens.EXPECT_KEYWORD) ||
            fn.hasModifier(KtTokens.ACTUAL_KEYWORD) ||
            isInsideInterface(fn)
        ) return
        val name = fn.name ?: return

        // Case 1: single-expression function returning constant literal or enum entry
        val eqBody = fn.bodyExpression
        if (!fn.hasBlockBody() && eqBody != null) {
            val txt = eqBody.text.trim()
            val isConstLiteral = txt == "null" || txt == "true" || txt == "false"
            val isEnumConst = Regex("""^[A-Z][A-Za-z0-9_]*\.[A-Z][A-Za-z0-9_]*$""").matches(txt)
            if (isConstLiteral || isEnumConst) {
                emit(fn.nameIdentifier ?: fn, "SameReturnValue", "WARNING", "warning", "Function '$name' always returns '$txt'")
                return
            }
        }

        // Case 2: block body with 2+ returns all returning the identical literal
        if (!fn.hasModifier(KtTokens.PRIVATE_KEYWORD) && !fn.hasModifier(KtTokens.INTERNAL_KEYWORD)) return
        val body = fn.bodyBlockExpression ?: return
        val returns = PsiTreeUtil.findChildrenOfType(body, KtReturnExpression::class.java)
            .filter { r ->
                PsiTreeUtil.getParentOfType(r, KtNamedFunction::class.java, KtLambdaExpression::class.java) == fn
            }
        if (returns.size < 2) return
        val exprTexts = returns.mapNotNull { it.returnedExpression?.text?.trim() }
        if (exprTexts.size != returns.size) return
        val first = exprTexts.first()
        val isLiteral = first == "true" || first == "false" || first == "null" ||
            first.startsWith("\"") || first.all { it.isDigit() || it == '-' || it == '.' || it == 'L' || it == 'f' }
        if (isLiteral && exprTexts.all { it == first }) {
            emit(fn.nameIdentifier ?: fn, "SameReturnValue", "WARNING", "warning", "Function '$name' always returns '$first'")
        }
    }

    private fun checkDestructuring(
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

    private fun checkForDestructuring(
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

    private fun checkArrayInDataClass(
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

    private fun checkStringReferentialEquality(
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

    private fun checkEmptyRange(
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

    private fun checkSelfAssignment(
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

    private fun checkRecursivePropertyAccessor(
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

    private fun checkNullableHashCodeElvis(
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

    private fun checkAndroidUseKtx(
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

    private fun isPlatformTypeExpression(expr: KtExpression?, types: Map<String, String>): Boolean {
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

    private fun checkHasPlatformTypeProp(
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

    private fun checkHasPlatformType(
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

    private fun checkRemoveExplicitTypeArgsProp(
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

    private fun checkRemoveExplicitTypeArgsCall(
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

    private fun checkBigDecimalEquals(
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

    private fun checkCoroutineCalls(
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

    private fun isInsideSuspend(el: PsiElement): Boolean {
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

    private fun isInsideNonCancellableOrFinally(el: PsiElement): Boolean {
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

    private fun isAlwaysTerminating(stmt: KtExpression): Boolean {
        if (stmt is KtReturnExpression || stmt is KtThrowExpression ||
            stmt is KtBreakExpression || stmt is KtContinueExpression
        ) return true
        if (stmt is KtCallExpression) {
            val c = stmt.calleeExpression?.text
            if (c == "error" || c == "TODO") return true
        }
        return false
    }

    private fun checkBlockStatements(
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

    private fun checkLocalProperty(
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

    private fun scanLocalVarUsage(name: String, stmts: List<KtExpression>): Pair<Boolean, Boolean> {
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

    private fun isMutatingUsage(expression: KtSimpleNameExpression, parent: PsiElement?): Boolean {
        if (parent is KtBinaryExpression && parent.left == expression) {
            val tok = parent.operationToken
            return tok == KtTokens.EQ || tok == KtTokens.PLUSEQ || tok == KtTokens.MINUSEQ ||
                tok == KtTokens.MULTEQ || tok == KtTokens.DIVEQ || tok == KtTokens.PERCEQ
        }
        return parent is KtUnaryExpression &&
            (parent.operationToken == KtTokens.PLUSPLUS || parent.operationToken == KtTokens.MINUSMINUS)
    }

    private fun isPureUnusedExpression(stmt: KtExpression): Boolean {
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

    private fun checkDeadBranch(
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

    private fun checkSwallowedCancellation(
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

    private fun checkRedundantSuspend(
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

    private fun isSuspendTypedCallable(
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

    private fun checkConvertLongToDuration(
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

    private fun checkReplacePutWithAssignment(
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

    private fun checkConstPropertyName(
        prop: KtProperty,
        emit: (PsiElement, String, String, String, String) -> Unit,
    ) {
        if (!prop.hasModifier(KtTokens.CONST_KEYWORD)) return
        val name = prop.name ?: return
        if (!UPPER_SNAKE_RE.matches(name)) {
            emit(prop.nameIdentifier ?: prop, "ConstPropertyName", "WEAK WARNING", "style", "const val '$name' should use UPPER_SNAKE_CASE")
        }
    }

    private fun checkRedundantIf(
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

    private fun checkIfThenToElvis(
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

    private fun checkReplaceIsEmptyWithIfEmpty(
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

    private fun extractWhenSubjectCandidate(e: KtExpression?): String? {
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

    private fun checkIntroduceWhenSubject(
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

    private fun checkKDoc(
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

    private fun checkMaxIndentationDepth(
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

    private fun findIndentationOwner(el: PsiElement, fallback: KtFile): PsiElement {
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

    private fun indentationOwnerLabel(owner: PsiElement): String = when (owner) {
        is KtNamedFunction -> owner.name?.let { " in '$it'" } ?: ""
        is KtProperty -> owner.name?.let { " in '$it'" } ?: ""
        is KtClassInitializer -> " in 'init'"
        else -> ""
    }

    private fun checkUnnecessaryQualifiedNames(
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

    private fun buildDefaultAutoImportedNames(): Set<String> {
        val cp = index.classpath
        val names = HashSet<String>(cp.defaultImportedClasses.size + cp.defaultImportedTopLevelSymbols.size)
        names.addAll(cp.defaultImportedClasses)
        names.addAll(cp.defaultImportedTopLevelSymbols)
        return names
    }

    private fun isShadowedJavaLangType(simpleName: String): Boolean {
        if (simpleName == "Object") return true
        val cp = index.classpath
        return DEFAULT_IMPORTED_PACKAGES.any { pkg ->
            pkg != "java.lang" && simpleName in (cp.externalClassesByPkg[pkg] ?: emptySet())
        }
    }

    private fun collectQualifiedCandidates(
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

    private fun recordUserType(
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

    private fun isUnqualifiedNameReference(expr: KtNameReferenceExpression): Boolean {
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

    private fun extractUserTypeCandidate(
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

    private fun resolveUserTypeSplit(chain: List<KtUserType>, names: List<String>): Int? {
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

    private fun extractDotExprCandidate(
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

    private fun resolveDotExprSplit(names: List<String>, callIndex: Int): Int? {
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

    private fun matchesKnownPackageSymbol(qualPkg: String, simpleName: String, pkgLen: Int): Boolean {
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

    private fun evaluateQualifiedCandidate(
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

    private fun isSymbolKnownInPkg(pkgName: String, simpleName: String): Boolean {
        val cp = index.classpath
        return simpleName in (index.packageDeclaredNames[pkgName] ?: emptySet()) ||
            simpleName in (cp.externalClassesByPkg[pkgName] ?: emptySet()) ||
            simpleName in (cp.externalTopLevelByPkg[pkgName] ?: emptySet())
    }

    private fun collectEnclosingScopeNames(el: PsiElement): Set<String> {
        val names = HashSet<String>()
        val targetOffset = el.textRange.startOffset
        var cur: PsiElement? = el.parent
        while (cur != null && cur !is KtFile) {
            addEnclosingElementNames(cur, targetOffset, names)
            cur = cur.parent
        }
        return names
    }

    private fun addEnclosingElementNames(cur: PsiElement, targetOffset: Int, out: MutableSet<String>) {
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

    private fun addPrecedingBlockNames(block: KtBlockExpression, targetOffset: Int, out: MutableSet<String>) {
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

    private fun addClassScopeNames(cls: KtClassOrObject, out: MutableSet<String>) {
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

    private fun checkGradleTasks(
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

    private fun unwrapBlockSingle(expr: KtExpression): String? =
        if (expr is KtBlockExpression) {
            if (expr.statements.size == 1) expr.statements[0].text.trim() else null
        } else {
            expr.text.trim()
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
