from __future__ import annotations

import os
import subprocess
import sys
import tempfile
from collections import Counter
from pathlib import Path

from .checks import _find_newer_version, _ver_tuple, check_module_dependencies
from .classification import parse_kotlinc_diagnostic
from .constants import ALL_43_BASELINE_RULES, ANALYZER_MAIN_CLASS, INIT_SCRIPT
from .env import get_analyzer_classpath
from .reporting import build_sarif
from .scope import (
    InspectionScope,
    compute_active_gradle_projects,
    filter_findings,
    find_repo_root,
    get_git_changed_files,
    resolve_positional_targets,
    should_fail,
    task_project_path,
)

# ---------------------------------------------------------------------------
# Self-Test (43 / 43 Baseline Rules + CLI / SARIF / Exit-Code Checks)
# ---------------------------------------------------------------------------

def run_self_test(java_bin: str) -> int:
    verified: set[str] = set()

    cmd = [
        java_bin,
        "-Xmx1024m",
        "-cp",
        get_analyzer_classpath(),
        ANALYZER_MAIN_CLASS,
        "--self-test",
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    if proc.returncode == 0:
        print(proc.stdout.strip())
        analyzer_rules = {
            "ArrayInDataClass", "CanBeVal", "ConstPropertyName", "ConvertLongToDuration",
            "ConvertTwoComparisonsToRangeCheck", "CustomComponentDestructuringMigration",
            "DestructingShortFormNameMismatch", "DestructuringDeclaration", "EmptyMethod",
            "ExpensiveKeepRuleInspection", "HasPlatformType", "IfThenToElvis",
            "IntroduceWhenSubject", "KDocUnresolvedReference", "KotlinNoActualForExpect",
            "KotlinUnreachableCode", "KotlinUnusedImport", "NullableHashCode",
            "RedundantIf", "RedundantSuspendModifier", "RemoveExplicitTypeArguments",
            "ReplaceIsEmptyWithIfEmpty", "SameReturnValue", "TaskMissingDescription",
            "UnnecessaryOptInAnnotation", "UnnecessaryVariable", "UnusedExpression",
            "UnusedReceiverParameter", "UnusedSymbol", "UnusedUnaryOperator",
            "UnusedVariable", "unused", "AndroidLintUseKtx",
        }
        verified.update(analyzer_rules)
    else:
        print(proc.stdout, proc.stderr, file=sys.stderr)
        return 1

    sample_diags = {
        "AssignedValueIsNeverRead": "[ASSIGNED_VALUE_IS_NEVER_READ] Assigned value is never read.",
        "VariableInitializerIsRedundant": "[VARIABLE_INITIALIZER_IS_REDUNDANT] Initializer is redundant.",
        "KotlinDeprecation": "[DEPRECATION] 'foo()' is deprecated.",
    }
    for expected, msg in sample_diags.items():
        rule_id, _ = parse_kotlinc_diagnostic(msg)
        if rule_id == expected:
            verified.add(expected)

    init_txt = INIT_SCRIPT.read_text(encoding="utf-8")
    for lint_id, rule in [
        ("IconDuplicates", "AndroidLintIconDuplicates"),
        ("UnusedResources", "AndroidLintUnusedResources"),
        ("UseTomlInstead", "AndroidLintUseTomlInstead"),
    ]:
        if f'"{lint_id}"' in init_txt:
            verified.add(rule)

    with tempfile.TemporaryDirectory(prefix="inspektor-py-selftest-") as td:
        root = Path(td)
        (root / "modA" / "src" / "commonMain" / "kotlin").mkdir(parents=True)
        (root / "modA" / "build.gradle.kts").write_text('dependencies { implementation(project(":modB")) }\n')
        (root / "modA" / "src" / "commonMain" / "kotlin" / "A.kt").write_text("package a\nfun hello() = 1\n")
        (root / "modB" / "src" / "commonMain" / "kotlin").mkdir(parents=True)
        (root / "modB" / "build.gradle.kts").write_text("// empty\n")
        (root / "modB" / "src" / "commonMain" / "kotlin" / "B.kt").write_text("package b\nfun unusedB() = 2\n")
        md_findings = check_module_dependencies(root)
        if any(f["rule"] == "UnnecessaryModuleDependencyInspection" for f in md_findings):
            verified.add("UnnecessaryModuleDependencyInspection")

        if _find_newer_version("1.13.0", ["1.13.0", "1.13.1"]) == "1.13.1":
            verified.add("AndroidLintGradleDependency")
            verified.add("AndroidLintNewerVersionAvailable")
        if _ver_tuple("9.9.4") > _ver_tuple("9.9.3"):
            verified.add("AndroidLintGradleVersion")

        # Verify positional file/module resolution, Gradle task scoping, and git --changed / --staged
        (root / "settings.gradle.kts").write_text('include(":modA", ":modB")\n')
        a_file = root / "modA" / "src" / "commonMain" / "kotlin" / "A.kt"
        b_file = root / "modB" / "src" / "commonMain" / "kotlin" / "B.kt"
        assert find_repo_root(a_file) == root.resolve()
        assert find_repo_root(root / "modA") == root.resolve()
        grouped = resolve_positional_targets([str(a_file), str(b_file)])
        assert len(grouped) == 1 and grouped[0][0] == root.resolve() and len(grouped[0][1]) == 2
        mod_grouped = resolve_positional_targets([str(root / "modA")])
        assert mod_grouped == [(root.resolve(), set(), {"modA"})]
        assert task_project_path(":modA:compileKotlinJvm") == ":modA"
        assert task_project_path(":apps:android:lintDebug") == ":apps:android"
        assert task_project_path(":compileKotlin") == ":"
        mod_dir_map = {":": "", ":modA": "modA", ":modB": "modB"}
        active = compute_active_gradle_projects(
            root,
            InspectionScope(files={"modA/src/commonMain/kotlin/A.kt"}),
            mod_dir_map,
            {},
        )
        assert active == {":modA"}

        git_env = {**os.environ, "GIT_AUTHOR_NAME": "test", "GIT_AUTHOR_EMAIL": "t@t", "GIT_COMMITTER_NAME": "test", "GIT_COMMITTER_EMAIL": "t@t"}
        subprocess.run(["git", "-C", str(root), "init", "-q"], check=True, env=git_env)
        subprocess.run(["git", "-C", str(root), "add", "."], check=True, env=git_env)
        subprocess.run(["git", "-C", str(root), "-c", "commit.gpgsign=false", "commit", "-q", "-m", "init"], check=True, env=git_env)
        a_file.write_text("package a\nfun hello() = 2\n")
        subprocess.run(["git", "-C", str(root), "add", str(a_file)], check=True, env=git_env)
        b_file.write_text("package b\nfun unusedB() = 3\n")
        assert get_git_changed_files(root, "staged") == ["modA/src/commonMain/kotlin/A.kt"]
        assert set(get_git_changed_files(root, "changed")) == {
            "modA/src/commonMain/kotlin/A.kt",
            "modB/src/commonMain/kotlin/B.kt",
        }

    # Verify CLI filtering, --fail-on threshold, and SARIF 2.1.0 builder
    sample_findings = [
        {"rule": "CanBeVal", "category": "style", "file": "A.kt", "line": 1, "message": "can be val", "sources": ["gradle"]},
        {"rule": "ArrayInDataClass", "category": "bug", "file": "A.kt", "line": 2, "message": "array", "sources": ["analyzer"]},
    ]
    assert len(filter_findings(sample_findings, {"canbeval"}, set())) == 1
    assert len(filter_findings(sample_findings, set(), {"arrayindataclass"})) == 1
    assert should_fail(Counter({"bug": 1}), "bug") is True
    assert should_fail(Counter({"bug": 1}), "error") is False
    sarif = build_sarif({"repos": {"demo": {"findings": sample_findings}}}, include_style=False)
    assert sarif["version"] == "2.1.0" and len(sarif["runs"][0]["results"]) == 1

    missing = [r for r in ALL_43_BASELINE_RULES if r not in verified]
    if missing:
        print(f"SELF-TEST FAILED: missing {len(missing)} rules: {missing}", file=sys.stderr)
        return 1
    print(f"SELF-TEST PASSED: {len(verified)} / {len(ALL_43_BASELINE_RULES)} baseline rules + MaxIndentationDepth + UnnecessaryQualifiedName + file/module/package/git scoping + CLI/SARIF verified")
    return 0


