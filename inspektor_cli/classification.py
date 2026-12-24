from __future__ import annotations

import re
import subprocess
from pathlib import Path
from typing import Any

from .constants import (
    CATEGORY_SEVERITY_ORDER,
    GENERATED_PATH_PARTS,
    HIGH_SIGNAL_KEYWORDS,
    KOTLINC_BRACKET_ID_RE,
    KOTLINC_DIAG_MAP,
    REPO_DIR,
)

# ---------------------------------------------------------------------------
# Helpers & Classification
# ---------------------------------------------------------------------------

def is_generated_or_build(path_str: str) -> bool:
    norm = path_str.replace("\\", "/")
    return any(part in norm for part in GENERATED_PATH_PARTS)


def normalize_file_path(raw: str, repo: Path) -> str:
    if not raw:
        return ""
    s = raw.replace("file://$PROJECT_DIR$/", str(repo) + "/")
    s = s.replace("$PROJECT_DIR$/", str(repo) + "/")
    if s.startswith("file://"):
        s = s[len("file://") :]
    try:
        p = Path(s)
        if p.is_absolute():
            try:
                return str(p.relative_to(repo))
            except ValueError:
                return s
    except Exception:
        pass
    return s


def classify_finding(f: dict[str, Any]) -> str:
    if f.get("category") in CATEGORY_SEVERITY_ORDER:
        return f["category"]
    sev = (f.get("severity") or "").upper()
    rule = (f.get("rule") or "").lower()
    msg = (f.get("message") or "").lower()
    group = (f.get("group") or "").lower()
    source = (f.get("source") or "").lower()

    if sev in ("ERROR", "FATAL"):
        return "error"

    combined = f"{rule} {group} {msg}"
    if any(k in combined for k in HIGH_SIGNAL_KEYWORDS):
        if "redundant" in rule and "always" not in msg and "never" not in msg and "unused" not in rule:
            return "style"
        return "bug"

    if "unused" in rule or "never used" in msg or "is unused" in msg or "emptymethod" in rule:
        return "unused"

    # Style-only compiler diagnostics should not be promoted to high-signal bugs
    if (
        "redundant" in rule
        or rule in ("canbeval", "canbevallateinit", "expectactualclassifiersareinbetawarning")
        or "style" in group
        or "naming" in group
    ):
        return "style"

    if source == "lint" and sev in ("WARNING", "ERROR", "FATAL"):
        return "bug"
    if source == "gradle" and sev in ("WARNING", "ERROR"):
        return "bug"

    if sev in ("WEAK WARNING", "INFO", "INFORMATION", "HINT", "TYPO", "STYLE_SUGGESTION"):
        return "style"
    if sev == "WARNING":
        return "warning"
    return "style"


def detect_dirty_repos(workspace_root: Path, excludes: set[str]) -> list[Path]:
    repos: list[Path] = []
    for git_dir in sorted(workspace_root.glob("**/.git")):
        rel = git_dir.relative_to(workspace_root)
        if len(rel.parts) > 3:
            continue
        repo = git_dir.parent.resolve()
        if repo == REPO_DIR:
            continue
        if repo.name in excludes or str(repo.relative_to(workspace_root)) in excludes:
            continue
        res = subprocess.run(
            ["git", "-C", str(repo), "status", "--short"],
            capture_output=True,
            text=True,
        )
        if res.returncode == 0 and res.stdout.strip():
            repos.append(repo)
    return repos


def _snake_to_pascal(diag_id: str) -> str:
    return "".join(part.capitalize() for part in diag_id.lower().split("_") if part)


def parse_kotlinc_diagnostic(raw_msg: str) -> tuple[str, str]:
    """Map kotlinc diagnostic message to (rule_id, clean_message)."""
    m = KOTLINC_BRACKET_ID_RE.match(raw_msg.strip())
    if m:
        diag_id = m.group(1)
        clean_msg = m.group(2).strip() or raw_msg.strip()
        rule = KOTLINC_DIAG_MAP.get(diag_id) or _snake_to_pascal(diag_id)
        return rule, clean_msg

    low = raw_msg.lower()
    if "redundant visibility" in low or "explicit visibility" in low:
        return "RedundantVisibilityModifier", raw_msg
    if "never used" in low and "parameter" in low:
        return "unused", raw_msg
    if "never used" in low and "variable" in low:
        return "UnusedVariable", raw_msg
    if "never read" in low or "assigned value" in low:
        return "AssignedValueIsNeverRead", raw_msg
    if "initializer is redundant" in low:
        return "VariableInitializerIsRedundant", raw_msg
    if "unreachable code" in low:
        return "KotlinUnreachableCode", raw_msg
    if "deprecated" in low:
        return "KotlinDeprecation", raw_msg
    if "unused expression" in low or "expression is unused" in low:
        return "UnusedExpression", raw_msg
    if "unused import" in low:
        return "KotlinUnusedImport", raw_msg
    if "redundant 'unit'" in low or "redundant unit" in low:
        return "RedundantUnitReturnType", raw_msg
    if "no actual" in low:
        return "KotlinNoActualForExpect", raw_msg
    if "declared as 'val'" in low or "can be 'val'" in low or "never written to" in low or "never modified" in low:
        return "CanBeVal", raw_msg
    if "return value" in low or "result of" in low:
        return "UnusedReturnValue", raw_msg
    if "opt-in" in low or "optin" in low:
        return "UnnecessaryOptInAnnotation", raw_msg
    if "explicit type argument" in low:
        return "RemoveExplicitTypeArguments", raw_msg
    return "kotlinc", raw_msg




def deduplicate_findings(findings: list[dict[str, Any]]) -> list[dict[str, Any]]:
    seen: dict[tuple[str, int, str], dict[str, Any]] = {}
    rank = {"FATAL": 5, "ERROR": 4, "WARNING": 3, "WEAK WARNING": 2, "INFO": 1, "INFORMATION": 1}
    for f in findings:
        rule = f.get("rule") or ""
        key = (f.get("file") or "", int(f.get("line") or 0), rule.lower())
        if key in seen:
            existing = seen[key]
            sources = set(existing["sources"])
            sources.add(f["source"])
            existing["sources"] = sorted(sources)
            if rank.get(f["severity"], 0) > rank.get(existing["severity"], 0):
                existing["severity"] = f["severity"]
        else:
            item = dict(f)
            item["sources"] = [f["source"]]
            seen[key] = item
    out = list(seen.values())
    for item in out:
        item["category"] = classify_finding(item)
    return out


def repo_label(repo: Path, workspace_root: Path) -> str:
    try:
        rel = repo.relative_to(workspace_root)
        return str(rel).replace("/", "__")
    except ValueError:
        return repo.name


