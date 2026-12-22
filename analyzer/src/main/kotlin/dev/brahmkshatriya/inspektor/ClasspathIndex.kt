package dev.brahmkshatriya.inspektor

import org.jetbrains.kotlin.library.metadata.KlibMetadataProtoBuf
import org.jetbrains.kotlin.metadata.ProtoBuf
import org.jetbrains.kotlin.metadata.builtins.BuiltInsProtoBuf
import org.jetbrains.kotlin.metadata.builtins.readBuiltinsPackageFragment
import org.jetbrains.kotlin.metadata.deserialization.Flags
import org.jetbrains.kotlin.metadata.deserialization.NameResolverImpl
import org.jetbrains.kotlin.metadata.jvm.deserialization.JvmProtoBufUtil
import org.jetbrains.kotlin.protobuf.ExtensionRegistryLite
import org.jetbrains.org.objectweb.asm.AnnotationVisitor
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.FieldVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes
import java.io.File
import java.net.URI
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val CACHE_VERSION = "v9"
private const val FREQUENTLY_CHANGING_DESC = "Landroidx/compose/runtime/annotation/FrequentlyChangingValue;"
private const val KOTLIN_DEPRECATED_DESC = "Lkotlin/Deprecated;"
private const val JAVA_DEPRECATED_DESC = "Ljava/lang/Deprecated;"

// Kotlin language specification default auto-imported packages
internal val DEFAULT_IMPORTED_PACKAGES = setOf(
    "kotlin",
    "kotlin.annotation",
    "kotlin.collections",
    "kotlin.comparisons",
    "kotlin.io",
    "kotlin.ranges",
    "kotlin.sequences",
    "kotlin.text",
    "java.lang",
)

private val NULLABILITY_ANN_SIMPLE_NAMES = setOf(
    "NotNull", "NonNull", "Nonnull", "Nullable", "CheckForNull",
    "RecentlyNonNull", "RecentlyNullable", "NonNullApi", "NonNullFields",
)

private val NULL_MARKED_ANNS = setOf(
    "Lorg/jspecify/annotations/NullMarked;",
    "Landroidx/annotation/NullMarked;",
)

private val IGNORED_ANNOTATION_PREFIXES = listOf(
    "Lkotlin/Metadata;",
    "Lkotlin/jvm/",
    "Lkotlin/Deprecated;",
    "Lkotlin/SinceKotlin;",
    "Lkotlin/PublishedApi;",
    "Lkotlin/ParameterName;",
    "Lkotlin/Suppress;",
    "Lkotlin/OptIn;",
    "Lkotlin/ExtensionFunctionType;",
    "Lkotlin/BuilderInference;",
    "Lkotlin/OverloadResolutionByLambdaReturnType;",
    "Lkotlin/internal/",
    "Lkotlin/annotation/",
    "Ljava/lang/",
    "Lorg/jetbrains/annotations/",
    "Landroidx/annotation/",
    "Landroidx/compose/runtime/Composable;",
    "Landroidx/compose/runtime/Stable;",
    "Landroidx/compose/runtime/Immutable;",
    "Landroidx/compose/runtime/ReadOnlyComposable;",
    "Landroidx/compose/runtime/DisallowComposableCalls;",
    "Landroidx/compose/runtime/internal/",
)

private val OPT_IN_META_DESCRIPTORS = setOf(
    "Lkotlin/RequiresOptIn;",
    "Lkotlin/Experimental;",
)

private val SKIP_JAVA_PLATFORM_METHODS = setOf(
    "<init>", "<clinit>", "toString", "equals", "hashCode", "getClass", "clone",
    "notify", "notifyAll", "wait", "finalize",
)

class ClasspathIndex {
    /** Simple names of suspend functions discovered in dependency JARs & KLIBs. */
    val suspendFunctions = HashSet<String>()

    /** Opt-in marker simple name -> set of symbol simple names requiring that marker. */
    val optInMarkerSymbols = HashMap<String, HashSet<String>>()

    /** All discovered `@RequiresOptIn` marker simple names (across classpath & repo). */
    val knownOptInMarkers = HashSet<String>()

    /** Unannotated Java methods/fields returning reference/array types: `"OwnerSimple.member"`. */
    val javaPlatformMembers = HashSet<String>()

    /** Simple names of external classes, interfaces, enums, objects, and typealiases. */
    val externalClasses = HashSet<String>()

    /** External classes in Kotlin default auto-imported packages (`kotlin.*`, `java.lang`). */
    val defaultImportedClasses = HashSet<String>()

    /** Package FQN -> external class simple names in that package (for star-import & KDoc resolution). */
    val externalClassesByPkg = HashMap<String, HashSet<String>>()

    /** External package FQNs seen on classpath. */
    val externalPackages = HashSet<String>()

    /** Simple names of external top-level functions and properties. */
    val externalTopLevelSymbols = HashSet<String>()

    /** External top-level symbols in Kotlin default auto-imported packages (`kotlin.*`, `java.lang`). */
    val defaultImportedTopLevelSymbols = HashSet<String>()

    /** Package FQN -> external top-level functions & properties in that package (for star-import resolution). */
    val externalTopLevelByPkg = HashMap<String, HashSet<String>>()

    /** Simple names of external NON-extension top-level functions & properties (no receiver). */
    val nonExtensionTopLevelSymbols = HashSet<String>()

    /** Default auto-imported NON-extension top-level functions & properties (for UnusedReceiverParameter). */
    val defaultNonExtensionTopLevelSymbols = HashSet<String>()

    /** Package FQN -> external NON-extension top-level functions & properties. */
    val nonExtensionTopLevelByPkg = HashMap<String, HashSet<String>>()

    /** Members annotated with `@FrequentlyChangingValue` (`OwnerSimple.member` or top-level `member`). */
    val frequentlyChangingMembers = HashSet<String>()

    /** Simple names of external enum classes discovered on classpath. */
    val enumClasses = HashSet<String>()

    /** External class member method arities: `"ClassSimple.methodName#arity"`. */
    val externalClassMemberArities = HashSet<String>()

    var jarsScanned: Int = 0
    var klibsScanned: Int = 0
    var cacheHits: Int = 0

    // Internal staging maps merged after scanning all archives (supports cross-JAR opt-in markers)
    internal val markerDescToSimple = HashMap<String, String>()
    internal val annotatedByDesc = HashMap<String, HashSet<String>>()
    internal val unannotatedMemberNames = HashSet<String>()

