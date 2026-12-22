package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.cli.FrontendConfigurationKeys
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiComment
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.CoreEnvironmentDeprecation
import org.jetbrains.kotlin.kdoc.psi.impl.KDocLink
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import java.io.File
import java.nio.file.Path
import kotlin.system.exitProcess

const val DEFAULT_MAX_INDENT = 6

data class AnalysisScope(
    val files: Set<String> = emptySet(),
    val modules: Set<String> = emptySet(),
    val packages: Set<String> = emptySet(),
) {
    val isScoped: Boolean get() = files.isNotEmpty() || modules.isNotEmpty() || packages.isNotEmpty()

    fun matchesPath(relPath: String): Boolean {
        if (files.isEmpty()) return true
        return files.any { f -> relPath == f || relPath.startsWith("$f/") }
    }

    fun matchesModule(module: String, relPath: String): Boolean {
        if (modules.isEmpty()) return true
        return modules.any { m ->
            if (m.isEmpty()) {
                module.isEmpty() && (!relPath.contains('/') || relPath.startsWith("src/"))
            } else {
                module == m || relPath == m || relPath.startsWith("$m/")
            }
        }
    }

    fun matchesPackage(pkg: String): Boolean {
        if (packages.isEmpty()) return true
        return packages.any { p -> pkg == p || pkg.startsWith("$p.") }
    }

    fun matchesFile(pf: ParsedFile): Boolean {
        if (!matchesPath(pf.relPath)) return false
        if (!matchesModule(pf.module, pf.relPath)) return false
        if (!matchesPackage(pf.ktFile.packageFqName.asString())) return false
        return true
    }

    fun matchesNonKotlinFile(relPath: String): Boolean {
        if (packages.isNotEmpty()) return false
        if (!matchesPath(relPath)) return false
        val inferredMod = relPath.substringBeforeLast('/', "")
        return matchesModule(inferredMod, relPath)
    }
}

fun normalizeScopePath(raw: String, repoRoot: File): String {
    val trimmed = raw.trim().replace('\\', '/')
    val f = File(trimmed)
    val rel = if (f.isAbsolute) {
        runCatching { repoRoot.toPath().relativize(f.canonicalFile.toPath()).toString() }.getOrDefault(trimmed)
    } else {
        trimmed
    }
    return rel.replace('\\', '/').removePrefix("./").trimEnd('/')
}

fun normalizeScopeModule(raw: String): String {
    val trimmed = raw.trim().replace('\\', '/')
    if (trimmed.isEmpty() || trimmed == ":" || trimmed == ".") return ""
    return trimmed.removePrefix(":").replace(':', '/').removePrefix("./").trim('/')
}

fun normalizeScopePackage(raw: String): String =
    raw.trim().removeSuffix(".*").trimEnd('.')

data class Finding(
    val rule: String,
    val severity: String,
    val category: String,
    val file: String,
    val line: Int,
    val message: String,
)

data class ExpectDecl(
    val module: String,
    val sourceSet: String,
    val pkg: String,
    val name: String,
    val relPath: String,
    val line: Int,
    val suppressed: Boolean,
    val requiredTargets: Set<String> = emptySet(),
)

data class KmpModel(
    val dirToTargets: Map<String, Set<String>>,
    val dirToModule: Map<String, String>,
    val moduleTargets: Map<String, Set<String>>,
    val moduleKinds: Map<String, String> = emptyMap(),
) {
    fun lookup(relPath: String): Pair<String, Set<String>>? {
        var bestDir = ""
        for (dir in dirToTargets.keys) {
            if ((relPath.startsWith("$dir/") || relPath == dir) && dir.length > bestDir.length) {
                bestDir = dir
            }
        }
        if (bestDir.isEmpty()) return null
        val mod = dirToModule[bestDir] ?: ""
        val targets = dirToTargets[bestDir] ?: return null
        return mod to targets
    }
}

class ParsedFile(
    val relPath: String,
    val file: File,
    val ktFile: KtFile,
    val lineStarts: IntArray,
    val isScript: Boolean,
    val isTest: Boolean,
    val module: String,
    val sourceSet: String,
    val fileTargets: Set<String> = emptySet(),
) {
    fun lineOf(offset: Int): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= offset) lo = mid + 1 else hi = mid - 1
        }
        return (hi + 1).coerceAtLeast(1)
    }

    fun lineOf(el: PsiElement): Int = lineOf(el.textRange.startOffset)

    fun lineStartOffset(offset: Int): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineStarts[mid] <= offset) lo = mid + 1 else hi = mid - 1
        }
        return lineStarts[hi.coerceAtLeast(0)]
    }

    fun isFirstNonWsOnLine(el: PsiElement): Boolean {
        val start = el.textRange.startOffset
        val lineStart = lineStartOffset(start)
        val text = ktFile.text
        for (i in lineStart until start) {
            val c = text[i]
            if (c != ' ' && c != '\t') return false
        }
        return true
    }

    fun indentLevelOf(el: PsiElement): Int {
        val lineStart = lineStartOffset(el.textRange.startOffset)
        val text = ktFile.text
        var tabs = 0
        var spaces = 0
        var i = lineStart
        while (i < text.length) {
            when (text[i]) {
                '\t' -> tabs++
                ' ' -> spaces++
                else -> break
            }
            i++
        }
        return tabs + (spaces / 4)
    }
}

