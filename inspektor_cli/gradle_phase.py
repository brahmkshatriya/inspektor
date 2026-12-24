from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path
from typing import Any

from .classification import (
    classify_finding,
    is_generated_or_build,
    normalize_file_path,
    parse_kotlinc_diagnostic,
)
from .constants import INIT_SCRIPT, KOTLIN_DIAG_RE
from .env import _find_build_daemon_pids, discover_android_home, stop_spawned_daemons
from .scope import (
    _SCAN_SKIP_DIRS,
    InspectionScope,
    compute_active_gradle_projects,
    find_owner_project_path,
    is_gradle_relevant_path,
    normalize_module_key,
    task_project_path,
)

# ---------------------------------------------------------------------------
# Gradle Phase (-Wextra + -Xrender-internal-diagnostic-names + Android Lint)
# ---------------------------------------------------------------------------

_METADATA_CACHE_VERSION = "v1"
_METADATA_CACHE_DIR = Path(tempfile.gettempdir()) / "inspektor-cache"


def _compute_gradle_metadata_fingerprint(
    repo: Path,
    java_home: str | None,
    android_home: str | None,
) -> str:
    h = hashlib.sha256()
    h.update(_METADATA_CACHE_VERSION.encode("utf-8"))
    h.update(f"\0{repo.resolve()}\0{java_home or ''}\0{android_home or ''}".encode("utf-8"))
    tracked: list[Path] = [INIT_SCRIPT]
    for name in ("settings.gradle", "settings.gradle.kts", "gradle.properties", "gradle/libs.versions.toml"):
        p = repo / name
        if p.is_file():
            tracked.append(p)
    for dirpath, dirnames, filenames in os.walk(repo):
        dirnames[:] = sorted(d for d in dirnames if d not in _SCAN_SKIP_DIRS)
        for fname in sorted(filenames):
            if fname in ("build.gradle", "build.gradle.kts"):
                tracked.append(Path(dirpath) / fname)
    for p in tracked:
        try:
            st = p.stat()
            h.update(f"\0{p}:{st.st_mtime_ns}:{st.st_size}".encode("utf-8"))
        except OSError:
            pass
    return h.hexdigest()


def _metadata_cache_path(repo: Path) -> Path:
    key = hashlib.sha256(str(repo.resolve()).encode("utf-8")).hexdigest()[:16]
    return _METADATA_CACHE_DIR / f"{repo.name}-{key}.json"


def _load_cached_gradle_metadata(repo: Path, fingerprint: str) -> dict[str, Any] | None:
    path = _metadata_cache_path(repo)
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        if isinstance(data, dict) and data.get("fingerprint") == fingerprint:
            return data
    except Exception:
        return None
    return None


def _save_cached_gradle_metadata(repo: Path, fingerprint: str, payload: dict[str, Any]) -> None:
    try:
        _METADATA_CACHE_DIR.mkdir(parents=True, exist_ok=True)
        data = dict(payload)
        data["fingerprint"] = fingerprint
        _metadata_cache_path(repo).write_text(json.dumps(data), encoding="utf-8")
    except Exception:
        pass


