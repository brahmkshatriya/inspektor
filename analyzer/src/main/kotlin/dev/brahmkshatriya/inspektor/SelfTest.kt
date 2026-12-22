package dev.brahmkshatriya.inspektor

import java.io.File
import java.nio.file.Files

private val REQUIRED_ANALYZER_BASELINE_RULES = listOf(
    "ArrayInDataClass",
    "CanBeVal",
    "ConstPropertyName",
    "ConvertLongToDuration",
    "ConvertTwoComparisonsToRangeCheck",
    "CustomComponentDestructuringMigration",
    "DestructingShortFormNameMismatch",
    "DestructuringDeclaration",
    "EmptyMethod",
    "ExpensiveKeepRuleInspection",
    "HasPlatformType",
    "IfThenToElvis",
    "IntroduceWhenSubject",
    "KDocUnresolvedReference",
    "KotlinNoActualForExpect",
    "KotlinUnreachableCode",
    "KotlinUnusedImport",
    "NullableHashCode",
    "RedundantIf",
    "RedundantSuspendModifier",
    "RemoveExplicitTypeArguments",
    "ReplaceIsEmptyWithIfEmpty",
    "SameReturnValue",
    "TaskMissingDescription",
    "UnnecessaryOptInAnnotation",
    "UnnecessaryVariable",
    "UnusedExpression",
    "UnusedReceiverParameter",
    "UnusedSymbol",
    "UnusedUnaryOperator",
    "UnusedVariable",
    "unused",
    "AndroidLintUseKtx",
)

private val REQUIRED_EXTRA_ANALYZER_RULES = listOf(
    "MaxIndentationDepth",
    "UnnecessaryQualifiedName",
    "AndroidLintFrequentlyChangingValue",
    "SimplifiableCallChain",
    "SimpleRedundantLet",
    "KotlinThrowableNotThrown",
    "EnumValuesSoftDeprecate",
    "ConvertNaNEquality",
    "DuplicateArgumentsInSetOfAndMapOfFunctions",
    "ReplaceSizeZeroCheckWithIsEmpty",
    "ReplaceSizeCheckWithIsNotEmpty",
    "ReplaceNegatedIsEmptyWithIsNotEmpty",
    "KotlinDoubleNegation",
    "RemoveToStringInStringTemplate",
    "ControlFlowWithEmptyBody",
    "IfThenToSafeAccess",
    "CanBePrimaryConstructorProperty",
    "CanBeParameter",
    "FoldInitializerAndIfToElvis",
    "ReplaceManualRangeWithIndicesCalls",
    "SuspiciousCallableReferenceInLambda",
    "SuspiciousImplicitCoroutineScopeReceiverAccess",
    "SameParameterValue",
)