class RepoIndex(val classpath: ClasspathIndex = ClasspathIndex()) {
    val allDeclaredNames = HashSet<String>()
    val declaredFunctions = HashSet<String>()
    val topLevelFunctions = HashSet<String>()
    val nonExtensionTopLevelSymbols = HashSet<String>()
    val nonExtensionTopLevelByPkg = HashMap<String, HashSet<String>>()
    val packageDeclaredNames = HashMap<String, HashSet<String>>()
    val importedPackages = HashSet<String>()
    val importedSymbolsByPkg = HashMap<String, HashSet<String>>()
    val suspendFunctions = HashSet<String>()
    val dataClassParams = HashMap<String, List<String>>() // simple class name -> param names
    val dataClassParamsByFqn = HashMap<String, List<String>>()
    val allReferencedNames = HashMap<String, Int>()
    val xmlAndProguardText = StringBuilder()
    val kotlinClassNames = HashSet<String>()
    val manifestOrProguardReferenced = HashSet<String>()
    val fileLocalRefCounts = HashMap<String, HashMap<String, Int>>()
    val expectOrActualNames = HashSet<String>()
    val expectDecls = ArrayList<ExpectDecl>()
    // (module, pkg, name) -> set of sourceSets defining actual (fallback mode)
    val actualSourceSets = HashMap<Triple<String, String, String>, HashSet<String>>()
    // (module, pkg, name) -> exact Gradle-resolved targets covered by actuals
    val actualTargets = HashMap<Triple<String, String, String>, HashSet<String>>()
    // whether a Gradle-resolved KMP target model was supplied
    var hasKmpModel: Boolean = false
    // module -> "library" | "app" exported by Gradle (publishing / maven-publish plugins)
    val moduleKinds = HashMap<String, String>()
    // module -> set of configured target names parsed from build.gradle.kts (or KMP model)
    val moduleTargets = HashMap<String, Set<String>>()
    // module -> set of sourceSets observed in files
    val moduleSourceSets = HashMap<String, HashSet<String>>()
    // set of known map-valued variable names per file
    val fileMapVars = HashMap<String, HashSet<String>>()
    // enum class simple names declared in the repo
    val enumClassNames = HashSet<String>()
    // members annotated with @FrequentlyChangingValue declared in the repo (`Owner.member` or `member`)
    val frequentlyChangingMembers = HashSet<String>()
    // function simple name -> declared return type text (e.g. "Pair<String, ByteArray>", "List<Foo>")
    val functionReturnTypes = HashMap<String, String>()
    // property simple name -> declared or literal-inferred type text (e.g. "Long", "List<ResAttr>")
    val propertyTypes = HashMap<String, String>()
    // owner-qualified property type: `"OwnerSimple.propName"` -> type text
    val memberPropertyTypes = HashMap<String, String>()
    // owner-qualified function return type: `"OwnerSimple.fnName"` -> return type text
    val memberFunctionReturnTypes = HashMap<String, String>()
    // repo suspend function simple name -> declaring owner class simple names ("" for top-level only)
    val suspendFunctionOwners = HashMap<String, HashSet<String>>()
    // direct supertypes per class/interface/object simple name
    val classSupertypes = HashMap<String, HashSet<String>>()
    // transitive subtypes per class/interface simple name (computed after Pass 1)
    val classSubtypes = HashMap<String, HashSet<String>>()
    // `"BaseSimple.memberName"` pairs overridden by at least one subtype in the repo
    val overriddenMembers = HashSet<String>()
    // function/constructor simple name -> receiver type simple names of its lambda parameter(s)
    val lambdaReceiverTypes = HashMap<String, HashSet<String>>()
    // generic functions returning the result of their lambda parameter (e.g., `fun <VM> appShellViewModel(block: () -> VM): VM`)
    val lambdaReturnFunctions = HashSet<String>()
    // modules containing Gradle Plugin<...> implementations or named gradle-plugin
    val gradlePluginModules = HashSet<String>()
    // `"OwnerSimple.fnName"` (or `".fnName"` for top-level) -> declared overload signatures
    val functionOverloads = HashMap<String, ArrayList<FunctionSig>>()
    // structured call/property/KDoc usage index populated in Pass 2 of buildIndex
    val usageIndex = SymbolUsageIndex()

    fun resolveMemberPropertyType(ownerSimple: String, propName: String): String? {
        memberPropertyTypes["$ownerSimple.$propName"]?.let { return it }
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        classSupertypes[ownerSimple]?.let { queue.addAll(it) }
        while (queue.isNotEmpty()) {
            val sup = queue.removeFirst()
            if (!visited.add(sup)) continue
            memberPropertyTypes["$sup.$propName"]?.let { return it }
            classSupertypes[sup]?.let { queue.addAll(it) }
        }
        return null
    }

    fun resolveMemberReturnType(ownerSimple: String, fnName: String): String? {
        memberFunctionReturnTypes["$ownerSimple.$fnName"]?.let { return it }
        val visited = HashSet<String>()
        val queue = ArrayDeque<String>()
        classSupertypes[ownerSimple]?.let { queue.addAll(it) }
        while (queue.isNotEmpty()) {
            val sup = queue.removeFirst()
            if (!visited.add(sup)) continue
            memberFunctionReturnTypes["$sup.$fnName"]?.let { return it }
            classSupertypes[sup]?.let { queue.addAll(it) }
        }
        return null
    }

    fun isSubtypeOrSame(candidate: String, base: String): Boolean {
        if (candidate == base) return true
        return candidate in (classSubtypes[base] ?: emptySet())
    }

    fun isLibraryModule(module: String): Boolean {
        val kind = moduleKinds[module]
        if (kind != null) return kind == "library"
        return false
    }

    fun recordRef(relPath: String, name: String) {
        if (name.isEmpty()) return
        allReferencedNames[name] = (allReferencedNames[name] ?: 0) + 1
        val local = fileLocalRefCounts.getOrPut(relPath) { HashMap() }
        local[name] = (local[name] ?: 0) + 1
    }

    fun globalRefCount(name: String): Int = allReferencedNames[name] ?: 0
    fun fileRefCount(relPath: String, name: String): Int = fileLocalRefCounts[relPath]?.get(name) ?: 0
}

private val SKIP_DIRS = setOf(
    "build", ".gradle", ".git", ".kotlin", ".idea", "node_modules", "generated", "compose-resources"
)

private val SRC_SET_RE = Regex("""^(?:(.+)/)?src/([^/]+)/kotlin/.*$""")

fun extractModuleAndSourceSet(relPath: String): Pair<String, String> {
    val m = SRC_SET_RE.matchEntire(relPath) ?: return "" to ""
    return m.groupValues[1] to m.groupValues[2]
}

fun computeLineStarts(text: String): IntArray {
    val starts = ArrayList<Int>(text.length / 32 + 16)
    starts.add(0)
    for (i in text.indices) {
        if (text[i] == '\n') starts.add(i + 1)
    }
    return starts.toIntArray()
}