    fun registerRepoOptInMarker(fqn: String, simpleName: String) {
        val desc = "L${fqn.replace('.', '/')};"
        markerDescToSimple[desc] = simpleName
        knownOptInMarkers.add(simpleName)
        if (simpleName !in optInMarkerSymbols) {
            optInMarkerSymbols[simpleName] = HashSet()
        }
    }

    fun registerRepoOptInUsage(markerSimpleName: String, symbolName: String) {
        if (markerSimpleName.isNotEmpty() && symbolName.isNotEmpty()) {
            optInMarkerSymbols.getOrPut(markerSimpleName) { HashSet() }.add(symbolName)
        }
    }

    fun finalizeOptInMappings() {
        for ((desc, markerSimple) in markerDescToSimple) {
            knownOptInMarkers.add(markerSimple)
            val set = optInMarkerSymbols.getOrPut(markerSimple) { HashSet() }
            val skipUnannotatedFilter = markerSimple == "UnsafeNumber"
            addFilteredOptInSymbols(set, annotatedByDesc[desc], skipUnannotatedFilter)
            // Also match by simple descriptor fallback if KLIB vs JVM path differed slightly
            addFilteredOptInSymbols(set, annotatedByDesc[markerSimple], skipUnannotatedFilter)
        }
    }

    private fun addFilteredOptInSymbols(
        target: MutableSet<String>,
        raw: Set<String>?,
        skipUnannotatedFilter: Boolean = false,
    ) {
        if (raw == null) return
        for (sym in raw) {
            if (!skipUnannotatedFilter && sym.firstOrNull()?.isLowerCase() == true && sym in unannotatedMemberNames) {
                continue
            }
            target.add(sym)
        }
    }
}

private class ArchiveSummary {
    val suspendFunctions = HashSet<String>()
    val markers = HashMap<String, String>() // desc -> simpleName
    val annotatedBy = HashMap<String, HashSet<String>>() // annDesc -> symbols
    val javaPlatformMembers = HashSet<String>()
    val externalClasses = HashSet<String>()
    val externalClassesByPkg = HashMap<String, HashSet<String>>()
    val externalPackages = HashSet<String>()
    val externalTopLevelSymbols = HashSet<String>()
    val externalTopLevelByPkg = HashMap<String, HashSet<String>>()
    val nonExtensionTopLevelByPkg = HashMap<String, HashSet<String>>()
    val frequentlyChangingMembers = HashSet<String>()
    val enumClasses = HashSet<String>()
    val unannotatedMemberNames = HashSet<String>()
    val externalClassMemberArities = HashSet<String>()
    // Transient per-klib staging for cross-.knm typealias opt-in propagation
    val klibTypeAliasAnns = HashMap<String, HashSet<String>>()
    val klibFnTypeAliasRefs = ArrayList<Pair<String, String>>()

    fun addClass(pkg: String, cls: String) {
        externalClasses.add(cls)
        if (pkg.isNotEmpty()) {
            externalClassesByPkg.getOrPut(pkg) { HashSet() }.add(cls)
        }
    }

    fun addTopLevel(pkg: String, sym: String, isExtension: Boolean = true) {
        externalTopLevelSymbols.add(sym)
        if (pkg.isNotEmpty()) {
            externalTopLevelByPkg.getOrPut(pkg) { HashSet() }.add(sym)
            if (!isExtension) {
                nonExtensionTopLevelByPkg.getOrPut(pkg) { HashSet() }.add(sym)
            }
        }
    }
}

private fun isIgnoredAnnotation(desc: String): Boolean =
    IGNORED_ANNOTATION_PREFIXES.any { desc.startsWith(it) }

private fun cleanKotlinMemberName(raw: String): String? {
    if (raw.isEmpty() || raw.startsWith("access$") || raw == "<clinit>" || raw == "invokeSuspend") return null
    if (raw == "<init>") return "<init>"
    var name = raw
    // Handle synthetic property annotation holders: getFoo$annotations -> foo, isFoo$annotations -> isFoo / foo
    val isAnnotationsHolder = name.endsWith("\$annotations")
    if (isAnnotationsHolder) {
        name = name.removeSuffix("\$annotations")
    }
    // Strip $default, -impl, value-class hash suffixes like foo-VtjQ1oo
    val dollarIdx = name.indexOf('$')
    if (dollarIdx > 0) name = name.substring(0, dollarIdx)
    val dashIdx = name.indexOf('-')
    if (dashIdx > 0) name = name.substring(0, dashIdx)
    if (name.isEmpty()) return null
    if (isAnnotationsHolder && name.startsWith("get") && name.length > 3 && name[3].isUpperCase()) {
        name = name[3].lowercaseChar() + name.substring(4)
    }
    return name
}

private fun propertyNameFromGetter(methodName: String): String? {
    if (methodName.startsWith("get") && methodName.length > 3 && methodName[3].isUpperCase()) {
        return methodName[3].lowercaseChar() + methodName.substring(4)
    }
    if (methodName.startsWith("is") && methodName.length > 2 && methodName[2].isUpperCase()) {
        return methodName
    }
    return null
}

private fun internalNameToSimple(internalName: String): String {
    val afterSlash = internalName.substringAfterLast('/')
    return afterSlash.substringAfterLast('$')
}

private fun internalNameToDotOwner(internalName: String): String {
    val afterSlash = internalName.substringAfterLast('/')
    return afterSlash.replace('$', '.')
}

private fun isReferenceReturn(methodDescriptor: String): Boolean {
    val ret = methodDescriptor.substringAfter(')', "")
    return ret.startsWith("L") || ret.startsWith("[")
}

private fun jvmDescriptorParamCount(methodDescriptor: String): Int {
    val close = methodDescriptor.indexOf(')')
    if (close <= 1 || !methodDescriptor.startsWith('(')) return 0
    var count = 0
    var i = 1
    while (i < close) {
        while (i < close && methodDescriptor[i] == '[') i++
        if (i >= close) break
        if (methodDescriptor[i] == 'L') {
            val semi = methodDescriptor.indexOf(';', i + 1)
            if (semi < 0 || semi >= close) break
            i = semi + 1
        } else {
            i++
        }
        count++
    }
    return count
}

private fun isReferenceField(fieldDescriptor: String): Boolean =
    fieldDescriptor.startsWith("L") || fieldDescriptor.startsWith("[")

private fun isNullabilityAnnotation(desc: String): Boolean {
    val simple = desc.removePrefix("L").removeSuffix(";").substringAfterLast('/').substringAfterLast('$')
    return simple in NULLABILITY_ANN_SIMPLE_NAMES
}

