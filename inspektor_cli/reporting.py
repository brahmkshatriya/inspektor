from __future__ import annotations

import json
import xml.etree.ElementTree as ET
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .classification import is_generated_or_build
from .constants import ALL_43_BASELINE_RULES, AS_STALE_FP_RULES, VERSION

# ---------------------------------------------------------------------------
# SARIF 2.1.0 Export
# ---------------------------------------------------------------------------

def _sarif_level(category: str) -> str:
    if category == "error":
        return "error"
    if category in ("bug", "unused", "warning"):
        return "warning"
    return "note"


def build_sarif(results: dict[str, Any], include_style: bool) -> dict[str, Any]:
    repos_map: dict[str, Any] = results.get("repos") or {}
    multi_repo = len(repos_map) > 1
    rules_seen: dict[str, dict[str, Any]] = {}
    sarif_results: list[dict[str, Any]] = []

    for repo_name, data in repos_map.items():
        for f in data.get("findings") or []:
            cat = f.get("category") or "warning"
            if cat == "style" and not include_style:
                continue
            rule_id = f.get("rule") or "inspektor"
            level = _sarif_level(cat)
            if rule_id not in rules_seen:
                rules_seen[rule_id] = {
                    "id": rule_id,
                    "name": rule_id,
                    "shortDescription": {"text": rule_id},
                    "defaultConfiguration": {"level": level},
                    "properties": {"category": cat},
                }

            rel_file = (f.get("file") or "").replace("\\", "/")
            if not rel_file:
                uri = f"{repo_name}/build.gradle.kts" if multi_repo else "build.gradle.kts"
            elif rel_file.startswith("/"):
                uri = rel_file.lstrip("/")
            else:
                uri = f"{repo_name}/{rel_file}" if multi_repo else rel_file

            line_no = max(1, int(f.get("line") or 1))
            region: dict[str, Any] = {"startLine": line_no}
            if f.get("col"):
                region["startColumn"] = max(1, int(f["col"]))

            sarif_results.append({
                "ruleId": rule_id,
                "level": level,
                "message": {"text": (f.get("message") or rule_id).strip()},
                "locations": [
                    {
                        "physicalLocation": {
                            "artifactLocation": {"uri": uri},
                            "region": region,
                        }
                    }
                ],
                "properties": {
                    "repo": repo_name,
                    "category": cat,
                    "sources": f.get("sources") or [f.get("source", "")],
                },
            })

    return {
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "version": "2.1.0",
        "runs": [
            {
                "tool": {
                    "driver": {
                        "name": "inspektor",
                        "version": VERSION,
                        "informationUri": "https://github.com/brahmkshatriya/inspektor",
                        "rules": sorted(rules_seen.values(), key=lambda r: r["id"]),
                    }
                },
                "results": sarif_results,
            }
        ],
    }




def compare_with_baseline(baseline_dir: Path, merged_findings: list[dict[str, Any]]) -> dict[str, Any]:
    base_counts: Counter[str] = Counter()
    for jf in sorted(baseline_dir.glob("*.json")):
        if jf.name.startswith("."):
            continue
        try:
            data = json.loads(jf.read_text(encoding="utf-8"))
        except Exception:
            continue
        probs = data.get("problems", []) if isinstance(data, dict) else data
        probs = [p for p in probs if "/build/" not in (p.get("file") or "")]
        if probs:
            base_counts[jf.stem] = len(probs)

    our_counts: Counter[str] = Counter()
    our_sources: dict[str, set[str]] = defaultdict(set)
    for f in merged_findings:
        r = f.get("rule") or ""
        our_counts[r] += 1
        for s in f.get("sources", [f.get("source", "")]):
            our_sources[r].add(s)

    rows = []
    for rule, b_cnt in sorted(base_counts.items(), key=lambda x: -x[1]):
        o_cnt = our_counts.get(rule, 0)
        if o_cnt > 0:
            status = "matched"
        elif rule in AS_STALE_FP_RULES:
            status = "implemented (AS stale FP)"
        else:
            status = "missing"
        rows.append({
            "rule": rule,
            "baseline_count": b_cnt,
            "standalone_count": o_cnt,
            "sources": sorted(our_sources.get(rule, set())),
            "status": status,
        })
    matched = sum(1 for r in rows if r["status"] == "matched")
    implemented = sum(1 for r in rows if r["rule"] in ALL_43_BASELINE_RULES)
    extra_rules = sorted(
        [(r, c, sorted(our_sources[r])) for r, c in our_counts.items() if r not in base_counts],
        key=lambda x: -x[1],
    )
    return {
        "baseline_rules": len(rows),
        "implemented_rules": implemented,
        "matched_rules": matched,
        "rows": rows,
        "extra_rules": extra_rules,
    }