def select_kmp_compile_tasks(
    repo: Path,
    scope: InspectionScope,
    compile_tasks: list[str],
    compile_target_info: dict[str, dict[str, Any]],
    kmp_modules: dict[str, dict[str, Any]],
    module_dir_map: dict[str, str],
    all_targets: bool,
) -> list[str]:
    """For scoped KMP inspections, prefer fast JVM/Android targets when they already compile the scoped files."""
    if all_targets or not scope.is_scoped or not scope.files or not compile_target_info:
        return compile_tasks

    tasks_by_project: dict[str, list[str]] = defaultdict(list)
    for t in compile_tasks:
        tasks_by_project[task_project_path(t)].append(t)

    selected: list[str] = []
    for proj_path, proj_tasks in tasks_by_project.items():
        if len(proj_tasks) <= 1 or not any(t in compile_target_info for t in proj_tasks):
            selected.extend(proj_tasks)
            continue

        mod_rel = module_dir_map.get(proj_path, normalize_module_key(proj_path))
        mod_kmp = kmp_modules.get(mod_rel)
        dir_targets: dict[str, list[str]] = (mod_kmp or {}).get("dir_targets") or {}
        if not dir_targets:
            selected.extend(proj_tasks)
            continue

        proj_files = [
            rel for rel in scope.files
            if find_owner_project_path(rel, module_dir_map) == proj_path
        ]
        if not proj_files:
            selected.extend(proj_tasks)
            continue

        task_by_target: dict[str, str] = {}
        fast_targets: set[str] = set()
        for t in proj_tasks:
            info = compile_target_info.get(t)
            if info:
                t_name = str(info.get("target") or "")
                if t_name:
                    task_by_target[t_name] = t
                    if info.get("fast"):
                        fast_targets.add(t_name)

        needed_tasks: list[str] = []
        fallback_all = False
        for rel in proj_files:
            if (repo / rel).is_dir():
                matched_dirs = [
                    d for d in dir_targets
                    if rel == d or rel.startswith(d + "/") or d.startswith(rel + "/")
                ]
                if not matched_dirs:
                    fallback_all = True
                    break
                cov_targets: set[str] = set()
                for d in matched_dirs:
                    cov_targets.update(dir_targets[d])
            else:
                best_dir = ""
                for d in dir_targets:
                    if (rel == d or rel.startswith(d + "/")) and len(d) > len(best_dir):
                        best_dir = d
                if not best_dir:
                    if is_gradle_relevant_path(repo, rel) and fast_targets:
                        cov_targets = set(fast_targets)
                    else:
                        fallback_all = True
                        break
                else:
                    cov_targets = set(dir_targets[best_dir])

            runnable_cov = [t_name for t_name in cov_targets if t_name in task_by_target]
            if not runnable_cov:
                continue
            fast_cov = [t_name for t_name in runnable_cov if t_name in fast_targets]
            if fast_cov:
                for preferred in ("android", "androidMain", "jvm"):
                    if preferred in fast_cov:
                        chosen_t = task_by_target[preferred]
                        break
                else:
                    chosen_t = task_by_target[sorted(fast_cov)[0]]
                if chosen_t not in needed_tasks:
                    needed_tasks.append(chosen_t)
            else:
                for t_name in sorted(runnable_cov):
                    chosen_t = task_by_target[t_name]
                    if chosen_t not in needed_tasks:
                        needed_tasks.append(chosen_t)

        if fallback_all or not needed_tasks:
            selected.extend(proj_tasks)
        else:
            selected.extend(needed_tasks)
    return selected