fun isSuppressed(el: PsiElement, ruleId: String): Boolean {
    val candidates = HashSet<String>()
    val rLower = ruleId.lowercase()
    candidates.add(rLower)
    if (rLower == "unusedsymbol" || rLower == "unused" || rLower == "unusedreceiverparameter" || rLower == "unusedvariable") {
        candidates.add("unused")
        candidates.add("unused_parameter")
        candidates.add("unused_variable")
        candidates.add("unused_declaration")
    }
    if (rLower == "kotlinunusedimport") candidates.add("unused_import")
    if (rLower == "kotlinnoactualforexpect") candidates.add("expect_actual_classifiers_are_in_beta_warning")
    if (rLower == "redundantif") candidates.add("redundantif")
    if (rLower == "redundantsuspendmodifier") candidates.add("redundantsuspendmodifier")
    if (rLower == "canbeval") candidates.add("canbeval")
    if (rLower == "unnecessaryoptinannotation") candidates.add("unnecessary_opt_in_annotation")
    if (rLower == "maxindentationdepth") candidates.add("max_indentation_depth")

    var cur: PsiElement? = el
    while (cur != null) {
        if (cur is KtAnnotated) {
            for (ann in cur.annotationEntries) {
                val shortName = ann.shortName?.asString() ?: continue
                if (shortName == "Suppress" || shortName == "SuppressWarnings") {
                    val txt = ann.valueArgumentList?.text?.lowercase() ?: ""
                    if (candidates.any { txt.contains("\"$it\"") || txt.contains("'$it'") }) {
                        return true
                    }
                    if (txt.contains("\"all\"") || txt.contains("\"warnings\"")) return true
                }
            }
        }
        if (cur is KtFile) {
            for (ann in cur.fileAnnotationList?.annotationEntries.orEmpty()) {
                val shortName = ann.shortName?.asString() ?: continue
                if (shortName == "Suppress" || shortName == "SuppressWarnings") {
                    val txt = ann.valueArgumentList?.text?.lowercase() ?: ""
                    if (candidates.any { txt.contains("\"$it\"") }) return true
                }
            }
        }
        var prev = cur.prevSibling
        var steps = 0
        while (prev != null && steps < 4) {
            if (prev is PsiComment) {
                val ct = prev.text.lowercase()
                if (ct.contains("noinspection") && candidates.any { ct.contains(it) }) return true
            } else if (prev.text.isNotBlank()) {
                break
            }
            prev = prev.prevSibling
            steps++
        }
        cur = cur.parent
    }
    return false
}

private fun scanFiles(root: File, predicate: (File) -> Boolean): List<File> {
    val result = ArrayList<File>()
    fun walk(dir: File) {
        val children = dir.listFiles() ?: return
        for (c in children) {
            if (c.isDirectory) {
                if (c.name in SKIP_DIRS) continue
                walk(c)
            } else if (c.isFile && predicate(c)) {
                result.add(c)
            }
        }
    }
    walk(root)
    return result.sortedBy { it.path }
}

private fun parseModuleTargets(repoRoot: File): Map<String, Set<String>> {
    val out = HashMap<String, Set<String>>()
    val targetPatterns = listOf(
        "jvm" to Regex("""\bjvm\s*(\(|\{|\n|$)"""),
        "android" to Regex("""\b(androidTarget|androidLibrary|android\s*\{)"""),
        "iosArm64" to Regex("""\biosArm64\s*\("""),
        "iosSimulatorArm64" to Regex("""\biosSimulatorArm64\s*\("""),
        "iosX64" to Regex("""\biosX64\s*\("""),
        "linuxX64" to Regex("""\blinuxX64\s*\("""),
        "linuxArm64" to Regex("""\blinuxArm64\s*\("""),
        "macosArm64" to Regex("""\bmacosArm64\s*\("""),
        "macosX64" to Regex("""\bmacosX64\s*\("""),
        "mingwX64" to Regex("""\bmingwX64\s*\("""),
        "wasmJs" to Regex("""\bwasmJs\s*(\(|\{)"""),
        "wasmWasi" to Regex("""\bwasmWasi\s*(\(|\{)"""),
        "js" to Regex("""\bjs\s*(\(|\{)"""),
    )
    val buildFiles = scanFiles(repoRoot) { it.name == "build.gradle.kts" }
    val rootPath = repoRoot.toPath()
    for (bf in buildFiles) {
        val relDir = rootPath.relativize(bf.parentFile.toPath()).toString().replace('\\', '/')
        val text = runCatching { bf.readText() }.getOrDefault("")
        val set = HashSet<String>()
        for ((tName, re) in targetPatterns) {
            if (re.containsMatchIn(text)) set.add(tName)
        }
        if (set.isNotEmpty()) out[relDir] = set
    }
    return out
}

fun parseKmpModel(file: File): KmpModel? {
    val text = runCatching { file.readText() }.getOrElse { return null }
    val dirToTargets = HashMap<String, HashSet<String>>()
    val dirToModule = HashMap<String, String>()
    val moduleTargets = HashMap<String, HashSet<String>>()
    val moduleKinds = HashMap<String, String>()

    // Parse simple structured JSON emitted by the inspektor CLI:
    // {"modules": {"<mod>": {"targets": [...], "dir_targets": {"<dir>": [...]}}}, "module_kinds": {"<mod>": "library"|"app"}}
    val modulesStart = text.indexOf("\"modules\"")
    val kindsStart = text.indexOf("\"module_kinds\"")
    val modBlockRe = Regex("\"([^\"]*)\"\\s*:\\s*\\{\\s*\"targets\"\\s*:\\s*\\[([^\\]]*)\\]\\s*,\\s*\"dir_targets\"\\s*:\\s*\\{([^}]*)\\}\\s*\\}")
    val dirEntryRe = Regex("\"([^\"]+)\"\\s*:\\s*\\[([^\\]]*)\\]")
    val strRe = Regex("\"([^\"]+)\"")

    if (modulesStart >= 0) {
        val modSectionEnd = if (kindsStart > modulesStart) kindsStart else text.length
        val modSection = text.substring(modulesStart, modSectionEnd)
        for (mm in modBlockRe.findAll(modSection)) {
            val mod = mm.groupValues[1]
            val tSet = moduleTargets.getOrPut(mod) { HashSet() }
            for (sm in strRe.findAll(mm.groupValues[2])) tSet.add(sm.groupValues[1])
            for (dm in dirEntryRe.findAll(mm.groupValues[3])) {
                val dir = dm.groupValues[1]
                val dSet = dirToTargets.getOrPut(dir) { HashSet() }
                dirToModule[dir] = mod
                for (sm in strRe.findAll(dm.groupValues[2])) dSet.add(sm.groupValues[1])
            }
        }
    }

    if (kindsStart >= 0) {
        val braceOpen = text.indexOf('{', kindsStart)
        val braceClose = if (braceOpen >= 0) text.indexOf('}', braceOpen) else -1
        if (braceOpen >= 0 && braceClose > braceOpen) {
            val body = text.substring(braceOpen + 1, braceClose)
            val kvRe = Regex("\"([^\"]*)\"\\s*:\\s*\"([^\"]+)\"")
            for (m in kvRe.findAll(body)) {
                moduleKinds[m.groupValues[1]] = m.groupValues[2]
            }
        }
    }

    if (dirToTargets.isEmpty() && moduleKinds.isEmpty()) return null
    return KmpModel(dirToTargets, dirToModule, moduleTargets, moduleKinds)
}