fun runAnalyzerSelfTest(): Boolean {
    val tmp = Files.createTempDirectory("inspektor-selftest").toFile()
    try {
        val mod = File(tmp, "mod")
        File(mod, "build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText(
                """
                kotlin {
                    jvm()
                    iosArm64()
                }
                tasks.register("myCustomTask") {
                    doLast { println("hi") }
                }
                """.trimIndent()
            )
        }
        File(mod, "proguard-rules.pro").writeText("-keep class com.example.** { *; }\n")

        File(mod, "src/commonMain/kotlin/Fixtures.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                @file:OptIn(ExperimentalTime::class)
                package sample

                import kotlinx.coroutines.delay
                import kotlin.math.abs // unused import
                import java.util.Properties
                import foo.CustomColor

                const val badConstName = 42

                data class BytesHolder(val data: ByteArray)

                expect fun missingActualFn(): Int

                /** References [UnknownSymbolInKdoc]. */
                private fun unusedHelper() {}

                private suspend fun redundantSuspendFn(): Int = 1

                internal fun sameRet(): String? = null

                fun String.unusedRecv(): Int = 42

                fun emptyFn() {}

                fun demo(x: String?, unusedParam: Int, list: List<String>, map: Map<String, Int>, pairs: List<Pair<Int, Int>>, target: Int) {
                    val unusedLocal = 10
                    var neverModified = 5
                    println(neverModified)

                    val elvis = if (x != null) x.length else 0
                    val rIf = if (target > 0) true else false
                    val range = if (target >= 1 && target <= 10) 1 else 0
                    val ifEmpty = if (list.isEmpty()) listOf("a") else list

                    val explicit = listOf<String>("a", "b")
                    val hash = x?.hashCode() ?: 0
                    val hashSimple = x.hashCode()
                    val hashFallback = x?.hashCode() ?: 7

                    for ((k, v) in map) {
                        println(k)
                        println(v)
                    }
                    for ((a, b) in pairs) {
                        println(a + b)
                    }
                    for (p in pairs) {
                        println(p.first + p.second)
                    }

                    when {
                        target == 1 && true -> println("one")
                        target == 2 -> println("two")
                    }

                    val uri = Uri.parse("https://example.com")
                    println(elvis + rIf.hashCode() + range + ifEmpty.size + explicit.size + hash + hashSimple + hashFallback + uri.hashCode())
                }

                fun unreachableAndUnused(): Int {
                    1 + 2
                    -1
                    return 0
                    println("dead")
                }

                suspend fun useDuration() {
                    delay(1000L)
                }

                fun unnecessaryVar(a: Int): Int {
                    val tmp = a + 1
                    return tmp
                }

                fun deeplyNested(a: Boolean) {
                    if (a) {
                        if (a) {
                            if (a) {
                                if (a) {
                                    if (a) {
                                        if (a) {
                                            println("level 7")
                                            if (a) {
                                                println("level 8")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                fun wrappedArgsOk(a: Boolean) {
                    if (a) {
                        if (a) {
                            if (a) {
                                if (a) {
                                    println(
                                        listOf(
                                            if (a)
                                                "wrapped"
                                            else
                                                "args",
                                        ).joinToString(
                                            separator = ",",
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                val platformVal = System.getProperty("user.home")

                fun androidx.compose.foundation.lazy.LazyListScope.inlineQualifiedReceiver() {
                    val f: java.io.File? = null
                    val d = kotlin.time.Duration.parse("1s")
                    val p = java.util.Properties()
                    val k = kotlinx.coroutines.CancellationException::class
                    println("${'$'}f ${'$'}d ${'$'}p ${'$'}k")
                }

                @kotlin.concurrent.Volatile
                var inlineAnnotatedVar = 0

                class LocalWidget

                @androidx.annotation.OptIn(ExperimentalTime::class)
                fun validQualifiedDisambiguations(
                    c1: CustomColor,
                    c2: androidx.compose.ui.graphics.CustomColor,
                    w: com.other.LocalWidget,
                ): String {
                    val androidId = android.R.id.content
                    val jStr = java.lang.String.valueOf(androidId)
                    return "${'$'}c1 ${'$'}c2 ${'$'}w ${'$'}jStr"
                }

                annotation class FrequentlyChangingValue
                annotation class Composable

                class FakeScrollState {
                    @get:FrequentlyChangingValue
                    val progress: Float = 0f
                }

                enum class SampleMode { A, B }

                @Composable
                fun extraRuleFixtures(
                    state: FakeScrollState,
                    fraction: Float,
                    limit: Float,
                    offset: Float,
                    totalCount: Int,
                    selectedCount: Int,
                    selection: String?,
                    items: List<String>,
                    pairs: List<Pair<Int, Int>>,
                    flag: Boolean,
                ) {
                    val fcvDirect = state.progress
                    val fcvWith = with(state) { state.progress }
                    LaunchedEffect(state) { println(state.progress) }
                    Layout(content = {}) { _, _ -> println(state.progress) }

                    val underscoreFiltered = pairs.filter { (ext, _) -> ext > 0 }
                    val outOfRange = fraction < 0.01f || fraction > 0.99f
                    val inCountRange = totalCount > 0 && selectedCount >= totalCount
                    val floatOpenNotRange = offset >= 0f || offset <= limit

                    val aliasSel = selection
                    if (aliasSel != null) println(aliasSel)

                    val firstMatch = items.filter { it.isNotEmpty() }.firstOrNull()
                    val redundantLet = items.let { it }
                    IllegalArgumentException("forgotten throw")
                    val allModes = SampleMode.values()
                    val nanCheck = fraction == Float.NaN
                    val dupSet = setOf("a", "b", "a")
                    val emptyCheck = items.size == 0
                    val nonEmptyCheck = items.size > 0
                    val negEmpty = !items.isEmpty()
                    val dblNeg = !!flag
                    val strVal = "${'$'}{totalCount.toString()}"
                    if (flag) {}

                    println(
                        "${'$'}fcvDirect ${'$'}fcvWith ${'$'}underscoreFiltered ${'$'}outOfRange ${'$'}inCountRange " +
                            "${'$'}floatOpenNotRange ${'$'}firstMatch ${'$'}redundantLet ${'$'}allModes ${'$'}nanCheck " +
                            "${'$'}dupSet ${'$'}emptyCheck ${'$'}nonEmptyCheck ${'$'}negEmpty ${'$'}dblNeg ${'$'}strVal"
                    )
                }
                """.trimIndent()
            )
        }
        File(mod, "src/commonMain/kotlin/MoreRulesFixture.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package sample

                import kotlinx.coroutines.coroutineScope
                import kotlinx.coroutines.delay
                import kotlinx.coroutines.launch

                private const val MY_DELAY_MS = 250L

                class MoreProps(
                    ctorVal: Int,
                    private val onlyInInit: Boolean,
                    private val usedInMethod: String,
                ) {
                    var ctorVal: Int = ctorVal

                    init {
                        println(onlyInInit)
                    }

                    fun describe(): String = usedInMethod
                }

                private fun fixedParamHelper(name: String, count: Int): String = "${'$'}name:${'$'}count"

                suspend fun moreRulesDemo(
                    maybe: String?,
                    items: List<String>,
                    excluded: Set<String>,
                    included: Set<String>,
                    key: String,
                ): Boolean {
                    if (maybe != null) {
                        maybe.trim()
                    }
                    val trimmed = maybe?.trim()
                    if (trimmed == null) {
                        return false
                    }
                    for (i in 0 until items.size) {
                        println(items[i])
                    }
                    val fnRef = maybe?.let { it::length }
                    val mode = when {
                        key in excluded -> -1
                        key in included -> 1
                        else -> 0
                    }
                    val (shortItems, longItems) = items.partition { it.length < 3 }
                    delay(MY_DELAY_MS)
                    coroutineScope {
                        awaitEachGesture {
                            launch { delay(10L) }
                        }
                    }
                    println(fixedParamHelper("a", 12) + fixedParamHelper("b", 12) + fnRef + mode + shortItems + longItems)
                    if (trimmed.isEmpty()) return false
                    return true
                }

                private suspend fun awaitEachGesture(block: suspend () -> Unit) = block()
                """.trimIndent()
            )
        }
        File(mod, "src/commonMain/kotlin/UsagePrecisionFixture.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package sample

                data class EntryDto(val id: String, val label: String)
                data class OtherItems(val items: Int = 0)
                data class HolderDto(val items: List<EntryDto>)

                class UsageBox(
                    val usedProp: String,
                    val deadCtorProp: Boolean = false,
                ) {
                    fun selectItem(entry: EntryDto) { println(entry.id) }
                    fun selectItem(id: String) { println(id) }
                    fun String.memberExt(): Int = length
                }

                interface DeadNav {
                    fun deadJump(id: String)
                }

                fun String.onlyRecursive(): Int = if (isEmpty()) 0 else substring(1).onlyRecursive()

                fun exerciseUsage(box: UsageBox, holder: HolderDto) {
                    val deadCtorProp = true
                    val other = UsageBox(usedProp = "ok", deadCtorProp = deadCtorProp)
                    println(other.usedProp)
                    box.selectItem("abc")
                    with(box) { println("hi".memberExt()) }
                    for (entry in holder.items) {
                        println(entry.id)
                    }
                }
                """.trimIndent()
            )
        }
        File(mod, "src/commonMain/kotlin/DelegateUnusedFixture.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package sample

                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.setValue
                import androidx.compose.ui.unit.times
                import foo.component1

                class LazyOnlyHolder {
                    val computed by lazy { 42 }
                }

                fun useLazyHolder(h: LazyOnlyHolder): Int = h.computed
                """.trimIndent()
            )
        }
        File(mod, "src/commonMain/kotlin/DelegateUsedFixture.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package sample

                import androidx.compose.runtime.getValue
                import androidx.compose.runtime.setValue
                import androidx.compose.ui.unit.times

                fun useComposeDelegate(state: Any, scale: Int, size: Int): Int {
                    var value by state
                    value = scale * size
                    return value
                }
                """.trimIndent()
            )
        }
        File(mod, "src/jvmMain/kotlin/Fixtures.jvm.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package sample
                import other.sub.sharedCrossFileHelper
                actual fun missingActualFn(): Int = sharedCrossFileHelper()
                """.trimIndent()
            )
        }
        val modB = File(tmp, "modB")
        File(modB, "src/commonMain/kotlin/Other.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package other.sub
                const val badOtherConst = 1
                internal fun sharedCrossFileHelper(): Int = 7
                """.trimIndent()
            )
        }

        val (_, findings) = analyzeDirectory(tmp)
        val foundRules = findings.map { it.rule }.toSet()
        val allRequired = REQUIRED_ANALYZER_BASELINE_RULES + REQUIRED_EXTRA_ANALYZER_RULES
        val missing = allRequired.filter { it !in foundRules }
        val indentFindings = findings.filter { it.rule == "MaxIndentationDepth" }
        val singleIndentHit = indentFindings.size == 1 && indentFindings[0].message.contains("reaches 8 levels")
        val disabledIndentFindings = analyzeDirectory(tmp, maxIndent = 0).findings
        val disableWorked = disabledIndentFindings.none { it.rule == "MaxIndentationDepth" }

        val fqnFindings = findings.filter { it.rule == "UnnecessaryQualifiedName" }
        val fqnMsgs = fqnFindings.map { it.message }
        val fqnChecksOk = fqnFindings.size == 6 &&
            fqnMsgs.any { it.contains("androidx.compose.foundation.lazy.LazyListScope") } &&
            fqnMsgs.any { it.contains("java.io.File") } &&
            fqnMsgs.any { it.contains("kotlin.time.Duration") } &&
            fqnMsgs.any { it.contains("java.util.Properties") && it.contains("already imported") } &&
            fqnMsgs.any { it.contains("kotlinx.coroutines.CancellationException") } &&
            fqnMsgs.any { it.contains("kotlin.concurrent.Volatile") } &&
            fqnMsgs.none { it.contains("CustomColor") || it.contains("LocalWidget") || it.contains("OptIn") || it.contains("android.R") || it.contains("java.lang.String") }

        val rangeHits = findings.filter { it.rule == "ConvertTwoComparisonsToRangeCheck" }
        val rangeChecksOk = rangeHits.size == 3 &&
            rangeHits.any { it.message.contains("'!in'") }
        val exactCopyOk = findings.any {
            it.rule == "UnnecessaryVariable" && it.message.contains("Variable is same as 'selection'")
        }
        val underscoreDestructOk = findings.any {
            it.rule == "DestructingShortFormNameMismatch" && it.message.contains("(ext, _)")
        }
        val fcvHits = findings.filter { it.rule == "AndroidLintFrequentlyChangingValue" }
        val fcvChecksOk = fcvHits.size == 2
        val hashHits = findings.filter { it.rule == "NullableHashCode" }
        val hashChecksOk = hashHits.size == 1 && hashHits[0].message.contains("x.hashCode()")

        val usageFile = "mod/src/commonMain/kotlin/UsagePrecisionFixture.kt"
        val usageFindings = findings.filter { it.file == usageFile }
        val usagePrecisionOk =
            usageFindings.any { it.rule == "UnusedSymbol" && it.message.contains("deadCtorProp") } &&
            usageFindings.any { it.rule == "UnusedSymbol" && it.message.contains("onlyRecursive") } &&
            usageFindings.any { it.rule == "UnusedSymbol" && it.message.contains("selectItem") } &&
            usageFindings.any { it.rule == "UnusedSymbol" && it.message.contains("deadJump") } &&
            usageFindings.none { it.rule == "UnusedSymbol" && it.message.contains("memberExt") } &&
            usageFindings.none { it.rule == "UnusedSymbol" && it.message.contains("usedProp") } &&
            usageFindings.any { it.rule == "DestructuringDeclaration" }

        val delegateUnusedFile = "mod/src/commonMain/kotlin/DelegateUnusedFixture.kt"
        val delegateUnusedMsgs = findings.filter { it.file == delegateUnusedFile && it.rule == "KotlinUnusedImport" }.map { it.message }
        val delegateUsedFile = "mod/src/commonMain/kotlin/DelegateUsedFixture.kt"
        val delegateUsedUnused = findings.filter { it.file == delegateUsedFile && it.rule == "KotlinUnusedImport" }
        val delegateImportsOk =
            delegateUnusedMsgs.any { it.contains("androidx.compose.runtime.getValue") } &&
            delegateUnusedMsgs.any { it.contains("androidx.compose.runtime.setValue") } &&
            delegateUnusedMsgs.any { it.contains("androidx.compose.ui.unit.times") } &&
            delegateUnusedMsgs.any { it.contains("foo.component1") } &&
            delegateUsedUnused.isEmpty()

        val otherRel = "modB/src/commonMain/kotlin/Other.kt"
        val fileScoped = analyzeDirectory(tmp, scope = AnalysisScope(files = setOf(otherRel)))
        val fileScopeOk = fileScoped.filesChecked == 1 &&
            fileScoped.findings.isNotEmpty() &&
            fileScoped.findings.all { it.file == otherRel } &&
            fileScoped.findings.none { it.rule == "UnusedSymbol" && it.message.contains("sharedCrossFileHelper") }

        val modScoped = analyzeDirectory(tmp, scope = AnalysisScope(modules = setOf("modB")))
        val modScopeOk = modScoped.findings.isNotEmpty() && modScoped.findings.all { it.file.startsWith("modB/") }

        val pkgScoped = analyzeDirectory(tmp, scope = AnalysisScope(packages = setOf("other")))
        val pkgScopeOk = pkgScoped.findings.isNotEmpty() && pkgScoped.findings.all { it.file == otherRel }

        if (missing.isEmpty() && singleIndentHit && disableWorked && fqnChecksOk &&
            rangeChecksOk && exactCopyOk && underscoreDestructOk && fcvChecksOk &&
            hashChecksOk && usagePrecisionOk && delegateImportsOk && fileScopeOk && modScopeOk && pkgScopeOk
        ) {
            println(
                "ANALYZER SELF-TEST PASSED: ${REQUIRED_ANALYZER_BASELINE_RULES.size}/${REQUIRED_ANALYZER_BASELINE_RULES.size} baseline + ${REQUIRED_EXTRA_ANALYZER_RULES.size} extra rule(s) + file/module/package scoping verified"
            )
            return true
        }
        if (!rangeChecksOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Expected 3 range check hits (incl !in, excl float open), got (${rangeHits.size}): $rangeHits")
        }
        if (!exactCopyOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Missing UnnecessaryVariable exact copy hit")
        }
        if (!underscoreDestructOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Missing DestructingShortFormNameMismatch hit for (ext, _)")
        }
        if (!fcvChecksOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Expected 2 AndroidLintFrequentlyChangingValue hits (excluding LaunchedEffect), got (${fcvHits.size}): $fcvHits")
        }
        if (!hashChecksOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Expected 1 NullableHashCode hit (for x?.hashCode() ?: 0 only), got (${hashHits.size}): $hashHits")
        }
        if (missing.isNotEmpty()) {
            System.err.println("ANALYZER SELF-TEST FAILED! Missing ${missing.size} rule(s): $missing")
            System.err.println("Found rules: ${foundRules.sorted()}")
        }
        if (!singleIndentHit) {
            System.err.println("ANALYZER SELF-TEST FAILED! Expected 1 MaxIndentationDepth hit reaching 8 levels, got: $indentFindings")
        }
        if (!disableWorked) {
            System.err.println("ANALYZER SELF-TEST FAILED! --max-indent 0 did not disable MaxIndentationDepth")
        }
        if (!fqnChecksOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! UnnecessaryQualifiedName checks failed, got (${fqnFindings.size}): $fqnFindings")
        }
        if (!usagePrecisionOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Usage precision checks failed, got: $usageFindings")
        }
        if (!delegateImportsOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Delegate/operator unused import checks failed: unused=$delegateUnusedMsgs falsePositives=$delegateUsedUnused")
        }
        if (!fileScopeOk || !modScopeOk || !pkgScopeOk) {
            System.err.println("ANALYZER SELF-TEST FAILED! Scope checks failed: file=$fileScopeOk mod=$modScopeOk pkg=$pkgScopeOk")
        }
        return false
    } finally {
        tmp.deleteRecursively()
    }
}