private fun kotlinMetadataAnnotationVisitor(
    onKind: (Int) -> Unit,
    d1: MutableList<String>,
    d2: MutableList<String>,
): AnnotationVisitor = object : AnnotationVisitor(Opcodes.ASM9) {
    override fun visit(name: String?, value: Any?) {
        if (name == "k" && value is Int) onKind(value)
    }

    override fun visitArray(name: String?): AnnotationVisitor? {
        val target = when (name) {
            "d1" -> d1
            "d2" -> d2
            else -> return null
        }
        return stringArrayAnnotationVisitor(target)
    }
}

private fun stringArrayAnnotationVisitor(target: MutableList<String>): AnnotationVisitor =
    object : AnnotationVisitor(Opcodes.ASM9) {
        override fun visit(elemName: String?, value: Any?) {
            if (value is String) target.add(value)
        }
    }

private fun scanClassBytes(bytes: ByteArray, summary: ArchiveSummary) {
    val reader = runCatching { ClassReader(bytes) }.getOrNull() ?: return
    var internalName = ""
    var isPublicClass = false
    var isEnumClass = false
    var isKotlinClass = false
    var isNullMarked = false
    var isFacadeKt = false
    var isOptInMarker = false
    var ktMetadataKind = 0
    val ktMetaD1 = ArrayList<String>()
    val ktMetaD2 = ArrayList<String>()
    val classAnnotations = ArrayList<String>()

    data class MethodInfo(
        val name: String,
        val desc: String,
        val access: Int,
        val annotations: MutableList<String> = ArrayList(),
        var isDeprecated: Boolean = false,
    )
    data class FieldInfo(
        val name: String,
        val desc: String,
        val access: Int,
        val annotations: MutableList<String> = ArrayList(),
    )

    val methods = ArrayList<MethodInfo>()
    val fields = ArrayList<FieldInfo>()

    val visitor = object : ClassVisitor(Opcodes.ASM9) {
        override fun visit(
            version: Int,
            access: Int,
            name: String,
            signature: String?,
            superName: String?,
            interfaces: Array<out String>?,
        ) {
            internalName = name
            isPublicClass = (access and Opcodes.ACC_PUBLIC) != 0
            isEnumClass = (access and Opcodes.ACC_ENUM) != 0
            val simple = name.substringAfterLast('/')
            isFacadeKt = simple.endsWith("Kt") && !simple.contains('$')
        }

        override fun visitAnnotation(descriptor: String, visible: Boolean): AnnotationVisitor? {
            if (descriptor == "Lkotlin/Metadata;") {
                isKotlinClass = true
                return kotlinMetadataAnnotationVisitor(
                    onKind = { ktMetadataKind = it },
                    d1 = ktMetaD1,
                    d2 = ktMetaD2,
                )
            } else if (descriptor in NULL_MARKED_ANNS) {
                isNullMarked = true
            } else if (descriptor in OPT_IN_META_DESCRIPTORS) {
                isOptInMarker = true
            } else if (!isIgnoredAnnotation(descriptor)) {
                classAnnotations.add(descriptor)
            }
            return null
        }

        override fun visitMethod(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            exceptions: Array<out String>?,
        ): MethodVisitor? {
            val info = MethodInfo(name, descriptor, access)
            methods.add(info)
            return object : MethodVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(annDesc: String, visible: Boolean): AnnotationVisitor? {
                    if (annDesc == KOTLIN_DEPRECATED_DESC || annDesc == JAVA_DEPRECATED_DESC) {
                        info.isDeprecated = true
                    }
                    if (isNullabilityAnnotation(annDesc) || !isIgnoredAnnotation(annDesc)) {
                        info.annotations.add(annDesc)
                    }
                    return null
                }
            }
        }

        override fun visitField(
            access: Int,
            name: String,
            descriptor: String,
            signature: String?,
            value: Any?,
        ): FieldVisitor? {
            val info = FieldInfo(name, descriptor, access)
            fields.add(info)
            return object : FieldVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(annDesc: String, visible: Boolean): AnnotationVisitor? {
                    if (isNullabilityAnnotation(annDesc) || !isIgnoredAnnotation(annDesc)) {
                        info.annotations.add(annDesc)
                    }
                    return null
                }
            }
        }
    }

    runCatching {
        reader.accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
    }.onFailure { return }

    if (internalName.isEmpty() || internalName.endsWith("package-info") || internalName.endsWith("module-info")) return
    // Skip anonymous classes ($1, $2, ...)
    val simpleName = internalNameToSimple(internalName)
    if (simpleName.isEmpty() || simpleName[0].isDigit()) return

    val pkg = internalName.substringBeforeLast('/', "").replace('/', '.')
    if (pkg.isNotEmpty()) summary.externalPackages.add(pkg)

    // Parse exact Kotlin package facade metadata (k=2 file facade, k=5 multi-file class part)
    // to distinguish extension vs non-extension top-level functions & properties.
    val parsedNonExtFromMeta = HashSet<String>()
    var hasFacadeMeta = false
    if (isKotlinClass && (ktMetadataKind == 2 || ktMetadataKind == 5) && ktMetaD1.isNotEmpty()) {
        try {
            val (nameResolver, pkgProto) = JvmProtoBufUtil.readPackageDataFrom(
                ktMetaD1.toTypedArray(),
                ktMetaD2.toTypedArray(),
            )
            hasFacadeMeta = true
            for (fn in pkgProto.functionList) {
                val fnName = nameResolver.getString(fn.name)
                val isExt = fn.hasReceiverType() || fn.hasReceiverTypeId()
                summary.addTopLevel(pkg, fnName, isExtension = isExt)
                if (!isExt) parsedNonExtFromMeta.add(fnName)
            }
            for (prop in pkgProto.propertyList) {
                val propName = nameResolver.getString(prop.name)
                val isExt = prop.hasReceiverType() || prop.hasReceiverTypeId()
                summary.addTopLevel(pkg, propName, isExtension = isExt)
                if (!isExt) parsedNonExtFromMeta.add(propName)
            }
            for (ta in pkgProto.typeAliasList) {
                summary.addClass(pkg, nameResolver.getString(ta.name))
            }
        } catch (_: Throwable) {
        }
    }

    if (isPublicClass) {
        if (!isFacadeKt) {
            summary.addClass(pkg, simpleName)
            if (isEnumClass) summary.enumClasses.add(simpleName)
        }
    }

    if (isOptInMarker) {
        val desc = "L$internalName;"
        summary.markers[desc] = simpleName
    }

    val classAnnSet = classAnnotations.toSet()
    if (classAnnotations.isNotEmpty() && !isFacadeKt && simpleName != "Companion") {
        for (ann in classAnnotations) {
            summary.annotatedBy.getOrPut(ann) { HashSet() }.add(simpleName)
        }
    }

    // Track public non-synthetic non-deprecated overloads per clean name so an experimental
    // overload/constructor does not mark an otherwise-stable symbol (e.g., FlowRow, LazyListState)
    val publicMethodsByClean = HashMap<String, MutableList<MethodInfo>>()
    for (m in methods) {
        val isSynthetic = (m.access and (Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE)) != 0
        val isPublic = (m.access and Opcodes.ACC_PUBLIC) != 0
        if (!isPublic || isSynthetic || m.isDeprecated || m.name.endsWith("\$annotations")) continue
        val clean = cleanKotlinMemberName(m.name) ?: continue
        publicMethodsByClean.getOrPut(clean) { ArrayList() }.add(m)
    }

    val dotOwner = internalNameToDotOwner(internalName)
    val collectJavaPlatform = !isKotlinClass && !isNullMarked && isPublicClass

    for (m in methods) {
        val isSynthetic = (m.access and (Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE)) != 0
        val isPublic = (m.access and Opcodes.ACC_PUBLIC) != 0

        // 1. Suspend functions (Kotlin JVM bytecode convention)
        if (m.desc.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")) {
            val clean = cleanKotlinMemberName(m.name)
            if (clean != null && clean != "<init>") {
                summary.suspendFunctions.add(clean)
            }
        }

        // 1b. Class member method arities (FQN-qualified, for shadowed extension import detection)
        if (isPublicClass && !isFacadeKt && isPublic && !isSynthetic &&
            (m.access and Opcodes.ACC_STATIC) == 0 &&
            !internalName.endsWith("\$DefaultImpls") &&
            !m.name.endsWith("\$annotations") && !m.name.endsWith("\$default")
        ) {
            val clean = cleanKotlinMemberName(m.name)
            if (clean != null && clean != "<init>" && clean.firstOrNull()?.isLowerCase() == true) {
                val isSuspend = m.desc.endsWith("Lkotlin/coroutines/Continuation;)Ljava/lang/Object;")
                val arity = (jvmDescriptorParamCount(m.desc) - if (isSuspend) 1 else 0).coerceAtLeast(0)
                val ownerFqn = if (simpleName == "Companion") {
                    internalName.substringBefore('$').replace('/', '.')
                } else {
                    internalName.replace('/', '.').replace('$', '.')
                }
                if (ownerFqn.isNotEmpty()) {
                    summary.externalClassMemberArities.add("$ownerFqn.$clean#$arity")
                }
            }
        }

        // 2. Top-level Kotlin symbols from *Kt facade classes (fallback if metadata absent)
        if (!hasFacadeMeta && isFacadeKt && isPublic && !isSynthetic && (m.access and Opcodes.ACC_STATIC) != 0) {
            val clean = cleanKotlinMemberName(m.name)
            if (clean != null && clean != "<init>") {
                summary.addTopLevel(pkg, clean, isExtension = true)
                propertyNameFromGetter(clean)?.let { summary.addTopLevel(pkg, it, isExtension = true) }
            }
        }

        if (isPublic && !isSynthetic && !m.isDeprecated && !m.name.endsWith("\$annotations") && classAnnSet.isEmpty()) {
            val clean = cleanKotlinMemberName(m.name)
            val hasOptInAnn = m.annotations.any { !isNullabilityAnnotation(it) && !isIgnoredAnnotation(it) }
            if (clean != null && clean != "<init>" && !hasOptInAnn) {
                if (clean.firstOrNull()?.isLowerCase() == true) {
                    summary.unannotatedMemberNames.add(clean)
                }
                propertyNameFromGetter(clean)?.let { summary.unannotatedMemberNames.add(it) }
            }
        }

        // 3. Opt-in annotations on methods / synthetic $annotations property holders / constructors
        if (m.annotations.isNotEmpty()) {
            val isAnnHolder = m.name.endsWith("\$annotations")
            val clean = cleanKotlinMemberName(m.name)
            val propName = clean?.let { propertyNameFromGetter(it) }
            for (ann in m.annotations) {
                if (ann == FREQUENTLY_CHANGING_DESC && clean != null && clean != "<init>") {
                    val owner = if (isFacadeKt) "" else "$simpleName."
                    summary.frequentlyChangingMembers.add("$owner$clean")
                    if (propName != null) summary.frequentlyChangingMembers.add("$owner$propName")
                }
                if (isNullabilityAnnotation(ann) || isIgnoredAnnotation(ann)) continue
                if (ann in classAnnSet) continue
                if (clean == null) continue
                if (!isAnnHolder) {
                    val overloads = publicMethodsByClean[clean]
                    val hasStableOverload = overloads != null && overloads.any { ann !in it.annotations }
                    if (hasStableOverload) continue
                }
                val target = summary.annotatedBy.getOrPut(ann) { HashSet() }
                if (clean == "<init>") {
                    if (simpleName != "Companion") target.add(simpleName)
                } else {
                    target.add(clean)
                    if (propName != null) target.add(propName)
                }
            }
        }

        // 4. Java platform methods (non-Kotlin, non-@NullMarked, public, reference/array return, unannotated)
        if (collectJavaPlatform && isPublic && !isSynthetic &&
            m.name !in SKIP_JAVA_PLATFORM_METHODS && isReferenceReturn(m.desc)
        ) {
            val hasNullability = m.annotations.any { isNullabilityAnnotation(it) }
            if (!hasNullability) {
                summary.javaPlatformMembers.add("$simpleName.${m.name}")
                if (dotOwner != simpleName) {
                    summary.javaPlatformMembers.add("$dotOwner.${m.name}")
                }
            }
        }
    }

    for (f in fields) {
        val isSynthetic = (f.access and Opcodes.ACC_SYNTHETIC) != 0
        val isPublic = (f.access and Opcodes.ACC_PUBLIC) != 0
        if (isSynthetic) continue

        if (!hasFacadeMeta && isFacadeKt && isPublic && (f.access and Opcodes.ACC_STATIC) != 0) {
            summary.addTopLevel(pkg, f.name, isExtension = false)
        }

        if (f.annotations.isNotEmpty()) {
            for (ann in f.annotations) {
                if (ann == FREQUENTLY_CHANGING_DESC) {
                    val owner = if (isFacadeKt) "" else "$simpleName."
                    summary.frequentlyChangingMembers.add("$owner${f.name}")
                }
                if (isNullabilityAnnotation(ann) || isIgnoredAnnotation(ann)) continue
                if (ann in classAnnSet) continue
                summary.annotatedBy.getOrPut(ann) { HashSet() }.add(f.name)
            }
        }

        if (collectJavaPlatform && isPublic && isReferenceField(f.desc)) {
            val hasNullability = f.annotations.any { isNullabilityAnnotation(it) }
            if (!hasNullability) {
                summary.javaPlatformMembers.add("$simpleName.${f.name}")
                if (dotOwner != simpleName) {
                    summary.javaPlatformMembers.add("$dotOwner.${f.name}")
                }
            }
        }
    }
}

