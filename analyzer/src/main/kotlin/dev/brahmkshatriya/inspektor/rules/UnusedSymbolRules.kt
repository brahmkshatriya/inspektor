package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.kdoc.psi.api.KDoc
import org.jetbrains.kotlin.lexer.KtSingleValueToken
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

internal val OPERATOR_AND_DELEGATE_IMPORTS = setOf(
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

internal fun RuleChecker.hasEntryAnnotation(decl: KtAnnotated): Boolean =
    decl.annotationEntries.any { it.shortName?.asString() in ENTRY_ANNOTATIONS }

internal fun RuleChecker.isInsideInterface(fn: KtNamedFunction): Boolean {
    val parentClass = fn.parent?.parent as? KtClass ?: return false
    return parentClass.isInterface()
}

internal fun RuleChecker.implementsGradlePlugin(decl: KtClassOrObject): Boolean =
    decl.superTypeListEntries.any { entry ->
        val t = entry.typeReference?.text?.trim() ?: ""
        t.startsWith("Plugin<") || t.contains(".Plugin<")
    }

internal fun RuleChecker.extendsAndroidComponent(decl: KtClassOrObject): Boolean =
    decl.superTypeListEntries.any { entry ->
        val raw = entry.typeReference?.text?.substringBefore('<')?.trim()?.substringAfterLast('.') ?: ""
        raw in ANDROID_COMPONENT_SUPERTYPES
    }


internal fun RuleChecker.checkUnusedImports(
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

private fun RuleChecker.collectImplicitSyntaxUsage(ktFile: KtFile): FileImplicitSyntaxUsage {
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

internal fun RuleChecker.checkUnusedClassOrObject(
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

private fun RuleChecker.isInsideInterfaceOrSerializableClass(decl: KtDeclaration): Boolean {
    val parentClass = decl.parent?.parent as? KtClass ?: return false
    if (parentClass.isInterface()) return true
    if (parentClass.annotationEntries.any { it.shortName?.asString() == "Serializable" }) return true
    return false
}

internal fun RuleChecker.checkUnusedFunction(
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

internal fun RuleChecker.checkUnusedProperty(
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

internal fun RuleChecker.checkUnusedParameters(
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

internal fun RuleChecker.checkUnusedReceiver(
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

internal fun RuleChecker.checkEmptyMethod(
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

internal fun RuleChecker.checkSameReturnValue(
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


internal fun RuleChecker.unwrapBlockSingle(expr: KtExpression): String? =
    if (expr is KtBlockExpression) {
        if (expr.statements.size == 1) expr.statements[0].text.trim() else null
    } else {
        expr.text.trim()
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

internal fun unwrapParensDeep(expr: KtExpression?): KtExpression? {
    var cur = expr
    while (cur is KtParenthesizedExpression) {
        cur = cur.expression
    }
    return cur
}