def write_reports(
    out_dir: Path,
    results: dict[str, Any],
    include_style: bool,
    comparison: dict[str, Any] | None,
    sarif_out: Path | None,
) -> tuple[Path, Path, Path]:
    summary_path = out_dir / "summary.json"
    report_path = out_dir / "report.md"
    default_sarif = out_dir / "results.sarif"

    if comparison is not None:
        results["baseline_comparison"] = comparison
    summary_path.write_text(json.dumps(results, indent=2), encoding="utf-8")

    sarif_doc = build_sarif(results, include_style)
    sarif_text = json.dumps(sarif_doc, indent=2)
    default_sarif.write_text(sarif_text, encoding="utf-8")
    final_sarif = default_sarif
    if sarif_out is not None and sarif_out.resolve() != default_sarif.resolve():
        sarif_out.parent.mkdir(parents=True, exist_ok=True)
        sarif_out.write_text(sarif_text, encoding="utf-8")
        final_sarif = sarif_out

    lines: list[str] = []
    lines.append("# Inspektor Report\n")
    lines.append(f"_Generated by `inspektor {VERSION}` — Gradle (`-Wextra` + `-Xrender-internal-diagnostic-names` + Android Lint) + Kotlin PSI/Bytecode/KLIB Analyzer + Version & Module-Dep Checkers._\n")
    lines.append("## Overview\n")
    lines.append("| Repo | Gradle | Lint XMLs | Classpath | Analyzer (files) | Errors | Bugs/Coroutines/Lint | Unused | Other Warnings | Style/Weak |")
    lines.append("| --- | --- | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: |")

    totals: Counter[str] = Counter()
    for name, data in results["repos"].items():
        c = data["counts"]
        for k, v in c.items():
            totals[k] += v
        g_status = data["gradle"]["status"]
        lint_n = len(data["gradle"].get("lint_reports") or [])
        cp_n = data["gradle"].get("classpath_entries") or 0
        parsed_n = data["analyzer"].get("files_parsed", 0)
        checked_n = data["analyzer"].get("files_checked", parsed_n)
        files_label = f"{checked_n}/{parsed_n}" if data.get("scope") and parsed_n else f"{parsed_n}"
        a_status = f"{data['analyzer']['status']} ({files_label})"
        lines.append(
            f"| `{name}` | {g_status} | {lint_n} | {cp_n} | {a_status} | {c['error']} | {c['bug']} | {c['unused']} | {c['warning']} | {c['style']} |"
        )
    lines.append(
        f"| **TOTAL** | | | | | **{totals['error']}** | **{totals['bug']}** | **{totals['unused']}** | **{totals['warning']}** | **{totals['style']}** |"
    )
    lines.append("")

    if comparison is not None:
        lines.append("## Baseline Coverage Comparison\n")
        lines.append(
            f"- **Rule implementation coverage:** **{comparison['implemented_rules']} / {comparison['baseline_rules']}** (verified by `--self-test`)\n"
            f"- **Live finding matches:** **{comparison['matched_rules']} / {comparison['baseline_rules']}**\n"
        )
        lines.append("| Rule | Baseline | Inspektor | Sources | Status |")
        lines.append("| --- | ---: | ---: | --- | --- |")
        for r in comparison["rows"]:
            srcs = "+".join(r["sources"]) if r["sources"] else "—"
            lines.append(f"| `{r['rule']}` | {r['baseline_count']} | {r['standalone_count']} | {srcs} | {r['status']} |")
        if comparison["extra_rules"]:
            lines.append("\n### Additional Rules Found Beyond Baseline\n")
            for r, c, srcs in comparison["extra_rules"][:25]:
                lines.append(f"- `{r}`: {c} ({'+'.join(srcs)})")
        lines.append("")

    for name, data in results["repos"].items():
        repo_path = data["path"]
        findings = data["findings"]
        lines.append(f"## {name}\n")
        if data.get("scope"):
            lines.append(f"- **Scope:** `{data['scope']}`")
        if data["gradle"].get("error"):
            lines.append(f"- **Gradle note:** {data['gradle']['error']} ([gradle.log](file://{data['gradle']['log']}))")
        if data["analyzer"].get("error"):
            lines.append(f"- **Analyzer note:** {data['analyzer']['error']} ([analyzer.log](file://{data['analyzer']['log']}))")
        if not findings:
            lines.append("- No findings reported.\n")
            continue

        grouped: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for f in findings:
            grouped[f["category"]].append(f)

        sections = [
            ("error", "Errors"),
            ("bug", "High-Signal Bugs, Coroutines & Lint"),
            ("unused", "Unused Symbols / Dead Code"),
            ("warning", "Other Warnings"),
        ]
        if include_style:
            sections.append(("style", "Style / Weak Warnings"))

        for cat_key, title in sections:
            items = grouped.get(cat_key, [])
            if not items:
                continue
            lines.append(f"\n### {title} ({len(items)})\n")
            for f in sorted(items, key=lambda x: (x.get("file", ""), x.get("line", 0))):
                rel_file = f.get("file", "")
                line_no = f.get("line", 0)
                if rel_file:
                    abs_file = Path(repo_path) / rel_file
                    loc_md = f"[{rel_file}:{line_no}](file://{abs_file}#L{max(1, line_no)})" if line_no else f"[{rel_file}](file://{abs_file})"
                else:
                    loc_md = "(project)"
                src = "+".join(f.get("sources", [f.get("source", "")]))
                rule = f.get("rule", "")
                msg = (f.get("message") or "").replace("\n", " ")
                lines.append(f"- **[{rule}]** ({src}) {loc_md} — {msg}")
        if not include_style and grouped.get("style"):
            lines.append(f"\n- _({len(grouped['style'])} style/weak warnings omitted; re-run with `--include-style` to display)_")
        lines.append("")

    report_path.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return summary_path, report_path, final_sarif

