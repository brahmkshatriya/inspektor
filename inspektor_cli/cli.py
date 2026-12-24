from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import sys
from collections import Counter
from pathlib import Path
from typing import Any

from .analyzer_phase import run_analyzer_phase
from .checks import check_module_dependencies, run_version_checks
from .classification import deduplicate_findings, detect_dirty_repos, repo_label
from .constants import CATEGORY_SEVERITY_ORDER, DEFAULT_WORKSPACE_ROOT, VERSION
from .env import (
    _find_build_daemon_pids,
    discover_android_home,
    discover_java_home,
    ensure_analyzer_built,
    load_config_file,
    parse_csv_list,
    parse_rule_list,
    stop_spawned_daemons,
)
from .gradle_phase import prepare_gradle_metadata, run_gradle_phase
from .reporting import build_sarif, compare_with_baseline, write_reports
from .scope import build_repo_scope, filter_findings, resolve_positional_targets, should_fail
from .self_test import run_self_test


def main() -> int:
    parser = argparse.ArgumentParser(
        prog="inspektor",
        description="Android-Studio-free Kotlin, KMP & Android code inspector (Gradle -Wextra + Android Lint + Kotlin PSI/Bytecode/KLIB analyzer).",
    )
    parser.add_argument(
        "repos",
        nargs="*",
        help="Repo, module, directory, or file path(s) to inspect (default: auto-discover dirty git repos in --workspace)",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {VERSION}")
    parser.add_argument("--workspace", type=Path, default=DEFAULT_WORKSPACE_ROOT, help="Workspace root for dirty-repo discovery")
    parser.add_argument("--config", type=Path, default=None, help="Path to JSON config file (default: <repo>/.inspektor.json if present)")
    parser.add_argument("--exclude", default="", help="Comma-separated repo names/paths to skip during auto-discovery")
    parser.add_argument("--dirty", action="store_true", help="Auto-detect dirty git repos under --workspace")
    parser.add_argument("--file", action="append", default=[], help="Restrict inspection to specific file or directory path(s) (comma-separated or repeatable)")
    parser.add_argument("--module", action="append", default=[], help="Restrict inspection to Gradle module(s), e.g. :client or apps/android (comma-separated or repeatable)")
    parser.add_argument("--package", action="append", default=[], help="Restrict inspection to Kotlin package prefix(es), e.g. ui.extensions (comma-separated or repeatable)")
    parser.add_argument("--changed", action="store_true", help="Inspect only git-modified, staged, and untracked files")
    parser.add_argument("--staged", action="store_true", help="Inspect only git-staged files (ideal for pre-commit checks)")
    parser.add_argument("--since", default=None, help="Inspect files changed since git ref (e.g. HEAD~1 or main) plus untracked files")
    parser.add_argument("--disable", action="append", default=[], help="Rule IDs to disable (comma-separated or repeatable)")
    parser.add_argument("--only", action="append", default=[], help="Only report these rule IDs (comma-separated or repeatable)")
    parser.add_argument(
        "--max-indent",
        type=int,
        default=None,
        help="Maximum allowed indentation depth in Kotlin blocks (default: 6; 0 disables MaxIndentationDepth)",
    )
    parser.add_argument(
        "--fail-on",
        choices=("none", *CATEGORY_SEVERITY_ORDER),
        default=None,
        help="Exit non-zero if any finding meets or exceeds this severity (error > bug > unused > warning > style)",
    )
    parser.add_argument("--sarif", type=Path, default=None, help="Also write SARIF 2.1.0 report to this path (always written to <out>/results.sarif)")
    parser.add_argument("--out", type=Path, default=Path("/tmp/inspektor-report"), help="Output directory for reports & logs")
    parser.add_argument("--include-style", action="store_true", help="Include style / WEAK WARNING items in report.md and SARIF")
    parser.add_argument("--gradle-only", action="store_true", help="Run only Gradle (-Wextra + Lint) phase")
    parser.add_argument("--analyzer-only", action="store_true", help="Run only standalone Kotlin PSI analyzer phase")
    parser.add_argument("--offline", action="store_true", help="Skip network Maven/Gradle version checks")
    parser.add_argument("--fresh-compile", action="store_true", help="Force --rerun on JVM/Android Kotlin compile tasks (default: incremental)")
    parser.add_argument("--no-fresh-compile", action="store_true", help="Use incremental JVM/Android Kotlin compilation (now the default)")
    parser.add_argument("--rerun-compile", action="store_true", help="Pass --rerun-tasks to Gradle")
    parser.add_argument("--all-targets", action="store_true", help="Compile all host-runnable KMP targets even for scoped commonMain files")
    parser.add_argument("--deep-lint", action="store_true", help="Enable slow interprocedural Android Lint checks (WrongThreadInterprocedural)")
    parser.add_argument("--no-lint", action="store_true", help="Skip Android Lint tasks and run Kotlin compiler + PSI analyzer only")
    parser.add_argument("--no-cache", action="store_true", help="Bypass cached Gradle task/classpath metadata")
    parser.add_argument("--keep-daemons", action="store_true", help="Keep newly spawned Gradle and Kotlin compile daemons alive after inspection")
    parser.add_argument("--stop-daemons", action="store_true", help="Stop newly spawned Gradle and Kotlin compile daemons after inspection (default for multi-repo sweeps)")
    parser.add_argument("--rebuild", action="store_true", help="Force rebuilding the analyzer Gradle distribution before running")
    parser.add_argument("--compare-baseline", type=Path, default=None, help="Compare first matching repo findings against an IDE JSON baseline dir")
    parser.add_argument("--self-test", action="store_true", help="Verify all 43/43 baseline rules, CLI filters, and SARIF output")
    args = parser.parse_args()

    java_home, java_bin = discover_java_home()
    workspace_root = args.workspace.resolve()
    initial_daemon_pids = _find_build_daemon_pids()

    try:
        if not args.gradle_only or args.self_test or args.rebuild:
            if not ensure_analyzer_built(java_home, force_rebuild=args.rebuild):
                print("ERROR: Failed to build analyzer distribution.", file=sys.stderr)
                return 2

        if args.self_test:
            return run_self_test(java_bin)

        global_cfg = load_config_file(args.config) if args.config else load_config_file(workspace_root / ".inspektor.json")
        cfg_excludes = set(global_cfg.get("exclude_repos") or [])
        cli_excludes = {tok.strip() for tok in args.exclude.split(",") if tok.strip()}
        excludes = cfg_excludes | cli_excludes

        if args.repos and not args.dirty:
            try:
                repo_targets = resolve_positional_targets(args.repos)
            except FileNotFoundError as e:
                print(f"ERROR: {e}", file=sys.stderr)
                return 2
        else:
            repo_targets = [(r, set(), set()) for r in detect_dirty_repos(workspace_root, excludes)]

        if not repo_targets:
            print("No repositories to inspect. Pass repo/module/file path(s) explicitly or run against a workspace with dirty git repos.", file=sys.stderr)
            return 1

        cli_files = parse_csv_list(args.file)
        cli_modules = parse_csv_list(args.module)
        cli_packages = parse_csv_list(args.package)
        cli_disabled = parse_rule_list(args.disable)
        cli_only = parse_rule_list(args.only)
        global_disabled = parse_rule_list(global_cfg.get("disable"))
        global_only = parse_rule_list(global_cfg.get("only"))
        include_style = args.include_style or bool(global_cfg.get("include_style", False))
        fail_on = args.fail_on if args.fail_on is not None else str(global_cfg.get("fail_on") or "none")

        args.out.mkdir(parents=True, exist_ok=True)
        results: dict[str, Any] = {"repos": {}}
        comparison: dict[str, Any] | None = None
        total_counts: Counter[str] = Counter()

        for repo, pos_files, pos_modules in repo_targets:
            pkg_cache: dict[Path, str] = {}
            repo_cfg = load_config_file(repo / ".inspektor.json") if not args.config else {}
            disabled_rules = global_disabled | parse_rule_list(repo_cfg.get("disable")) | cli_disabled
            only_rules = cli_only or parse_rule_list(repo_cfg.get("only")) or global_only
            if args.max_indent is not None:
                max_indent = max(0, args.max_indent)
            elif "max_indent" in repo_cfg:
                max_indent = max(0, int(repo_cfg["max_indent"]))
            elif "max_indent" in global_cfg:
                max_indent = max(0, int(global_cfg["max_indent"]))
            else:
                max_indent = 6

            scope = build_repo_scope(
                repo=repo,
                pos_files=pos_files,
                pos_modules=pos_modules,
                cli_files=cli_files,
                cli_modules=cli_modules,
                cli_packages=cli_packages,
                changed=args.changed,
                staged=args.staged,
                since_ref=args.since,
                pkg_cache=pkg_cache,
            )

            label = repo_label(repo, workspace_root)
            repo_out = args.out / label
            repo_out.mkdir(parents=True, exist_ok=True)
            print(f"=== Inspecting {label} ({repo}) ===", flush=True)
            if scope.is_scoped:
                print(f"  [Scope   ] {scope.describe()}", flush=True)

            g_res: dict[str, Any] = {
                "status": "skipped", "tasks": [], "lint_reports": [], "classpath_entries": 0,
                "module_dir_map": {}, "findings": [], "log": "",
            }
            a_res: dict[str, Any] = {"status": "skipped", "files_parsed": 0, "files_checked": 0, "findings": [], "log": ""}
            extra_findings: list[dict[str, Any]] = []

            if scope.empty_reason:
                g_res["status"] = "skipped-empty"
                a_res["status"] = "skipped-empty"
            else:
                run_gradle = not args.analyzer_only and scope.needs_gradle(repo)
                run_analyzer = not args.gradle_only and scope.needs_analyzer(repo)
                gradle_meta: dict[str, Any] | None = None
                if run_gradle:
                    gradle_meta = prepare_gradle_metadata(
                        repo, repo_out, workspace_root, java_home, use_cache=not args.no_cache,
                    )
                    scope.resolve_modules_from_gradle(gradle_meta.get("module_dir_map") or {})

                if run_gradle and run_analyzer:
                    cache_tag = " [cached meta]" if gradle_meta and gradle_meta.get("cached") else ""
                    print(f"  [Gradle  ] running...{cache_tag}", flush=True)
                    print("  [Analyzer] running in parallel...", flush=True)
                    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as ex:
                        g_fut = ex.submit(
                            run_gradle_phase,
                            repo,
                            repo_out,
                            workspace_root,
                            java_home,
                            args.rerun_compile,
                            args.fresh_compile and not args.no_fresh_compile,
                            scope,
                            pkg_cache,
                            gradle_meta,
                            args.all_targets,
                            args.deep_lint,
                            args.no_lint,
                            not args.no_cache,
                        )
                        a_fut = ex.submit(
                            run_analyzer_phase,
                            repo,
                            repo_out,
                            java_bin,
                            max_indent,
                            scope,
                        )
                        g_res = g_fut.result()
                        a_res = a_fut.result()
                    print(
                        f"  [Gradle  ] {g_res['status']} ({len(g_res['tasks'])} tasks, {len(g_res['lint_reports'])} lint XMLs, {g_res.get('classpath_entries', 0)} cp, {len(g_res['findings'])} raw findings)",
                        flush=True,
                    )
                    a_files_lbl = (
                        f"{a_res.get('files_checked', a_res['files_parsed'])}/{a_res['files_parsed']}"
                        if scope.is_scoped
                        else f"{a_res['files_parsed']}"
                    )
                    print(
                        f"  [Analyzer] {a_res['status']} ({a_files_lbl} files, {len(a_res['findings'])} raw findings)",
                        flush=True,
                    )
                else:
                    if run_gradle:
                        cache_tag = " [cached meta]" if gradle_meta and gradle_meta.get("cached") else ""
                        print(f"  [Gradle  ] running...{cache_tag}", flush=True)
                        g_res = run_gradle_phase(
                            repo,
                            repo_out,
                            workspace_root,
                            java_home,
                            args.rerun_compile,
                            args.fresh_compile and not args.no_fresh_compile,
                            scope,
                            pkg_cache,
                            gradle_meta,
                            args.all_targets,
                            args.deep_lint,
                            args.no_lint,
                            not args.no_cache,
                        )
                        print(
                            f"  [Gradle  ] {g_res['status']} ({len(g_res['tasks'])} tasks, {len(g_res['lint_reports'])} lint XMLs, {g_res.get('classpath_entries', 0)} cp, {len(g_res['findings'])} raw findings)",
                            flush=True,
                        )
                    elif not args.analyzer_only:
                        g_res["status"] = "skipped-scope"

                    if run_analyzer:
                        print("  [Analyzer] running...", flush=True)
                        a_res = run_analyzer_phase(repo, repo_out, java_bin, max_indent=max_indent, scope=scope)
                        a_files_lbl = (
                            f"{a_res.get('files_checked', a_res['files_parsed'])}/{a_res['files_parsed']}"
                            if scope.is_scoped
                            else f"{a_res['files_parsed']}"
                        )
                        print(
                            f"  [Analyzer] {a_res['status']} ({a_files_lbl} files, {len(a_res['findings'])} raw findings)",
                            flush=True,
                        )
                    elif not args.gradle_only:
                        a_res["status"] = "skipped-scope"

                should_stop_daemons = args.stop_daemons or (len(repo_targets) > 1 and not args.keep_daemons)
                if run_gradle and should_stop_daemons:
                    gradlew = repo / ("gradlew.bat" if os.name == "nt" else "gradlew")
                    stop_env = os.environ.copy()
                    if java_home:
                        stop_env["JAVA_HOME"] = java_home
                        stop_env["PATH"] = f"{java_home}/bin:{stop_env.get('PATH', '')}"
                    stop_spawned_daemons(initial_daemon_pids, gradlew, stop_env)

                module_dir_map: dict[str, str] = g_res.get("module_dir_map") or {}
                if not args.gradle_only:
                    ver_f = run_version_checks(repo, offline=args.offline) if scope.needs_version_checks() else []
                    mod_f = check_module_dependencies(repo) if scope.needs_moddeps(repo) else []
                    if scope.is_scoped:
                        ver_f = [f for f in ver_f if scope.matches_file(repo, f.get("file", ""), pkg_cache, module_dir_map)]
                        mod_f = [f for f in mod_f if scope.matches_file(repo, f.get("file", ""), pkg_cache, module_dir_map)]
                    extra_findings = ver_f + mod_f
                    print(f"  [Extras  ] versions={len(ver_f)} moddeps={len(mod_f)}", flush=True)

            merged = deduplicate_findings(g_res["findings"] + a_res["findings"] + extra_findings)
            merged = filter_findings(merged, disabled_rules, only_rules)
            counts = Counter(f["category"] for f in merged)
            total_counts.update(counts)

            results["repos"][label] = {
                "path": str(repo),
                "scope": scope.describe() if scope.is_scoped else None,
                "gradle": {k: v for k, v in g_res.items() if k not in ("findings", "module_dir_map")},
                "analyzer": {k: v for k, v in a_res.items() if k != "findings"},
                "counts": {cat: counts[cat] for cat in CATEGORY_SEVERITY_ORDER},
                "findings": merged,
            }
            print(
                f"  [Total   ] err={counts['error']} bug={counts['bug']} unused={counts['unused']} warn={counts['warning']} style={counts['style']}",
                flush=True,
            )

            if args.compare_baseline and comparison is None and args.compare_baseline.is_dir():
                if len(repo_targets) == 1 or label == "echo":
                    comparison = compare_with_baseline(args.compare_baseline, merged)
                    print(
                        f"  [Baseline] implemented={comparison['implemented_rules']}/{comparison['baseline_rules']} matched={comparison['matched_rules']}/{comparison['baseline_rules']}",
                        flush=True,
                    )

        summary_path, report_path, sarif_path = write_reports(args.out, results, include_style, comparison, args.sarif)
        print(f"\nSummary JSON: {summary_path}")
        print(f"Report MD   : {report_path}")
        print(f"SARIF 2.1.0 : {sarif_path}")

        if should_fail(total_counts, fail_on):
            print(f"\nFailing build: findings met or exceeded --fail-on={fail_on}", file=sys.stderr)
            return 1
        return 0
    finally:
        if not args.keep_daemons:
            stop_spawned_daemons(initial_daemon_pids)