private fun scanJarFile(jarFile: File, summary: ArchiveSummary) {
    try {
        ZipFile(jarFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.endsWith(".class")) {
                    val bytes = runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull() ?: continue
                    scanClassBytes(bytes, summary)
                } else if (name.endsWith(".kotlin_builtins")) {
                    val frag = runCatching {
                        zip.getInputStream(entry).use { it.readBuiltinsPackageFragment().first }
                    }.getOrNull()
                    if (frag != null) {
                        scanPackageFragment(frag, summary, isBuiltins = true)
                    }
                }
            }
        }
    } catch (_: Throwable) {
    }
}

private val KLIB_EXT_REGISTRY: ExtensionRegistryLite by lazy {
    ExtensionRegistryLite.newInstance().also { KlibMetadataProtoBuf.registerAllExtensions(it) }
}

private fun scanKnmBytes(bytes: ByteArray, summary: ArchiveSummary) {
    val frag = runCatching { ProtoBuf.PackageFragment.parseFrom(bytes, KLIB_EXT_REGISTRY) }.getOrNull() ?: return
    scanPackageFragment(frag, summary, isBuiltins = false)
}

private fun scanPackageFragment(frag: ProtoBuf.PackageFragment, summary: ArchiveSummary, isBuiltins: Boolean) {
    if (!frag.hasStrings() || !frag.hasQualifiedNames()) return
    val resolver = NameResolverImpl(frag.strings, frag.qualifiedNames)

    fun annDescriptor(ann: ProtoBuf.Annotation): Pair<String, String>? {
        val qName = runCatching { resolver.getQualifiedClassName(ann.id) }.getOrNull() ?: return null
        val desc = "L$qName;"
        val simple = qName.substringAfterLast('/').substringAfterLast('.')
        return desc to simple
    }

    fun extractDescSet(anns: List<ProtoBuf.Annotation>): Set<String> {
        val out = HashSet<String>()
        for (ann in anns) {
            annDescriptor(ann)?.first?.let { out.add(it) }
        }
        return out
    }

    fun recordDescAnns(
        descs: Set<String>,
        symbolName: String,
        ownerSimple: String? = null,
        skipClassAnns: Set<String> = emptySet(),
        overloadsByAnn: List<Set<String>>? = null,
    ) {
        for (desc in descs) {
            if (desc == FREQUENTLY_CHANGING_DESC) {
                val key = if (ownerSimple.isNullOrEmpty()) symbolName else "$ownerSimple.$symbolName"
                summary.frequentlyChangingMembers.add(key)
            }
            if (isIgnoredAnnotation(desc)) continue
            if (desc in skipClassAnns) continue
            if (overloadsByAnn != null && overloadsByAnn.any { desc !in it }) continue
            summary.annotatedBy.getOrPut(desc) { HashSet() }.add(symbolName)
        }
    }

    fun addExtAnns(target: MutableList<ProtoBuf.Annotation>, block: () -> List<ProtoBuf.Annotation>) {
        try {
            target.addAll(block())
        } catch (_: Throwable) {
        }
    }

    fun fnAnnDescs(fn: ProtoBuf.Function): Set<String> {
        val anns = ArrayList<ProtoBuf.Annotation>(fn.annotationList)
        if (isBuiltins) {
            addExtAnns(anns) { fn.getExtension(BuiltInsProtoBuf.functionAnnotation) }
        } else {
            addExtAnns(anns) { fn.getExtension(KlibMetadataProtoBuf.functionAnnotation) }
        }
        return extractDescSet(anns)
    }

    fun propAnnDescs(prop: ProtoBuf.Property): Set<String> {
        val anns = ArrayList<ProtoBuf.Annotation>(prop.annotationList)
        if (isBuiltins) {
            addExtAnns(anns) { prop.getExtension(BuiltInsProtoBuf.propertyAnnotation) }
            addExtAnns(anns) { prop.getExtension(BuiltInsProtoBuf.propertyGetterAnnotation) }
        } else {
            addExtAnns(anns) { prop.getExtension(KlibMetadataProtoBuf.propertyAnnotation) }
            addExtAnns(anns) { prop.getExtension(KlibMetadataProtoBuf.propertyGetterAnnotation) }
        }
        return extractDescSet(anns)
    }

    val fragPkg: String = run {
        var p = ""
        try {
            if (!isBuiltins && frag.hasExtension(KlibMetadataProtoBuf.fqName)) {
                p = frag.getExtension(KlibMetadataProtoBuf.fqName)
            }
        } catch (_: Throwable) {
        }
        if (p.isEmpty() && frag.hasPackage()) {
            try {
                if (isBuiltins && frag.`package`.hasExtension(BuiltInsProtoBuf.packageFqName)) {
                    p = resolver.getPackageFqName(frag.`package`.getExtension(BuiltInsProtoBuf.packageFqName))
                }
            } catch (_: Throwable) {
            }
        }
        if (p.isEmpty() && frag.class_Count > 0) {
            val qn = runCatching { resolver.getQualifiedClassName(frag.getClass_(0).fqName) }.getOrDefault("")
            p = qn.substringBeforeLast('/', "").replace('/', '.')
        }
        p
    }
    if (fragPkg.isNotEmpty()) summary.externalPackages.add(fragPkg)

    if (frag.hasPackage()) {
        val pkgProto = frag.`package`
        val pkgTypeTable = if (pkgProto.hasTypeTable()) pkgProto.typeTable else null
        val nonDeprecatedPkgFns = HashMap<String, MutableList<Set<String>>>()
        val allPkgFns = ArrayList<Pair<String, Set<String>>>()
        for (fn in pkgProto.functionList) {
            val name = runCatching { resolver.getString(fn.name) }.getOrNull() ?: continue
            val isExt = fn.hasReceiverType() || fn.hasReceiverTypeId()
            summary.addTopLevel(fragPkg, name, isExtension = isExt)
            if (Flags.IS_SUSPEND.get(fn.flags)) {
                summary.suspendFunctions.add(name)
            }
            val descs = fnAnnDescs(fn)
            allPkgFns.add(name to descs)
            if (KOTLIN_DEPRECATED_DESC !in descs && JAVA_DEPRECATED_DESC !in descs) {
                nonDeprecatedPkgFns.getOrPut(name) { ArrayList() }.add(descs)
            }
            if (!isBuiltins && fragPkg.startsWith("platform.")) {
                recordPlatformFnTypeAliasRefs(fn, name, pkgTypeTable, resolver, summary)
            }
        }
        for ((name, descs) in allPkgFns) {
            if (!fragPkg.startsWith("platform.") && descs.none { !isIgnoredAnnotation(it) } && name.firstOrNull()?.isLowerCase() == true) {
                summary.unannotatedMemberNames.add(name)
            }
            recordDescAnns(descs, name, overloadsByAnn = nonDeprecatedPkgFns[name])
        }
        for (prop in pkgProto.propertyList) {
            val name = runCatching { resolver.getString(prop.name) }.getOrNull() ?: continue
            val isExt = prop.hasReceiverType() || prop.hasReceiverTypeId()
            summary.addTopLevel(fragPkg, name, isExtension = isExt)
            recordDescAnns(propAnnDescs(prop), name)
        }
        for (ta in pkgProto.typeAliasList) {
            val name = runCatching { resolver.getString(ta.name) }.getOrNull() ?: continue
            summary.addClass(fragPkg, name)
            recordTypeAliasOptInAnns(fragPkg, name, extractDescSet(ta.annotationList), summary)
        }
    }

    for (cls in frag.class_List) {
        val qName = runCatching { resolver.getQualifiedClassName(cls.fqName) }.getOrNull() ?: continue
        val simple = qName.substringAfterLast('/').substringAfterLast('.')
        val pkg = qName.substringBeforeLast('/', "").replace('/', '.')
        if (pkg.isNotEmpty()) summary.externalPackages.add(pkg)
        if (simple.isNotEmpty()) {
            summary.addClass(pkg, simple)
            if (Flags.CLASS_KIND.get(cls.flags) == ProtoBuf.Class.Kind.ENUM_CLASS) {
                summary.enumClasses.add(simple)
            }
        }

        val clsAnns = ArrayList<ProtoBuf.Annotation>(cls.annotationList)
        if (isBuiltins) {
            addExtAnns(clsAnns) { cls.getExtension(BuiltInsProtoBuf.classAnnotation) }
        } else {
            addExtAnns(clsAnns) { cls.getExtension(KlibMetadataProtoBuf.classAnnotation) }
        }
        val clsAnnDescs = HashSet<String>()
        for (ann in clsAnns) {
            val desc = annDescriptor(ann)?.first ?: continue
            if (desc in OPT_IN_META_DESCRIPTORS) {
                summary.markers["L$qName;"] = simple
            } else if (!isIgnoredAnnotation(desc)) {
                clsAnnDescs.add(desc)
                if (simple != "Companion") {
                    summary.annotatedBy.getOrPut(desc) { HashSet() }.add(simple)
                }
            }
        }

        val nonDeprecatedCtors = ArrayList<Set<String>>()
        val allCtorDescs = ArrayList<Set<String>>()
        for (ctor in cls.constructorList) {
            val ctorAnns = ArrayList<ProtoBuf.Annotation>(ctor.annotationList)
            if (isBuiltins) {
                addExtAnns(ctorAnns) { ctor.getExtension(BuiltInsProtoBuf.constructorAnnotation) }
            } else {
                addExtAnns(ctorAnns) { ctor.getExtension(KlibMetadataProtoBuf.constructorAnnotation) }
            }
            val descs = extractDescSet(ctorAnns)
            allCtorDescs.add(descs)
            if (KOTLIN_DEPRECATED_DESC !in descs && JAVA_DEPRECATED_DESC !in descs) {
                nonDeprecatedCtors.add(descs)
            }
        }
        if (simple != "Companion") {
            for (descs in allCtorDescs) {
                recordDescAnns(descs, simple, skipClassAnns = clsAnnDescs, overloadsByAnn = nonDeprecatedCtors)
            }
        }

        val nonDeprecatedClsFns = HashMap<String, MutableList<Set<String>>>()
        val allClsFns = ArrayList<Pair<String, Set<String>>>()
        val memberOwnerFqn = if (simple == "Companion") {
            qName.replace('/', '.').substringBeforeLast('.', "")
        } else {
            qName.replace('/', '.')
        }
        for (fn in cls.functionList) {
            val name = runCatching { resolver.getString(fn.name) }.getOrNull() ?: continue
            if (Flags.IS_SUSPEND.get(fn.flags)) {
                summary.suspendFunctions.add(name)
            }
            if (memberOwnerFqn.isNotEmpty() && name.firstOrNull()?.isLowerCase() == true &&
                !fn.hasReceiverType() && !fn.hasReceiverTypeId()
            ) {
                val maxArity = fn.valueParameterCount
                val minArity = fn.valueParameterList.count { !Flags.DECLARES_DEFAULT_VALUE.get(it.flags) }
                for (arity in minArity..maxArity) {
                    summary.externalClassMemberArities.add("$memberOwnerFqn.$name#$arity")
                }
            }
            val descs = fnAnnDescs(fn)
            allClsFns.add(name to descs)
            if (KOTLIN_DEPRECATED_DESC !in descs && JAVA_DEPRECATED_DESC !in descs) {
                nonDeprecatedClsFns.getOrPut(name) { ArrayList() }.add(descs)
            }
        }
        for ((name, descs) in allClsFns) {
            if (clsAnnDescs.isEmpty() && descs.none { !isIgnoredAnnotation(it) } && name.firstOrNull()?.isLowerCase() == true) {
                summary.unannotatedMemberNames.add(name)
            }
            recordDescAnns(
                descs,
                name,
                ownerSimple = simple,
                skipClassAnns = clsAnnDescs,
                overloadsByAnn = nonDeprecatedClsFns[name],
            )
        }

        for (prop in cls.propertyList) {
            val name = runCatching { resolver.getString(prop.name) }.getOrNull() ?: continue
            recordDescAnns(propAnnDescs(prop), name, ownerSimple = simple, skipClassAnns = clsAnnDescs)
        }
    }
}