def prepare_gradle_metadata(
    repo: Path,
    repo_out: Path,
    workspace_root: Path,
    java_home: str | None,
    use_cache: bool = True,
) -> dict[str, Any]:
    """Load or resolve Gradle task list, KMP source-set map, module map, and classpath."""
    meta: dict[str, Any] = {
        "status": "ok",
        "cached": False,
        "compile_tasks": [],
        "compile_target_info": {},
        "fresh_tasks": [],
        "lint_tasks": [],
        "kmp_modules": {},
        "module_kinds": {},
        "module_dir_map": {},
        "cp_entries": [],
        "kmp_model": None,
        "classpath_file": None,
        "classpath_entries": 0,
        "list_log": "",
        "error": None,
    }
    gradlew = repo / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not gradlew.is_file():
        meta["status"] = "no-gradlew"
        return meta

    env = os.environ.copy()
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = f"{java_home}/bin:{env.get('PATH', '')}"
    android_home = discover_android_home(workspace_root, repo)
    if android_home:
        env["ANDROID_HOME"] = android_home
        env["ANDROID_SDK_ROOT"] = android_home

    fingerprint = _compute_gradle_metadata_fingerprint(repo, java_home, android_home)
    cached = _load_cached_gradle_metadata(repo, fingerprint) if use_cache else None
    if cached is not None:
        meta["cached"] = True
        for k in (
            "compile_tasks",
            "compile_target_info",
            "fresh_tasks",
            "lint_tasks",
            "kmp_modules",
            "module_kinds",
            "module_dir_map",
            "cp_entries",
        ):
            if k in cached:
                meta[k] = cached[k]
    else:
        list_cmd = [
            str(gradlew),
            "-p",
            str(repo),
            "--init-script",
            str(INIT_SCRIPT),
            "listInspectableTasks",
            "-q",
            "--console=plain",
        ]
        log_lines = [f"$ {' '.join(list_cmd)}\n"]
        try:
            proc = subprocess.run(list_cmd, env=env, capture_output=True, text=True, timeout=300)
        except subprocess.TimeoutExpired:
            meta["status"] = "timeout-listing"
            meta["error"] = "Timed out listing tasks"
            meta["list_log"] = "".join(log_lines)
            return meta

        log_lines.append(proc.stdout)
        if proc.stderr:
            log_lines.append("\n[STDERR]\n" + proc.stderr)
        meta["list_log"] = "".join(log_lines)

        compile_tasks: list[str] = []
        compile_target_info: dict[str, dict[str, Any]] = {}
        fresh_tasks: list[str] = []
        lint_tasks: list[str] = []
        kmp_modules_sets: dict[str, dict[str, Any]] = {}
        module_kinds: dict[str, str] = {}
        module_dir_map: dict[str, str] = {}
        cp_entries: list[str] = []

        for line in proc.stdout.splitlines():
            line = line.strip()
            if line.startswith("COMPILE: "):
                compile_tasks.append(line[len("COMPILE: ") :].strip())
            elif line.startswith("COMPILE_TARGET: "):
                payload = line[len("COMPILE_TARGET: ") :].strip()
                parts = payload.split("|")
                if len(parts) == 3:
                    compile_target_info[parts[0]] = {"target": parts[1], "fast": parts[2].lower() == "true"}
            elif line.startswith("FRESH_TASK: "):
                fresh_tasks.append(line[len("FRESH_TASK: ") :].strip())
            elif line.startswith("LINT: "):
                lint_tasks.append(line[len("LINT: ") :].strip())
            elif line.startswith("MODULE_KIND: "):
                payload = line[len("MODULE_KIND: ") :].strip()
                if "|" in payload:
                    mod_rel, kind = payload.split("|", 1)
                    module_kinds[mod_rel] = kind
            elif line.startswith("MODULE_DIR: "):
                payload = line[len("MODULE_DIR: ") :].strip()
                if "|" in payload:
                    proj_path, mod_rel = payload.split("|", 1)
                    module_dir_map[proj_path] = mod_rel
            elif line.startswith("KMP_SRC: "):
                payload = line[len("KMP_SRC: ") :].strip()
                parts = payload.split("|")
                if len(parts) == 4:
                    mod_rel, t_name, _ss_name, dir_rel = parts
                    m_entry = kmp_modules_sets.setdefault(mod_rel, {"targets": set(), "dir_targets": {}})
                    m_entry["targets"].add(t_name)
                    m_entry["dir_targets"].setdefault(dir_rel, set()).add(t_name)
            elif line.startswith("CLASSPATH: "):
                cp_path = line[len("CLASSPATH: ") :].strip()
                if cp_path:
                    cp_entries.append(cp_path)

        kmp_modules = {
            mod_rel: {
                "targets": sorted(info["targets"]),
                "dir_targets": {d: sorted(ts) for d, ts in sorted(info["dir_targets"].items())},
            }
            for mod_rel, info in sorted(kmp_modules_sets.items())
        }
        unique_cp = list(dict.fromkeys(cp_entries))
        meta["compile_tasks"] = compile_tasks
        meta["compile_target_info"] = compile_target_info
        meta["fresh_tasks"] = list(dict.fromkeys(fresh_tasks))
        meta["lint_tasks"] = lint_tasks
        meta["kmp_modules"] = kmp_modules
        meta["module_kinds"] = dict(sorted(module_kinds.items()))
        meta["module_dir_map"] = module_dir_map
        meta["cp_entries"] = unique_cp

        if proc.returncode != 0 and not compile_tasks and not lint_tasks:
            meta["status"] = "list-failed"
            meta["error"] = f"listInspectableTasks exited {proc.returncode}"
        elif proc.returncode == 0:
            _save_cached_gradle_metadata(
                repo,
                fingerprint,
                {
                    "compile_tasks": meta["compile_tasks"],
                    "compile_target_info": meta["compile_target_info"],
                    "fresh_tasks": meta["fresh_tasks"],
                    "lint_tasks": meta["lint_tasks"],
                    "kmp_modules": meta["kmp_modules"],
                    "module_kinds": meta["module_kinds"],
                    "module_dir_map": meta["module_dir_map"],
                    "cp_entries": meta["cp_entries"],
                },
            )

    if meta["kmp_modules"] or meta["module_kinds"]:
        kmp_model_path = repo_out / "kmp-model.json"
        serializable = {
            "modules": meta["kmp_modules"],
            "module_kinds": meta["module_kinds"],
        }
        kmp_model_path.write_text(json.dumps(serializable, indent=2), encoding="utf-8")
        meta["kmp_model"] = str(kmp_model_path)

    if meta["cp_entries"]:
        cp_file = repo_out / "classpath.txt"
        cp_file.write_text("\n".join(meta["cp_entries"]) + "\n", encoding="utf-8")
        meta["classpath_file"] = str(cp_file)
        meta["classpath_entries"] = len(meta["cp_entries"])

    return meta


