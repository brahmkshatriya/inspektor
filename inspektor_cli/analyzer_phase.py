from __future__ import annotations

import json
import subprocess
import tempfile
from pathlib import Path
from typing import Any

from .classification import classify_finding, is_generated_or_build, normalize_file_path
from .constants import ANALYZER_MAIN_CLASS
from .env import get_analyzer_classpath
from .scope import InspectionScope

# ---------------------------------------------------------------------------
# Standalone Kotlin PSI + Classpath Analyzer Phase
# ---------------------------------------------------------------------------

def run_analyzer_phase(
    repo: Path,
    repo_out: Path,
    java_bin: str,
    max_indent: int = 6,
    scope: InspectionScope | None = None,
) -> dict[str, Any]:
    out_json = repo_out / "analyzer.json"
    result: dict[str, Any] = {
        "status": "skipped",
        "files_parsed": 0,
        "files_checked": 0,
        "findings": [],
        "json": str(out_json),
        "log": str(repo_out / "analyzer.log"),
        "error": None,
    }
    cp = get_analyzer_classpath()
    if not cp:
        result["status"] = "missing-analyzer-dist"
        result["error"] = "Run './gradlew :analyzer:installDist' (or pass --rebuild) to build the analyzer"
        return result

    kmp_model = repo_out / "kmp-model.json"
    cp_file = repo_out / "classpath.txt"
    cmd = [
        java_bin,
        "-Xmx1024m",
        "-cp",
        cp,
        ANALYZER_MAIN_CLASS,
        str(repo),
        str(out_json),
        "--max-indent",
        str(max_indent),
    ]
    if kmp_model.is_file():
        cmd.extend(["--kmp-model", str(kmp_model)])
    if cp_file.is_file():
        cmd.extend(["--classpath", str(cp_file)])
    if scope is not None:
        if scope.files:
            scope_files_path = repo_out / "scope-files.txt"
            scope_files_path.write_text("\n".join(sorted(scope.files)) + "\n", encoding="utf-8")
            cmd.extend(["--files-from", str(scope_files_path)])
        for mod in sorted(scope.effective_modules):
            cmd.extend(["--module", mod if mod else ":"])
        for pkg in sorted(scope.packages):
            cmd.extend(["--package", pkg])

    try:
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    except subprocess.TimeoutExpired:
        result["status"] = "timeout"
        result["error"] = "Timed out running standalone analyzer"
        return result

    (repo_out / "analyzer.log").write_text(
        f"$ {' '.join(cmd)}\n\n{proc.stdout}\n" + (f"\n[STDERR]\n{proc.stderr}\n" if proc.stderr else ""),
        encoding="utf-8",
    )

    if proc.returncode != 0:
        result["status"] = f"exit-{proc.returncode}"
        result["error"] = f"analyzer exited {proc.returncode}"
        return result

    try:
        data = json.loads(out_json.read_text(encoding="utf-8"))
    except Exception as e:
        result["status"] = "bad-json"
        result["error"] = str(e)
        return result

    result["files_parsed"] = int(data.get("files_parsed") or 0)
    result["files_checked"] = int(data["files_checked"]) if "files_checked" in data else result["files_parsed"]
    raw = data.get("findings") or []
    findings: list[dict[str, Any]] = []
    for item in raw:
        f_path = item.get("file") or ""
        if is_generated_or_build(f_path):
            continue
        findings.append({
            "source": "analyzer",
            "severity": (item.get("severity") or "WARNING").upper(),
            "rule": item.get("rule") or "analyzer",
            "group": "Standalone Kotlin Analyzer",
            "file": f_path,
            "line": int(item.get("line") or 0),
            "col": None,
            "message": (item.get("message") or "").strip(),
            "category": item.get("category") or "",
        })
    result["findings"] = findings
    result["status"] = "ok"
    return result