private fun collectKlibTypeAliasRefs(
    type: ProtoBuf.Type?,
    typeTable: ProtoBuf.TypeTable?,
    resolver: NameResolverImpl,
    out: MutableSet<String>,
    depth: Int = 0,
) {
    if (type == null || depth > 4) return
    if (type.hasTypeAliasName()) {
        runCatching { resolver.getQualifiedClassName(type.typeAliasName) }.getOrNull()?.let { out.add(it) }
    }
    val abbr = when {
        type.hasAbbreviatedType() -> type.abbreviatedType
        type.hasAbbreviatedTypeId() && typeTable != null -> runCatching { typeTable.getType(type.abbreviatedTypeId) }.getOrNull()
        else -> null
    }
    collectKlibTypeAliasRefs(abbr, typeTable, resolver, out, depth + 1)
    for (arg in type.argumentList) {
        val argType = when {
            arg.hasType() -> arg.type
            arg.hasTypeId() && typeTable != null -> runCatching { typeTable.getType(arg.typeId) }.getOrNull()
            else -> null
        }
        collectKlibTypeAliasRefs(argType, typeTable, resolver, out, depth + 1)
    }
}

private fun recordPlatformFnTypeAliasRefs(
    fn: ProtoBuf.Function,
    fnName: String,
    typeTable: ProtoBuf.TypeTable?,
    resolver: NameResolverImpl,
    summary: ArchiveSummary,
) {
    val taRefs = HashSet<String>()
    val retType = when {
        fn.hasReturnType() -> fn.returnType
        fn.hasReturnTypeId() && typeTable != null -> runCatching { typeTable.getType(fn.returnTypeId) }.getOrNull()
        else -> null
    }
    collectKlibTypeAliasRefs(retType, typeTable, resolver, taRefs)
    for (vp in fn.valueParameterList) {
        val vpType = when {
            vp.hasType() -> vp.type
            vp.hasTypeId() && typeTable != null -> runCatching { typeTable.getType(vp.typeId) }.getOrNull()
            else -> null
        }
        collectKlibTypeAliasRefs(vpType, typeTable, resolver, taRefs)
    }
    for (taFqn in taRefs) {
        summary.klibFnTypeAliasRefs.add(fnName to taFqn)
    }
}