def run_gradle_phase(
    repo: Path,
    repo_out: Path,
    workspace_root: Path,
    java_home: str | None,
    rerun_compile: bool,
    fresh_jvm_compile: bool,
    scope: InspectionScope,
    pkg_cache: dict[Path, str],
    meta: dict[str, Any] | None = None,
    all_targets: bool = False,
    deep_lint: bool = False,
    skip_lint: bool = False,
    use_cache: bool = True,
) -> dict[str, Any]:
    if meta is None:
        meta = prepare_gradle_metadata(repo, repo_out, workspace_root, java_home, use_cache=use_cache)
    result: dict[str, Any] = {
        "status": meta.get("status", "skipped"),
        "cached_meta": bool(meta.get("cached", False)),
        "tasks": [],
        "findings": [],
        "lint_reports": [],
        "kmp_model": meta.get("kmp_model"),
        "classpath_file": meta.get("classpath_file"),
        "classpath_entries": meta.get("classpath_entries", 0),
        "module_dir_map": meta.get("module_dir_map") or {},
        "log": str(repo_out / "gradle.log"),
        "error": meta.get("error"),
    }
    if result["status"] in ("no-gradlew", "timeout-listing", "list-failed"):
        if meta.get("list_log"):
            (repo_out / "gradle.log").write_text(meta["list_log"], encoding="utf-8")
        return result

    gradlew = repo / ("gradlew.bat" if os.name == "nt" else "gradlew")
    env = os.environ.copy()
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = f"{java_home}/bin:{env.get('PATH', '')}"
    android_home = discover_android_home(workspace_root, repo)
    if android_home:
        env["ANDROID_HOME"] = android_home
        env["ANDROID_SDK_ROOT"] = android_home

    log_lines: list[str] = []
    if meta.get("list_log"):
        log_lines.append(meta["list_log"])
    elif meta.get("cached"):
        log_lines.append("# Reused cached listInspectableTasks metadata\n")

    compile_tasks: list[str] = list(meta.get("compile_tasks") or [])
    compile_target_info: dict[str, dict[str, Any]] = dict(meta.get("compile_target_info") or {})
    fresh_tasks: set[str] = set(meta.get("fresh_tasks") or [])
    lint_tasks: list[str] = [] if skip_lint else list(meta.get("lint_tasks") or [])
    kmp_modules: dict[str, dict[str, Any]] = meta.get("kmp_modules") or {}
    module_dir_map: dict[str, str] = meta.get("module_dir_map") or {}

    scope.resolve_modules_from_gradle(module_dir_map)
    active_projects = compute_active_gradle_projects(repo, scope, module_dir_map, pkg_cache)
    if active_projects is not None:
        compile_tasks = [t for t in compile_tasks if task_project_path(t) in active_projects]
        lint_tasks = [t for t in lint_tasks if task_project_path(t) in active_projects]

    compile_tasks = select_kmp_compile_tasks(
        repo=repo,
        scope=scope,
        compile_tasks=compile_tasks,
        compile_target_info=compile_target_info,
        kmp_modules=kmp_modules,
        module_dir_map=module_dir_map,
        all_targets=all_targets,
    )

    tasks = list(dict.fromkeys(compile_tasks + lint_tasks))
    result["tasks"] = tasks

    if not tasks:
        if active_projects is not None:
            result["status"] = "no-matching-tasks"
        else:
            result["status"] = "no-tasks"
        (repo_out / "gradle.log").write_text("".join(log_lines), encoding="utf-8")
        return result

    task_args: list[str] = []
    for t in tasks:
        task_args.append(t)
        if fresh_jvm_compile and not rerun_compile and t in fresh_tasks:
            task_args.append("--rerun")

    run_cmd = [
        str(gradlew),
        "-p",
        str(repo),
        "--init-script",
        str(INIT_SCRIPT),
        *task_args,
        "--continue",
        "--console=plain",
    ]
    if scope.is_scoped:
        run_cmd.append("-Pinspektor.scoped=true")
    if deep_lint:
        run_cmd.append("-Pinspektor.deepLint=true")
    if rerun_compile:
        run_cmd.append("--rerun-tasks")

    log_lines.append(f"\n$ {' '.join(run_cmd)}\n")
    try:
        run_proc = subprocess.run(run_cmd, env=env, capture_output=True, text=True, timeout=900)
    except subprocess.TimeoutExpired:
        result["status"] = "timeout"
        result["error"] = "Timed out running Gradle tasks"
        (repo_out / "gradle.log").write_text("".join(log_lines), encoding="utf-8")
        return result

    log_lines.append(run_proc.stdout)
    if run_proc.stderr:
        log_lines.append("\n[STDERR]\n" + run_proc.stderr)
    (repo_out / "gradle.log").write_text("".join(log_lines), encoding="utf-8")

    findings: list[dict[str, Any]] = []
    combined_out = run_proc.stdout + "\n" + run_proc.stderr
    for raw_line in combined_out.splitlines():
        line = raw_line.strip()
        m = KOTLIN_DIAG_RE.match(line)
        if m:
            f_path = m.group("file")
            if is_generated_or_build(f_path):
                continue
            sev = "ERROR" if m.group("sev") == "e" else "WARNING"
            rule_id, clean_msg = parse_kotlinc_diagnostic(m.group("msg").strip())
            rel_f = normalize_file_path(f_path, repo)
            if not scope.matches_file(repo, rel_f, pkg_cache, module_dir_map):
                continue
            findings.append({
                "source": "gradle",
                "severity": sev,
                "rule": rule_id,
                "group": "Kotlin Compiler (-Wextra)",
                "file": rel_f,
                "line": int(m.group("line")),
                "col": int(m.group("col")) if m.group("col") else None,
                "message": clean_msg,
            })

    ran_lint_by_project: dict[str, str] = {}
    for t in lint_tasks:
        ran_lint_by_project[task_project_path(t)] = t.rsplit(":", 1)[-1]
    if not ran_lint_by_project:
        lint_xmls: list[Path] = []
    else:
        all_xmls = sorted(repo.glob("**/build/reports/lint-results*.xml"))
        selected_xmls: list[Path] = []
        for p in all_xmls:
            owner = find_owner_project_path(p.relative_to(repo).as_posix(), module_dir_map) if module_dir_map else None
            if owner is not None and owner not in ran_lint_by_project:
                continue
            task_name = ran_lint_by_project.get(owner or "", "")
            if task_name == "lintAndroidMain" and p.name != "lint-results-androidMain.xml":
                continue
            if task_name == "lintDebug" and p.name != "lint-results-debug.xml":
                continue
            selected_xmls.append(p)
        lint_xmls = selected_xmls
    result["lint_reports"] = [str(p) for p in lint_xmls]
    for xml_path in lint_xmls:
        try:
            tree = ET.parse(xml_path)
            root = tree.getroot()
        except Exception:
            continue
        for issue in root.findall("issue"):
            issue_id = issue.attrib.get("id", "LintIssue")
            sev_raw = issue.attrib.get("severity", "Warning")
            sev = sev_raw.upper()
            category = issue.attrib.get("category", "Android Lint")
            msg = issue.attrib.get("message", "").strip()
            locs = issue.findall("location")
            if not locs:
                if not scope.matches_file(repo, "", pkg_cache, module_dir_map):
                    continue
                findings.append({
                    "source": "lint",
                    "severity": sev,
                    "rule": f"AndroidLint{issue_id}" if not issue_id.startswith("AndroidLint") else issue_id,
                    "group": category,
                    "file": "",
                    "line": 0,
                    "col": None,
                    "message": msg,
                })
            else:
                loc = locs[0]
                raw_file = loc.attrib.get("file", "")
                if is_generated_or_build(raw_file):
                    continue
                rel_lint = normalize_file_path(raw_file, repo)
                if not scope.matches_file(repo, rel_lint, pkg_cache, module_dir_map):
                    continue
                line_num = int(loc.attrib.get("line", "0") or "0")
                col_num = loc.attrib.get("column")
                findings.append({
                    "source": "lint",
                    "severity": sev,
                    "rule": f"AndroidLint{issue_id}" if not issue_id.startswith("AndroidLint") else issue_id,
                    "group": category,
                    "file": rel_lint,
                    "line": line_num,
                    "col": int(col_num) if col_num and col_num.isdigit() else None,
                    "message": msg,
                })

    result["findings"] = findings
    if run_proc.returncode == 0:
        result["status"] = "ok"
    else:
        result["status"] = f"exit-{run_proc.returncode}"
        result["error"] = f"Gradle exited {run_proc.returncode} (partial results parsed)"
    return result


