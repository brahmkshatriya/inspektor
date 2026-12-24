from __future__ import annotations

import re
from pathlib import Path

VERSION = "0.1.0"

REPO_DIR = Path(__file__).resolve().parent.parent
DEFAULT_WORKSPACE_ROOT = REPO_DIR.parent
INIT_SCRIPT = REPO_DIR / "gradle-init" / "inspect-init.gradle"
ANALYZER_DIST_LIB = REPO_DIR / "analyzer" / "build" / "install" / "inspektor-analyzer" / "lib"
ANALYZER_MAIN_CLASS = "dev.brahmkshatriya.inspektor.MainKt"

ALL_43_BASELINE_RULES = [
    "AndroidLintGradleDependency",
    "AndroidLintGradleVersion",
    "AndroidLintIconDuplicates",
    "AndroidLintNewerVersionAvailable",
    "AndroidLintUnusedResources",
    "AndroidLintUseKtx",
    "AndroidLintUseTomlInstead",
    "ArrayInDataClass",
    "AssignedValueIsNeverRead",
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
    "KotlinDeprecation",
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
    "UnnecessaryModuleDependencyInspection",
    "UnnecessaryOptInAnnotation",
    "UnnecessaryVariable",
    "UnusedExpression",
    "UnusedReceiverParameter",
    "UnusedSymbol",
    "UnusedUnaryOperator",
    "UnusedVariable",
    "VariableInitializerIsRedundant",
    "unused",
]

# Rules where a stale IDE baseline snapshot may emit false positives that are verified by --self-test.
AS_STALE_FP_RULES = {
    "KotlinUnreachableCode",
    "UnusedExpression",
    "UnusedUnaryOperator",
    "HasPlatformType",
    "UnusedVariable",
    "UnusedReceiverParameter",
}

CATEGORY_SEVERITY_ORDER = ("error", "bug", "unused", "warning", "style")

KOTLIN_DIAG_RE = re.compile(
    r"^(?P<sev>[we]):\s+(?:file://)?(?P<file>/[^:\n]+):(?P<line>\d+)(?::(?P<col>\d+))?\s+(?P<msg>.+)$"
)
KOTLINC_BRACKET_ID_RE = re.compile(r"^\[([A-Z][A-Z0-9_]+)\]\s*(.*)$")

# Direct Kotlin compiler diagnostic ID (-Xrender-internal-diagnostic-names) -> inspection rule ID
KOTLINC_DIAG_MAP = {
    "CAN_BE_VAL": "CanBeVal",
    "ASSIGNED_VALUE_IS_NEVER_READ": "AssignedValueIsNeverRead",
    "UNUSED_VALUE": "AssignedValueIsNeverRead",
    "UNUSED_CHANGED_VALUE": "AssignedValueIsNeverRead",
    "VARIABLE_INITIALIZER_IS_REDUNDANT": "VariableInitializerIsRedundant",
    "VARIABLE_WITH_REDUNDANT_INITIALIZER": "VariableInitializerIsRedundant",
    "VARIABLE_NEVER_READ": "UnusedVariable",
    "UNUSED_VARIABLE": "UnusedVariable",
    "UNUSED_PARAMETER": "unused",
    "UNUSED_ANONYMOUS_PARAMETER": "unused",
    "UNUSED_EXPRESSION": "UnusedExpression",
    "UNUSED_LAMBDA_EXPRESSION": "UnusedExpression",
    "UNREACHABLE_CODE": "KotlinUnreachableCode",
    "DEPRECATION": "KotlinDeprecation",
    "DEPRECATION_ERROR": "KotlinDeprecation",
    "TYPEALIAS_EXPANSION_DEPRECATION": "KotlinDeprecation",
    "REDUNDANT_VISIBILITY_MODIFIER": "RedundantVisibilityModifier",
    "REDUNDANT_RETURN_UNIT_TYPE": "RedundantUnitReturnType",
    "REDUNDANT_MODALITY_MODIFIER": "RedundantModalityModifier",
    "REDUNDANT_SETTER_PARAMETER_TYPE": "RedundantSetterParameterType",
    "REDUNDANT_ELSE_IN_WHEN": "RedundantElseInWhen",
    "USELESS_CAST": "UselessCast",
    "USELESS_IS_CHECK": "UselessIsCheck",
    "USELESS_ELVIS": "UselessElvis",
    "USELESS_ELVIS_RIGHT_IS_NULL": "UselessElvis",
    "UNNECESSARY_SAFE_CALL": "UnnecessarySafeCall",
    "UNNECESSARY_NOT_NULL_ASSERTION": "UnnecessaryNotNullAssertion",
    "SENSELESS_COMPARISON": "SenselessComparison",
    "SENSELESS_NULL_IN_WHEN": "SenselessNullInWhen",
    "CONDITION_ALWAYS_TRUE": "ConstantConditionIf",
    "CONDITION_ALWAYS_FALSE": "ConstantConditionIf",
    "REDUNDANT_OPT_IN": "UnnecessaryOptInAnnotation",
    "UNNECESSARY_OPT_IN": "UnnecessaryOptInAnnotation",
    "RETURN_VALUE_NOT_USED": "UnusedReturnValue",
    "RETURN_VALUE_NOT_USED_COERCION": "UnusedReturnValue",
    "NO_ACTUAL_FOR_EXPECT": "KotlinNoActualForExpect",
    "UNCHECKED_CAST": "UncheckedCast",
    "NAME_SHADOWING": "NameShadowing",
    "REMOVE_EXPLICIT_TYPE_ARGUMENTS": "RemoveExplicitTypeArguments",
}

GENERATED_PATH_PARTS = (
    "/build/",
    "/.gradle/",
    "/generated/",
    "/compose-resources/",
    "/.kotlin/",
)

HIGH_SIGNAL_KEYWORDS = (
    "probable",
    "bug",
    "coroutine",
    "constant condition",
    "always true",
    "always false",
    "always null",
    "always empty",
    "never read",
    "unused flow",
    "deferredresultunused",
    "runblocking",
    "suspendcoroutine",
    "globalscope",
    "cancellation",
    "coroutinecontextwithjob",
    "equals",
    "hashcode",
    "arrayindataclass",
    "recursive",
    "selfassignment",
    "emptyrange",
    "unreachable",
    "wrongthread",
    "guardedby",
    "stopship",
    "noop",
    "doublecheckedlocking",
    "synchronize",
    "volatile",
    "thread",
    "leak",
    "security",
    "senseless",
    "unnecessary not-null",
    "destructingshortformnamemismatch",
    "unusedunaryoperator",
    "kdocunresolvedreference",
    "foreachjoin",
    "mapawait",
    "usektx",
)