private fun recordTypeAliasOptInAnns(
    fragPkg: String,
    name: String,
    descs: Set<String>,
    summary: ArchiveSummary,
) {
    if (descs.isEmpty()) return
    val taFqn = if (fragPkg.isEmpty()) name else "${fragPkg.replace('.', '/')}/$name"
    for (d in descs) {
        if (isIgnoredAnnotation(d)) continue
        summary.annotatedBy.getOrPut(d) { HashSet() }.add(name)
        summary.klibTypeAliasAnns.getOrPut(taFqn) { HashSet() }.add(d)
    }
}

private fun scanKlib(klibFile: File, summary: ArchiveSummary) {
    if (klibFile.isDirectory) {
        klibFile.walkTopDown().forEach { f ->
            if (f.isFile && f.name.endsWith(".knm")) {
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@forEach
                scanKnmBytes(bytes, summary)
            }
        }
    } else {
        try {
            ZipFile(klibFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !entry.name.endsWith(".knm")) continue
                    val bytes = runCatching { zip.getInputStream(entry).use { it.readBytes() } }.getOrNull() ?: continue
                    scanKnmBytes(bytes, summary)
                }
            }
        } catch (_: Throwable) {
        }
    }
    if (summary.klibFnTypeAliasRefs.isNotEmpty() && summary.klibTypeAliasAnns.isNotEmpty()) {
        for ((fnName, taFqn) in summary.klibFnTypeAliasRefs) {
            val anns = summary.klibTypeAliasAnns[taFqn] ?: continue
            for (ann in anns) {
                summary.annotatedBy.getOrPut(ann) { HashSet() }.add(fnName)
            }
        }
    }
}