fun buildIndex(
    parsedFiles: List<ParsedFile>,
    repoRoot: File,
    kmpModel: KmpModel? = null,
    classpathIndex: ClasspathIndex = ClasspathIndex(),
): RepoIndex {
    val index = RepoIndex(classpathIndex)
    val identRe = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""")
    if (kmpModel != null) {
        index.moduleKinds.putAll(kmpModel.moduleKinds)
        if (kmpModel.dirToTargets.isNotEmpty()) {
            index.hasKmpModel = true
            index.moduleTargets.putAll(kmpModel.moduleTargets)
        } else {
            index.moduleTargets.putAll(parseModuleTargets(repoRoot))
        }
    } else {
        index.moduleTargets.putAll(parseModuleTargets(repoRoot))
    }

    val configFiles = scanFiles(repoRoot) { f ->
        f.name == "AndroidManifest.xml" ||
            f.extension == "pro" ||
            (f.extension == "xml" && f.path.contains("/res/"))
    }
    val classNameRe = Regex("""\b[A-Z][A-Za-z0-9_]*\b""")
    val xmlOnClickRe = Regex("""android:onClick\s*=\s*"([A-Za-z_][A-Za-z0-9_]*)"""")
    for (cf in configFiles) {
        val text = runCatching { cf.readText() }.getOrDefault("")
        index.xmlAndProguardText.append('\n').append(text)
        if (cf.extension == "pro") {
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                for (m in identRe.findAll(trimmed)) {
                    index.manifestOrProguardReferenced.add(m.value)
                }
            }
        } else {
            for (m in classNameRe.findAll(text)) {
                index.manifestOrProguardReferenced.add(m.value)
            }
            for (m in xmlOnClickRe.findAll(text)) {
                index.manifestOrProguardReferenced.add(m.groupValues[1])
            }
        }
    }

    for (pf in parsedFiles) {
        indexParsedFile(pf, index)
    }

    index.classpath.finalizeOptInMappings()
    finalizeHierarchyAndOverloads(index)
    for (pf in parsedFiles) {
        collectFileUsages(pf, index)
    }
    return index
}

private val SKIPPED_OPT_IN_ANNS = setOf(
    "OptIn", "Suppress", "SuppressWarnings", "Deprecated", "Composable", "RequiresOptIn", "Experimental",
)

private fun hasFrequentlyChangingAnnotation(decl: KtAnnotated): Boolean =
    decl.annotationEntries.any { it.shortName?.asString() == "FrequentlyChangingValue" }

private fun recordDeclOptInAnnotations(index: RepoIndex, decl: KtAnnotated, symName: String) {
    for (ann in decl.annotationEntries) {
        val sn = ann.shortName?.asString() ?: continue
        if (sn !in SKIPPED_OPT_IN_ANNS) {
            index.classpath.registerRepoOptInUsage(sn, symName)
        }
    }
}

private fun recordExpectActual(
    pf: ParsedFile,
    index: RepoIndex,
    decl: KtModifierListOwner,
    pkg: String,
    name: String,
    trackCoverage: Boolean,
) {
    val isExp = decl.hasModifier(KtTokens.EXPECT_KEYWORD)
    val isAct = decl.hasModifier(KtTokens.ACTUAL_KEYWORD)
    if (isExp || isAct) index.expectOrActualNames.add(name)
    val hasTargetInfo = pf.fileTargets.isNotEmpty() || pf.sourceSet.isNotEmpty()
    if (!trackCoverage || !hasTargetInfo) return
    if (isExp && !pf.isTest) {
        index.expectDecls.add(
            ExpectDecl(
                pf.module, pf.sourceSet, pkg, name, pf.relPath, pf.lineOf(decl),
                isSuppressed(decl, "KotlinNoActualForExpect"), pf.fileTargets,
            )
        )
    }
    if (isAct) {
        val key = Triple(pf.module, pkg, name)
        if (pf.sourceSet.isNotEmpty()) index.actualSourceSets.getOrPut(key) { HashSet() }.add(pf.sourceSet)
        if (pf.fileTargets.isNotEmpty()) index.actualTargets.getOrPut(key) { HashSet() }.addAll(pf.fileTargets)
    }
}

private fun isMapTypeText(typeTxt: String): Boolean =
    typeTxt.startsWith("Map<") || typeTxt.startsWith("MutableMap<") ||
        typeTxt.startsWith("HashMap<") || typeTxt.startsWith("LinkedHashMap<")

private fun isMapInitializerText(initTxt: String): Boolean =
    initTxt.startsWith("mapOf") || initTxt.startsWith("mutableMapOf") ||
        initTxt.startsWith("hashMapOf") || initTxt.startsWith("linkedMapOf") ||
        initTxt.contains(".groupBy") || initTxt.contains(".associate")

private fun indexClassOrObject(
    pf: ParsedFile,
    index: RepoIndex,
    pkg: String,
    pkgSet: MutableSet<String>,
    classOrObject: KtClassOrObject,
) {
    val name = classOrObject.name ?: return
    index.allDeclaredNames.add(name)
    if (classOrObject.isTopLevel()) pkgSet.add(name)
    index.kotlinClassNames.add(name)
    val fqn = if (pkg.isEmpty()) name else "$pkg.$name"
    val isOptInMarker = classOrObject.annotationEntries.any {
        val sn = it.shortName?.asString()
        sn == "RequiresOptIn" || sn == "Experimental"
    }
    if (isOptInMarker) index.classpath.registerRepoOptInMarker(fqn, name)
    recordDeclOptInAnnotations(index, classOrObject, name)
    recordExpectActual(pf, index, classOrObject, pkg, name, trackCoverage = true)
    if (classOrObject is KtClass && classOrObject.isEnum()) {
        index.enumClassNames.add(name)
    }
    if (pf.module == "gradle-plugin" || pf.module.endsWith("/gradle-plugin")) {
        index.gradlePluginModules.add(pf.module)
    }
    for (entry in classOrObject.superTypeListEntries) {
        val rawSuper = entry.typeReference?.text?.trim() ?: continue
        if (rawSuper.startsWith("Plugin<") || rawSuper.contains(".Plugin<")) {
            index.gradlePluginModules.add(pf.module)
        }
        val supSimple = rawSuper.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')
        if (supSimple.isNotEmpty() && supSimple != name) {
            index.classSupertypes.getOrPut(name) { HashSet() }.add(supSimple)
        }
    }
    if (classOrObject is KtClass) {
        for (p in classOrObject.primaryConstructorParameters) {
            val pName = p.name ?: continue
            val pType = p.typeReference?.text?.trim() ?: continue
            extractLambdaReceiverType(pType)?.let { recv ->
                index.lambdaReceiverTypes.getOrPut(name) { HashSet() }.add(recv)
            }
            if (p.hasValOrVar()) {
                index.memberPropertyTypes["$name.$pName"] = pType
                index.propertyTypes.putIfAbsent(pName, pType)
                if (p.hasModifier(KtTokens.OVERRIDE_KEYWORD)) {
                    recordOverriddenMemberForSub(index, name, pName)
                }
            }
        }
    }
    if (classOrObject is KtClass && classOrObject.isData()) {
        val params = classOrObject.primaryConstructorParameters.mapNotNull { it.name }
        if (params.isNotEmpty()) {
            index.dataClassParams[name] = params
            index.dataClassParamsByFqn[fqn] = params
        }
    }
}

private fun indexAnonymousObject(index: RepoIndex, obj: KtObjectDeclaration) {
    val supers = obj.superTypeListEntries.mapNotNull { entry ->
        entry.typeReference?.text?.substringBefore('<')?.removeSuffix("?")?.trim()?.substringAfterLast('.')
            ?.takeIf { it.isNotEmpty() }
    }
    if (supers.isEmpty()) return
    for (decl in obj.declarations) {
        val dName = (decl as? KtNamedDeclaration)?.name ?: continue
        if (decl.hasModifier(KtTokens.OVERRIDE_KEYWORD)) {
            for (sup in supers) {
                index.overriddenMembers.add("$sup.$dName")
            }
        }
    }
}

private fun recordOverriddenMemberForSub(index: RepoIndex, subClassName: String, memberName: String) {
    index.overriddenMembers.add("$subClassName.$memberName")
    for (sup in index.classSupertypes[subClassName].orEmpty()) {
        index.overriddenMembers.add("$sup.$memberName")
    }
}

internal fun extractLambdaReceiverType(typeText: String): String? {
    val cleaned = typeText.replace("@Composable", "").replace("suspend", "").trim()
        .removePrefix("(").removeSuffix("?").trim()
    val arrow = cleaned.indexOf("->")
    if (arrow < 0) return null
    val beforeArrow = cleaned.substring(0, arrow).trim()
    val dotParen = beforeArrow.indexOf(".(")
    if (dotParen <= 0) return null
    val rawRecv = beforeArrow.substring(0, dotParen).trim()
    val simple = rawRecv.substringBefore('<').removeSuffix("?").trim().substringAfterLast('.')
    return simple.takeIf { it.isNotEmpty() && it[0].isUpperCase() }
}

private fun indexNamedFunction(
    pf: ParsedFile,
    index: RepoIndex,
    pkg: String,
    pkgSet: MutableSet<String>,
    function: KtNamedFunction,
) {
    val name = function.name ?: return
    index.allDeclaredNames.add(name)
    index.declaredFunctions.add(name)
    recordDeclOptInAnnotations(index, function, name)
    if (hasFrequentlyChangingAnnotation(function)) {
        val owner = PsiTreeUtil.getParentOfType(function, KtClassOrObject::class.java)?.name
        index.frequentlyChangingMembers.add(if (owner != null) "$owner.$name" else name)
    }
    if (function.isTopLevel) {
        pkgSet.add(name)
        index.topLevelFunctions.add(name)
        if (function.receiverTypeReference == null) {
            index.nonExtensionTopLevelSymbols.add(name)
            index.nonExtensionTopLevelByPkg.getOrPut(pkg) { HashSet() }.add(name)
        }
    }
    val ownerCls = if (function.isTopLevel) null else PsiTreeUtil.getParentOfType(function, KtClassOrObject::class.java)
    val ownerName = resolveDeclOwnerName(ownerCls)
    if (function.hasModifier(KtTokens.SUSPEND_KEYWORD)) {
        index.suspendFunctions.add(name)
        val set = index.suspendFunctionOwners.getOrPut(name) { HashSet() }
        if (function.isTopLevel) {
            set.add("")
        } else if (ownerCls is KtObjectDeclaration && ownerCls.isObjectLiteral()) {
            val supers = ownerCls.superTypeListEntries.mapNotNull {
                it.typeReference?.text?.substringBefore('<')?.trim()?.substringAfterLast('.')
            }
            if (supers.isNotEmpty()) set.addAll(supers) else set.add("<anon>")
        } else if (!ownerName.isNullOrEmpty()) {
            set.add(ownerName)
        } else {
            set.add("<local>")
        }
    }
    if (function.hasModifier(KtTokens.OVERRIDE_KEYWORD) && !ownerName.isNullOrEmpty()) {
        recordOverriddenMemberForSub(index, ownerName, name)
    }
    val typeParamNames = function.typeParameters.mapNotNull { it.name }.toSet()
    val retType = function.typeReference?.text?.trim()?.takeIf { it.isNotEmpty() }
    val retSimple = retType?.substringBefore('<')?.removeSuffix("?")?.trim()
    val retIsTypeParam = retSimple != null && retSimple in typeParamNames
    for (vp in function.valueParameters) {
        val vt = vp.typeReference?.text?.trim() ?: continue
        extractLambdaReceiverType(vt)?.let { recv ->
            index.lambdaReceiverTypes.getOrPut(name) { HashSet() }.add(recv)
        }
        if (retIsTypeParam && vt.contains("->")) {
            val lambdaRet = vt.substringAfterLast("->").removeSuffix(")").removeSuffix("?").trim()
            if (lambdaRet == retSimple) {
                index.lambdaReturnFunctions.add(name)
            }
        }
    }
    if (retType != null && !retIsTypeParam) {
        index.functionReturnTypes.putIfAbsent(name, retType)
        if (!ownerName.isNullOrEmpty()) {
            index.memberFunctionReturnTypes.putIfAbsent("$ownerName.$name", retType)
        }
    }
    if (!function.isLocal) {
        val sigKey = "${ownerName ?: ""}.$name"
        index.functionOverloads.getOrPut(sigKey) { ArrayList() }.add(buildFunctionSig(function, pf.relPath))
    }
    recordExpectActual(pf, index, function, pkg, name, trackCoverage = function.isTopLevel)
}

internal fun resolveDeclOwnerName(ownerCls: KtClassOrObject?): String? {
    if (ownerCls == null) return null
    if (ownerCls is KtObjectDeclaration && ownerCls.isCompanion()) {
        return PsiTreeUtil.getParentOfType(ownerCls, KtClassOrObject::class.java)?.name
    }
    return ownerCls.name
}

private fun indexProperty(
    pf: ParsedFile,
    index: RepoIndex,
    pkg: String,
    pkgSet: MutableSet<String>,
    mapVars: MutableSet<String>,
    property: KtProperty,
) {
    val name = property.name ?: return
    index.allDeclaredNames.add(name)
    if (property.isTopLevel) {
        pkgSet.add(name)
        if (property.receiverTypeReference == null) {
            index.nonExtensionTopLevelSymbols.add(name)
            index.nonExtensionTopLevelByPkg.getOrPut(pkg) { HashSet() }.add(name)
        }
    }
    recordDeclOptInAnnotations(index, property, name)
    if (hasFrequentlyChangingAnnotation(property) || property.getter?.let(::hasFrequentlyChangingAnnotation) == true) {
        val owner = PsiTreeUtil.getParentOfType(property, KtClassOrObject::class.java)?.name
        index.frequentlyChangingMembers.add(if (owner != null) "$owner.$name" else name)
    }
    val typeTxt = property.typeReference?.text?.trim() ?: ""
    val initTxt = property.initializer?.text?.trim() ?: ""
    if (!property.isLocal) {
        val ownerCls = if (property.isTopLevel) null else PsiTreeUtil.getParentOfType(property, KtClassOrObject::class.java)
        val ownerName = resolveDeclOwnerName(ownerCls)
        val inferred = typeTxt.ifEmpty { inferSimpleInitializerType(property.initializer) ?: "" }
        if (inferred.isNotEmpty()) {
            index.propertyTypes.putIfAbsent(name, inferred)
            if (!ownerName.isNullOrEmpty()) {
                index.memberPropertyTypes["$ownerName.$name"] = inferred
            }
        }
        if (property.hasModifier(KtTokens.OVERRIDE_KEYWORD) && !ownerName.isNullOrEmpty()) {
            recordOverriddenMemberForSub(index, ownerName, name)
        }
    }
    if (isMapTypeText(typeTxt) || isMapInitializerText(initTxt)) {
        mapVars.add(name)
    }
    recordExpectActual(pf, index, property, pkg, name, trackCoverage = property.isTopLevel)
}

internal fun inferSimpleInitializerType(expr: KtExpression?): String? {
    val unwrapped = when (expr) {
        is KtParenthesizedExpression -> expr.expression
        else -> expr
    } ?: return null
    if (unwrapped is KtConstantExpression) {
        val t = unwrapped.text.trim()
        if (t.endsWith("L") || t.endsWith("l")) return "Long"
        if (t.endsWith("f", ignoreCase = true)) return "Float"
        if (t.contains('.')) return "Double"
        if (t == "true" || t == "false") return "Boolean"
        val digits = t.removePrefix("-").removePrefix("+").replace("_", "")
        if (digits.isNotEmpty() && digits.all { it.isDigit() }) return "Int"
    }
    if (unwrapped is KtPrefixExpression && unwrapped.baseExpression is KtConstantExpression) {
        return inferSimpleInitializerType(unwrapped.baseExpression)
    }
    if (unwrapped is KtBinaryExpression && unwrapped.operationReference.text == "to") {
        return "Pair"
    }
    if (unwrapped is KtCallExpression) {
        val callee = unwrapped.calleeExpression?.text ?: return null
        if (callee == "Pair" || callee == "Triple") return callee
        if (callee == "listOf" || callee == "mutableListOf" || callee == "arrayListOf") {
            val typeArg = unwrapped.typeArgumentList?.arguments?.singleOrNull()?.text?.trim()
            if (!typeArg.isNullOrEmpty()) return "List<$typeArg>"
            val firstArg = unwrapped.valueArguments.firstOrNull()?.getArgumentExpression() as? KtCallExpression
            val elemType = firstArg?.calleeExpression?.text
            if (elemType != null && elemType.firstOrNull()?.isUpperCase() == true) {
                return "List<$elemType>"
            }
        }
        if (callee == "mapOf" || callee == "mutableMapOf" || callee == "hashMapOf" || callee == "linkedMapOf") {
            val typeArgs = unwrapped.typeArgumentList?.text?.trim()
            if (!typeArgs.isNullOrEmpty()) return "Map$typeArgs"
        }
        if (callee.firstOrNull()?.isUpperCase() == true) {
            val typeArgs = unwrapped.typeArgumentList?.text?.trim() ?: ""
            return "$callee$typeArgs"
        }
    }
    return null
}

private fun indexImportDirective(index: RepoIndex, importDirective: KtImportDirective) {
    val fqn = importDirective.importedFqName?.asString() ?: return
    if (fqn.isEmpty()) return
    if (importDirective.isAllUnder) {
        index.importedPackages.add(fqn)
        return
    }
    val segs = fqn.split('.')
    if (segs.size < 2 || segs[0].firstOrNull()?.isLowerCase() != true) return
    val parentPkg = segs.dropLast(1).joinToString(".")
    val last = segs.last()
    if (segs[segs.size - 2].firstOrNull()?.isLowerCase() == true) {
        index.importedPackages.add(parentPkg)
        index.importedSymbolsByPkg.getOrPut(parentPkg) { HashSet() }.add(last)
        return
    }
    val firstUpper = segs.indexOfFirst { it.firstOrNull()?.isUpperCase() == true }
    if (firstUpper >= 2) {
        val lowerPkg = segs.subList(0, firstUpper).joinToString(".")
        index.importedPackages.add(lowerPkg)
        index.importedSymbolsByPkg.getOrPut(lowerPkg) { HashSet() }.add(segs[firstUpper])
    } else if (firstUpper == 1 && segs.size == 3) {
        index.importedPackages.add(parentPkg)
        index.importedSymbolsByPkg.getOrPut(parentPkg) { HashSet() }.add(last)
    }
}

private fun indexParsedFile(pf: ParsedFile, index: RepoIndex) {
    val ktFile = pf.ktFile
    val pkg = ktFile.packageFqName.asString()
    val pkgSet = index.packageDeclaredNames.getOrPut(pkg) { HashSet() }
    if (pf.module.isNotEmpty() && pf.sourceSet.isNotEmpty()) {
        index.moduleSourceSets.getOrPut(pf.module) { HashSet() }.add(pf.sourceSet)
    }
    val mapVars = index.fileMapVars.getOrPut(pf.relPath) { HashSet() }

    ktFile.accept(object : KtTreeVisitorVoid() {
        override fun visitClassOrObject(classOrObject: KtClassOrObject) {
            if (classOrObject is KtObjectDeclaration && classOrObject.isObjectLiteral()) {
                indexAnonymousObject(index, classOrObject)
            } else {
                indexClassOrObject(pf, index, pkg, pkgSet, classOrObject)
            }
            super.visitClassOrObject(classOrObject)
        }

        override fun visitNamedFunction(function: KtNamedFunction) {
            indexNamedFunction(pf, index, pkg, pkgSet, function)
            super.visitNamedFunction(function)
        }

        override fun visitProperty(property: KtProperty) {
            indexProperty(pf, index, pkg, pkgSet, mapVars, property)
            super.visitProperty(property)
        }

        override fun visitParameter(parameter: KtParameter) {
            val name = parameter.name
            val typeTxt = parameter.typeReference?.text ?: ""
            if (name != null && isMapTypeText(typeTxt)) {
                mapVars.add(name)
            }
            super.visitParameter(parameter)
        }

        override fun visitTypeAlias(typeAlias: KtTypeAlias) {
            val name = typeAlias.name
            if (name != null) {
                index.allDeclaredNames.add(name)
                if (typeAlias.isTopLevel()) pkgSet.add(name)
                recordDeclOptInAnnotations(index, typeAlias, name)
            }
            super.visitTypeAlias(typeAlias)
        }

        override fun visitImportDirective(importDirective: KtImportDirective) {
            // Do NOT count import directives as references, but index their package prefixes dynamically.
            indexImportDirective(index, importDirective)
        }

        override fun visitPackageDirective(directive: KtPackageDirective) {
            // Do NOT count package directives as references.
        }

        override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
            if (PsiTreeUtil.getParentOfType(
                    expression,
                    KtImportDirective::class.java,
                    KtPackageDirective::class.java,
                ) == null
            ) {
                index.recordRef(pf.relPath, expression.getReferencedName())
            }
            super.visitSimpleNameExpression(expression)
        }

        override fun visitUserType(type: KtUserType) {
            if (PsiTreeUtil.getParentOfType(
                    type,
                    KtImportDirective::class.java,
                    KtPackageDirective::class.java,
                ) == null
            ) {
                type.referencedName?.let { index.recordRef(pf.relPath, it) }
            }
            super.visitUserType(type)
        }

        override fun visitAnnotationEntry(annotationEntry: KtAnnotationEntry) {
            annotationEntry.shortName?.asString()?.let { index.recordRef(pf.relPath, it) }
            super.visitAnnotationEntry(annotationEntry)
        }

        override fun visitCallableReferenceExpression(expression: KtCallableReferenceExpression) {
            index.recordRef(pf.relPath, expression.callableReference.getReferencedName())
            super.visitCallableReferenceExpression(expression)
        }

        override fun visitElement(element: PsiElement) {
            if (element is KDocLink) {
                val parts = element.getLinkText().split('.').map { it.trim() }.filter { it.isNotEmpty() }
                for (p in parts) index.recordRef(pf.relPath, p)
            }
            super.visitElement(element)
        }
    })
}

fun jsonEscape(s: String): String {
    val sb = StringBuilder(s.length + 16)
    sb.append('"')
    for (ch in s) {
        when (ch) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\b' -> sb.append("\\b")
            '\u000C' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (ch.code < 0x20) {
                sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            } else {
                sb.append(ch)
            }
        }
    }
    sb.append('"')
    return sb.toString()
}

private fun writeJson(outFile: File, filesParsed: Int, filesChecked: Int, findings: List<Finding>) {
    outFile.parentFile?.mkdirs()
    val sb = StringBuilder(findings.size * 180 + 128)
    sb.append("{\n")
    sb.append("  \"files_parsed\": ").append(filesParsed).append(",\n")
    sb.append("  \"files_checked\": ").append(filesChecked).append(",\n")
    sb.append("  \"findings\": [\n")
    for ((i, f) in findings.withIndex()) {
        sb.append("    {")
        sb.append("\"rule\": ").append(jsonEscape(f.rule)).append(", ")
        sb.append("\"severity\": ").append(jsonEscape(f.severity)).append(", ")
        sb.append("\"category\": ").append(jsonEscape(f.category)).append(", ")
        sb.append("\"file\": ").append(jsonEscape(f.file)).append(", ")
        sb.append("\"line\": ").append(f.line).append(", ")
        sb.append("\"message\": ").append(jsonEscape(f.message))
        sb.append("}")
        if (i + 1 < findings.size) sb.append(',')
        sb.append('\n')
    }
    sb.append("  ]\n")
    sb.append("}\n")
    outFile.writeText(sb.toString())
}

data class AnalysisOutput(
    val filesParsed: Int,
    val findings: List<Finding>,
    val classpath: ClasspathIndex,
    val filesChecked: Int = filesParsed,
)

@OptIn(
    CompilerConfiguration.Internals::class,
    CoreEnvironmentDeprecation::class,
    ExperimentalCompilerApi::class,
)
fun analyzeDirectory(
    repoRoot: File,
    kmpModelFile: File? = null,
    classpathFile: File? = null,
    maxIndent: Int = DEFAULT_MAX_INDENT,
    scope: AnalysisScope = AnalysisScope(),
): AnalysisOutput {
    val kmpModel = kmpModelFile?.let { parseKmpModel(it) }
    val cpIndex = buildClasspathIndex(classpathFile)
    val ktFiles = scanFiles(repoRoot) { f -> f.extension == "kt" || f.extension == "kts" }
    val proguardFiles = scanFiles(repoRoot) { f ->
        (f.name.startsWith("proguard") && f.extension == "pro") ||
            f.name == "consumer-rules.pro" ||
            f.name == "consumer-proguard-rules.pro"
    }

    val disposable = Disposer.newDisposable("standalone-kotlin-analyzer")
    val findings = ArrayList<Finding>()
    try {
        val config = CompilerConfiguration()
        config.put(
            FrontendConfigurationKeys.EXTENSIONS_STORAGE,
            CompilerPluginRegistrar.ExtensionStorage(),
        )
        val env = KotlinCoreEnvironment.createForProduction(
            disposable,
            config,
            EnvironmentConfigFiles.JVM_CONFIG_FILES,
        )
        val psiFactory = KtPsiFactory(env.project, false)

        val rootPath: Path = repoRoot.toPath()
        val parsed = ArrayList<ParsedFile>(ktFiles.size)
        for (f in ktFiles) {
            val text = runCatching { f.readText() }.getOrElse { continue }
            val normalized = text.replace("\r\n", "\n").replace("\r", "\n")
            val rel = rootPath.relativize(f.toPath()).toString().replace('\\', '/')
            val ktFile = runCatching { psiFactory.createFile(f.name, normalized) }.getOrNull() ?: continue
            val isScript = f.extension == "kts"
            val isTest = rel.contains("/test/") || rel.contains("Test/") || rel.endsWith("Test.kt") ||
                rel.contains("/commonTest/") || rel.contains("/jvmTest/") || rel.contains("/androidUnitTest/")
            val modAndSourceSet = extractModuleAndSourceSet(rel)
            val rawMod = modAndSourceSet.first
            val ss = modAndSourceSet.second
            val modelHit = kmpModel?.lookup(rel)
            val mod = modelHit?.first ?: rawMod
            val fTargets = modelHit?.second ?: emptySet()
            parsed.add(
                ParsedFile(
                    relPath = rel,
                    file = f,
                    ktFile = ktFile,
                    lineStarts = computeLineStarts(normalized),
                    isScript = isScript,
                    isTest = isTest,
                    module = mod,
                    sourceSet = ss,
                    fileTargets = fTargets,
                )
            )
        }

        val index = buildIndex(parsed, repoRoot, kmpModel, cpIndex)
        val checker = RuleChecker(index, maxIndent)
        var filesChecked = 0
        for (pf in parsed) {
            if (!scope.matchesFile(pf)) continue
            filesChecked++
            checker.checkFile(pf, findings)
        }
        checker.checkExpectActualCoverage(findings, scope)

        for (pro in proguardFiles) {
            val rel = rootPath.relativize(pro.toPath()).toString().replace('\\', '/')
            if (!scope.matchesNonKotlinFile(rel)) continue
            checkProguardFile(rel, pro, findings)
        }

        val deduped = findings.distinctBy { Triple(it.rule, it.file, it.line) to it.message }
            .sortedWith(compareBy({ it.file }, { it.line }, { it.rule }))

        return AnalysisOutput(parsed.size, deduped, cpIndex, filesChecked)
    } finally {
        Disposer.dispose(disposable)
    }
}

fun main(args: Array<String>) {
    if (args.size == 1 && args[0] == "--self-test") {
        val ok = runAnalyzerSelfTest()
        exitProcess(if (ok) 0 else 1)
    }
    var kmpModelFile: File? = null
    var classpathFile: File? = null
    var maxIndent = DEFAULT_MAX_INDENT
    val rawFiles = ArrayList<String>()
    val rawModules = ArrayList<String>()
    val rawPackages = ArrayList<String>()
    val positional = ArrayList<String>()
    var i = 0
    while (i < args.size) {
        when {
            args[i] == "--kmp-model" && i + 1 < args.size -> {
                kmpModelFile = File(args[i + 1]).canonicalFile
                i += 2
            }
            args[i] == "--classpath" && i + 1 < args.size -> {
                classpathFile = File(args[i + 1]).canonicalFile
                i += 2
            }
            args[i] == "--max-indent" && i + 1 < args.size -> {
                maxIndent = args[i + 1].toIntOrNull()?.coerceAtLeast(0) ?: DEFAULT_MAX_INDENT
                i += 2
            }
            args[i] == "--file" && i + 1 < args.size -> {
                rawFiles.add(args[i + 1])
                i += 2
            }
            args[i] == "--files-from" && i + 1 < args.size -> {
                val listFile = File(args[i + 1])
                if (listFile.isFile) {
                    listFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEach(rawFiles::add)
                }
                i += 2
            }
            args[i] == "--module" && i + 1 < args.size -> {
                rawModules.add(args[i + 1])
                i += 2
            }
            args[i] == "--package" && i + 1 < args.size -> {
                rawPackages.add(args[i + 1])
                i += 2
            }
            else -> {
                positional.add(args[i])
                i++
            }
        }
    }
    if (positional.size < 2) {
        System.err.println(
            "Usage: analyzer <repo_path> <output_json_path> [--kmp-model <path>] [--classpath <path>] " +
                "[--max-indent <n>] [--file <path>] [--files-from <path>] [--module <mod>] [--package <pkg>] | analyzer --self-test"
        )
        exitProcess(2)
    }
    val repoRoot = File(positional[0]).canonicalFile
    val outFile = File(positional[1]).canonicalFile
    if (!repoRoot.isDirectory) {
        System.err.println("Not a directory: $repoRoot")
        exitProcess(2)
    }
    val scope = AnalysisScope(
        files = rawFiles.map { normalizeScopePath(it, repoRoot) }.filter { it.isNotEmpty() }.toSet(),
        modules = rawModules.map { normalizeScopeModule(it) }.toSet(),
        packages = rawPackages.map { normalizeScopePackage(it) }.filter { it.isNotEmpty() }.toSet(),
    )
    val out = analyzeDirectory(repoRoot, kmpModelFile, classpathFile, maxIndent, scope)
    writeJson(outFile, out.filesParsed, out.filesChecked, out.findings)
    val cp = out.classpath
    val checkedLabel = if (scope.isScoped) "${out.filesChecked}/${out.filesParsed}" else "${out.filesParsed}"
    println(
        "Analyzed $checkedLabel Kotlin files " +
            "(cp: ${cp.jarsScanned} jars, ${cp.klibsScanned} klibs, ${cp.cacheHits} cache-hits; " +
            "suspend=${cp.suspendFunctions.size}, optIn=${cp.optInMarkerSymbols.size}, " +
            "platform=${cp.javaPlatformMembers.size}, classes=${cp.externalClasses.size}) -> ${out.findings.size} findings"
    )
}