private fun scanJdkBase(summary: ArchiveSummary) {
    try {
        val fs = FileSystems.getFileSystem(URI.create("jrt:/"))
        val roots = listOf(
            fs.getPath("/modules/java.base/java"),
            fs.getPath("/modules/java.base/javax"),
        )
        for (root in roots) {
            if (!Files.exists(root)) continue
            Files.walk(root).use { stream ->
                val it = stream.iterator()
                while (it.hasNext()) {
                    val p: Path = it.next()
                    if (!Files.isRegularFile(p)) continue
                    val name = p.fileName?.toString() ?: continue
                    if (!name.endsWith(".class")) continue
                    val bytes = runCatching { Files.readAllBytes(p) }.getOrNull() ?: continue
                    scanClassBytes(bytes, summary)
                }
            }
        }
    } catch (_: Throwable) {
    }
}

private fun cacheDir(): File {
    val tmp = System.getProperty("java.io.tmpdir", "/tmp")
    return File(tmp, "inspektor-cp-cache/$CACHE_VERSION").apply { mkdirs() }
}

private fun sha256Hex(s: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(24)
}

private fun readCache(file: File): ArchiveSummary? {
    if (!file.isFile) return null
    val summary = ArchiveSummary()
    return runCatching {
        file.forEachLine { line ->
            if (line.length < 3 || line[1] != '\t') return@forEachLine
            val payload = line.substring(2)
            when (line[0]) {
                'S' -> summary.suspendFunctions.add(payload)
                'P' -> summary.javaPlatformMembers.add(payload)
                'C' -> summary.externalClasses.add(payload)
                'E' -> {
                    val tab = payload.indexOf('\t')
                    if (tab > 0) {
                        summary.addClass(payload.substring(0, tab), payload.substring(tab + 1))
                    }
                }
                'K' -> summary.externalPackages.add(payload)
                'T' -> summary.externalTopLevelSymbols.add(payload)
                'F' -> {
                    val tab = payload.indexOf('\t')
                    if (tab > 0) {
                        val pkg = payload.substring(0, tab)
                        val sym = payload.substring(tab + 1)
                        summary.addTopLevel(pkg, sym, isExtension = true)
                    }
                }
                'N' -> {
                    val tab = payload.indexOf('\t')
                    if (tab > 0) {
                        val pkg = payload.substring(0, tab)
                        val sym = payload.substring(tab + 1)
                        summary.addTopLevel(pkg, sym, isExtension = false)
                    }
                }
                'M' -> {
                    val tab = payload.indexOf('\t')
                    if (tab > 0) summary.markers[payload.substring(0, tab)] = payload.substring(tab + 1)
                }
                'A' -> {
                    val tab = payload.indexOf('\t')
                    if (tab > 0) {
                        val desc = payload.substring(0, tab)
                        val sym = payload.substring(tab + 1)
                        summary.annotatedBy.getOrPut(desc) { HashSet() }.add(sym)
                    }
                }
                'Q' -> summary.frequentlyChangingMembers.add(payload)
                'U' -> summary.enumClasses.add(payload)
                'X' -> summary.unannotatedMemberNames.add(payload)
                'R' -> summary.externalClassMemberArities.add(payload)
            }
        }
        summary
    }.getOrNull()
}

private fun writeCache(file: File, summary: ArchiveSummary) {
    try {
        val sb = StringBuilder(4096)
        for (s in summary.suspendFunctions) sb.append("S\t").append(s).append('\n')
        for ((d, simple) in summary.markers) sb.append("M\t").append(d).append('\t').append(simple).append('\n')
        for ((d, syms) in summary.annotatedBy) {
            for (sym in syms) sb.append("A\t").append(d).append('\t').append(sym).append('\n')
        }
        for (p in summary.javaPlatformMembers) sb.append("P\t").append(p).append('\n')
        for (c in summary.externalClasses) sb.append("C\t").append(c).append('\n')
        for ((pkg, clss) in summary.externalClassesByPkg) {
            for (c in clss) sb.append("E\t").append(pkg).append('\t').append(c).append('\n')
        }
        for (k in summary.externalPackages) sb.append("K\t").append(k).append('\n')
        for (t in summary.externalTopLevelSymbols) sb.append("T\t").append(t).append('\n')
        for ((pkg, syms) in summary.externalTopLevelByPkg) {
            for (sym in syms) sb.append("F\t").append(pkg).append('\t').append(sym).append('\n')
        }
        for ((pkg, syms) in summary.nonExtensionTopLevelByPkg) {
            for (sym in syms) sb.append("N\t").append(pkg).append('\t').append(sym).append('\n')
        }
        for (q in summary.frequentlyChangingMembers) sb.append("Q\t").append(q).append('\n')
        for (u in summary.enumClasses) sb.append("U\t").append(u).append('\n')
        for (x in summary.unannotatedMemberNames) sb.append("X\t").append(x).append('\n')
        for (r in summary.externalClassMemberArities) sb.append("R\t").append(r).append('\n')
        val tmp = File(file.parentFile, "${file.name}.tmp.${ProcessHandle.current().pid()}")
        tmp.writeText(sb.toString())
        tmp.renameTo(file)
    } catch (_: Throwable) {
    }
}

private fun mergeSummary(target: ClasspathIndex, s: ArchiveSummary) {
    target.suspendFunctions.addAll(s.suspendFunctions)
    target.markerDescToSimple.putAll(s.markers)
    for ((d, syms) in s.annotatedBy) {
        target.annotatedByDesc.getOrPut(d) { HashSet() }.addAll(syms)
    }
    target.javaPlatformMembers.addAll(s.javaPlatformMembers)
    target.externalClasses.addAll(s.externalClasses)
    for ((pkg, clss) in s.externalClassesByPkg) {
        target.externalClassesByPkg.getOrPut(pkg) { HashSet() }.addAll(clss)
        if (pkg in DEFAULT_IMPORTED_PACKAGES) {
            target.defaultImportedClasses.addAll(clss)
        }
    }
    target.externalPackages.addAll(s.externalPackages)
    target.externalTopLevelSymbols.addAll(s.externalTopLevelSymbols)
    for ((pkg, syms) in s.externalTopLevelByPkg) {
        target.externalTopLevelByPkg.getOrPut(pkg) { HashSet() }.addAll(syms)
        if (pkg in DEFAULT_IMPORTED_PACKAGES) {
            target.defaultImportedTopLevelSymbols.addAll(syms)
        }
    }
    for ((pkg, syms) in s.nonExtensionTopLevelByPkg) {
        target.nonExtensionTopLevelSymbols.addAll(syms)
        target.nonExtensionTopLevelByPkg.getOrPut(pkg) { HashSet() }.addAll(syms)
        if (pkg in DEFAULT_IMPORTED_PACKAGES) {
            target.defaultNonExtensionTopLevelSymbols.addAll(syms)
        }
    }
    target.frequentlyChangingMembers.addAll(s.frequentlyChangingMembers)
    target.enumClasses.addAll(s.enumClasses)
    target.unannotatedMemberNames.addAll(s.unannotatedMemberNames)
    target.externalClassMemberArities.addAll(s.externalClassMemberArities)
}

fun buildClasspathIndex(classpathListFile: File?): ClasspathIndex {
    val idx = ClasspathIndex()
    val cDir = cacheDir()

    // 1. Always index JDK java.base (cached by java.home + java.version)
    val jdkKey = "jdk|${System.getProperty("java.home")}|${System.getProperty("java.version")}"
    val jdkCache = File(cDir, "jdk-${sha256Hex(jdkKey)}.idx")
    val jdkSummary = readCache(jdkCache)?.also { idx.cacheHits++ } ?: ArchiveSummary().also {
        scanJdkBase(it)
        writeCache(jdkCache, it)
    }
    mergeSummary(idx, jdkSummary)

    // 2. Collect dependency archives (.jar and .klib)
    val archivePaths = LinkedHashSet<File>()
    if (classpathListFile != null && classpathListFile.isFile) {
        try {
            classpathListFile.forEachLine { raw ->
                val p = raw.trim()
                if (p.isNotEmpty()) {
                    val f = File(p)
                    if (f.exists()) archivePaths.add(f.canonicalFile)
                }
            }
        } catch (_: Throwable) {
        }
    }
    // Always include stdlib/coroutines from our own runtime classpath if not already present
    val ownCp = System.getProperty("java.class.path") ?: ""
    for (entry in ownCp.split(File.pathSeparatorChar)) {
        val f = File(entry)
        if (!f.isFile || !f.name.endsWith(".jar")) continue
        val n = f.name.lowercase()
        // Include kotlin-stdlib, kotlin-reflect, kotlinx-coroutines from runtime classpath
        // (skip analyzer.jar and kotlin-compiler-embeddable.jar so compiler internals don't pollute external APIs)
        if (n.startsWith("kotlin-stdlib") || n.startsWith("kotlin-reflect") || n.startsWith("kotlinx-coroutines")) {
            archivePaths.add(f.canonicalFile)
        }
    }

    for (archive in archivePaths) {
        val n = archive.name.lowercase()
        val isJar = archive.isFile && n.endsWith(".jar")
        val isKlib = n.endsWith(".klib") || (archive.isDirectory && File(archive, "default/linkdata").isDirectory)
        if (!isJar && !isKlib) continue

        val key = "${archive.absolutePath}|${archive.length()}|${archive.lastModified()}"
        val cFile = File(cDir, "${if (isJar) "jar" else "klib"}-${sha256Hex(key)}.idx")
        val summary = readCache(cFile)?.also { idx.cacheHits++ } ?: ArchiveSummary().also {
            if (isJar) scanJarFile(archive, it) else scanKlib(archive, it)
            writeCache(cFile, it)
        }
        mergeSummary(idx, summary)
        if (isJar) idx.jarsScanned++ else idx.klibsScanned++
    }

    return idx
}
