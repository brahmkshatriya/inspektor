from __future__ import annotations

import os
import re
import subprocess
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .constants import CATEGORY_SEVERITY_ORDER

# ---------------------------------------------------------------------------
# Target & Scope Resolution (files, directories, modules, packages, git diff)
# ---------------------------------------------------------------------------

_SCAN_SKIP_DIRS = {
    "build", ".gradle", ".git", ".kotlin", ".idea", "node_modules", "generated", "compose-resources",
}
_PKG_DECL_RE = re.compile(r"^\s*package\s+([A-Za-z0-9_.`]+)")
_GRADLE_EXTS = {
    ".kt", ".kts", ".java", ".xml", ".gradle", ".pro", ".png", ".webp", ".jpg", ".jpeg", ".svg", ".jar", ".aar",
}
_ANALYZER_EXTS = {".kt", ".kts", ".pro"}
_VERSION_FILES = {"gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.properties"}


def normalize_module_key(raw: str) -> str:
    s = raw.strip().replace("\\", "/")
    if not s or s in (":", "."):
        return ""
    return s.lstrip(":").replace(":", "/").lstrip("./").strip("/")


def normalize_package_key(raw: str) -> str:
    s = raw.strip()
    if s.endswith(".*"):
        s = s[:-2]
    return s.strip(".")


def normalize_file_key(raw: str, repo: Path) -> str | None:
    s = raw.strip().replace("\\", "/")
    if not s:
        return None
    p = Path(s)
    candidates: list[Path] = []
    if p.is_absolute():
        candidates.append(p.resolve())
    else:
        candidates.append((repo / p).resolve())
        cwd_p = (Path.cwd() / p).resolve()
        if cwd_p.exists():
            candidates.append(cwd_p)
    for cand in candidates:
        try:
            rel = cand.relative_to(repo).as_posix()
            return "" if rel == "." else rel.strip("/")
        except ValueError:
            continue
    if not p.is_absolute():
        return s.lstrip("./").strip("/")
    return None


def task_project_path(task_path: str) -> str:
    """Return Gradle project path for a task path (e.g. ':client:compileKotlinJvm' -> ':client', ':compileKotlin' -> ':')."""
    if ":" not in task_path:
        return ":"
    prefix = task_path.rsplit(":", 1)[0]
    return prefix if prefix else ":"


def find_repo_root(target: Path) -> Path:
    """Walk up from a file or directory to locate its enclosing git/Gradle repository root."""
    start = target if target.is_dir() else target.parent
    cur = start.resolve()
    git_root: Path | None = None
    gradle_root: Path | None = None
    gradle_markers = ("gradlew", "gradlew.bat", "settings.gradle.kts", "settings.gradle")
    for candidate in (cur, *cur.parents):
        if gradle_root is None and any((candidate / m).is_file() for m in gradle_markers):
            gradle_root = candidate
        if (candidate / ".git").exists():
            git_root = candidate
            break
    if git_root is not None:
        if any((git_root / m).is_file() for m in gradle_markers):
            return git_root
        return gradle_root or git_root
    return gradle_root or cur


def read_source_package(file_path: Path, cache: dict[Path, str]) -> str:
    if file_path in cache:
        return cache[file_path]
    pkg = ""
    if file_path.is_file() and file_path.suffix in (".kt", ".java"):
        try:
            with file_path.open("r", encoding="utf-8", errors="ignore") as fh:
                for _ in range(64):
                    line = fh.readline()
                    if not line:
                        break
                    m = _PKG_DECL_RE.match(line)
                    if m:
                        pkg = m.group(1).replace("`", "").rstrip(";")
                        break
        except OSError:
            pass
    cache[file_path] = pkg
    return pkg


def is_gradle_relevant_path(repo: Path, rel: str) -> bool:
    p = repo / rel
    if p.is_dir():
        return True
    if p.suffix.lower() in _GRADLE_EXTS:
        return True
    norm = rel.replace("\\", "/")
    return "/res/" in norm or "/assets/" in norm or norm.endswith("AndroidManifest.xml")


def is_analyzer_relevant_path(repo: Path, rel: str) -> bool:
    p = repo / rel
    if p.is_dir():
        return True
    return p.suffix.lower() in _ANALYZER_EXTS


def get_git_changed_files(repo: Path, mode: str, since_ref: str | None = None) -> list[str]:
    """List existing repo-relative changed files for 'changed', 'staged', or 'since'."""
    changed: list[str] = []
    seen: set[str] = set()

    def _add(raw_rel: str) -> None:
        rel = raw_rel.strip().replace("\\", "/").lstrip("./").strip("/")
        if not rel or rel in seen:
            return
        if (repo / rel).is_file():
            seen.add(rel)
            changed.append(rel)

    if mode == "staged":
        proc = subprocess.run(
            ["git", "-C", str(repo), "diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z"],
            capture_output=True,
            text=False,
        )
        if proc.returncode == 0:
            for item in proc.stdout.split(b"\0"):
                if item:
                    _add(item.decode("utf-8", errors="replace"))
        return changed

    if mode == "since" and since_ref:
        proc = subprocess.run(
            ["git", "-C", str(repo), "diff", "--name-only", "--diff-filter=ACMR", "-z", since_ref],
            capture_output=True,
            text=False,
        )
        if proc.returncode == 0:
            for item in proc.stdout.split(b"\0"):
                if item:
                    _add(item.decode("utf-8", errors="replace"))
        untracked = subprocess.run(
            ["git", "-C", str(repo), "ls-files", "--others", "--exclude-standard", "-z"],
            capture_output=True,
            text=False,
        )
        if untracked.returncode == 0:
            for item in untracked.stdout.split(b"\0"):
                if item:
                    _add(item.decode("utf-8", errors="replace"))
        return changed

    proc = subprocess.run(
        ["git", "-C", str(repo), "status", "--porcelain=v1", "-z", "-uall"],
        capture_output=True,
        text=False,
    )
    if proc.returncode != 0:
        return changed
    entries = proc.stdout.split(b"\0")
    i = 0
    while i < len(entries):
        entry = entries[i]
        i += 1
        if len(entry) < 4:
            continue
        xy = entry[:2].decode("ascii", errors="ignore")
        path_bytes = entry[3:]
        if "R" in xy or "C" in xy:
            i += 1
        _add(path_bytes.decode("utf-8", errors="replace"))
    return changed


@dataclass
class InspectionScope:
    files: set[str] = field(default_factory=set)
    modules: set[str] = field(default_factory=set)
    packages: set[str] = field(default_factory=set)
    changed_mode: str | None = None
    empty_reason: str | None = None
    resolved_module_dirs: set[str] | None = None

    @property
    def is_scoped(self) -> bool:
        return bool(self.files or self.modules or self.packages or self.changed_mode or self.empty_reason)

    @property
    def effective_modules(self) -> set[str]:
        return self.resolved_module_dirs if self.resolved_module_dirs is not None else self.modules

    def describe(self) -> str:
        parts: list[str] = []
        if self.changed_mode:
            parts.append(self.changed_mode)
        if self.modules:
            mods = sorted(m if m else ":" for m in self.modules)
            parts.append(f"modules={mods}")
        if self.packages:
            parts.append(f"packages={sorted(self.packages)}")
        if self.files:
            if len(self.files) <= 3:
                parts.append(f"files={sorted(self.files)}")
            else:
                parts.append(f"files={len(self.files)}")
        if self.empty_reason:
            parts.append(f"({self.empty_reason})")
        return " ".join(parts) if parts else "full repo"

    def resolve_modules_from_gradle(self, module_dir_map: dict[str, str]) -> None:
        if not self.modules or not module_dir_map:
            return
        resolved: set[str] = set()
        for mod in self.modules:
            matched = False
            for proj_path, mod_rel in module_dir_map.items():
                if normalize_module_key(proj_path) == mod or normalize_module_key(mod_rel) == mod:
                    resolved.add(mod_rel)
                    matched = True
            if not matched:
                resolved.add(mod)
        self.resolved_module_dirs = resolved

    def matches_path(self, rel_path: str) -> bool:
        if not self.files:
            return True
        return any(rel_path == f or rel_path.startswith(f + "/") for f in self.files)

    def matches_module(self, rel_path: str, module_dir_map: dict[str, str] | None = None) -> bool:
        mods = self.effective_modules
        if not mods:
            return True
        if module_dir_map:
            owner_mod = find_owner_module_dir(rel_path, module_dir_map)
            if owner_mod is not None and owner_mod in mods:
                return True
        for m in mods:
            if m == "":
                if "/" not in rel_path or rel_path.startswith("src/"):
                    return True
            elif rel_path == m or rel_path.startswith(m + "/"):
                return True
        return False

    def matches_package(self, repo: Path, rel_path: str, pkg_cache: dict[Path, str]) -> bool:
        if not self.packages:
            return True
        pkg = read_source_package(repo / rel_path, pkg_cache)
        if not pkg:
            return False
        return any(pkg == p or pkg.startswith(p + ".") for p in self.packages)

    def matches_file(
        self,
        repo: Path,
        rel_path: str,
        pkg_cache: dict[Path, str],
        module_dir_map: dict[str, str] | None = None,
    ) -> bool:
        if self.empty_reason:
            return False
        if not self.is_scoped:
            return True
        if not rel_path:
            return not self.files and not self.packages
        if not self.matches_path(rel_path):
            return False
        if not self.matches_module(rel_path, module_dir_map):
            return False
        if not self.matches_package(repo, rel_path, pkg_cache):
            return False
        return True

    def needs_gradle(self, repo: Path) -> bool:
        if self.empty_reason:
            return False
        if not self.files:
            return True
        return any(is_gradle_relevant_path(repo, f) for f in self.files)

    def needs_analyzer(self, repo: Path) -> bool:
        if self.empty_reason:
            return False
        if not self.files:
            return True
        return any(is_analyzer_relevant_path(repo, f) for f in self.files)

    def needs_version_checks(self) -> bool:
        if self.empty_reason:
            return False
        if not self.is_scoped:
            return True
        if self.packages or self.modules:
            return False
        return any(f in _VERSION_FILES for f in self.files)

    def needs_moddeps(self, repo: Path) -> bool:
        if self.empty_reason or self.packages:
            return False
        if not self.files:
            return True
        return any((repo / f).is_dir() or f.endswith("build.gradle.kts") for f in self.files)


def find_owner_module_dir(rel_path: str, module_dir_map: dict[str, str]) -> str | None:
    best: str | None = None
    for mod_rel in module_dir_map.values():
        if mod_rel == "":
            if best is None:
                best = ""
        elif rel_path == mod_rel or rel_path.startswith(mod_rel + "/"):
            if best is None or len(mod_rel) > len(best):
                best = mod_rel
    return best


def find_owner_project_path(rel_path: str, module_dir_map: dict[str, str]) -> str | None:
    best_proj: str | None = None
    best_len = -1
    for proj_path, mod_rel in module_dir_map.items():
        if mod_rel == "":
            if best_len < 0:
                best_proj = proj_path
                best_len = 0
        elif rel_path == mod_rel or rel_path.startswith(mod_rel + "/"):
            if len(mod_rel) > best_len:
                best_proj = proj_path
                best_len = len(mod_rel)
    return best_proj


def find_files_matching_packages(
    repo: Path,
    packages: set[str],
    modules: set[str],
    files: set[str],
    pkg_cache: dict[Path, str],
) -> list[str]:
    matches: list[str] = []
    probe_scope = InspectionScope(files=set(files), modules=set(modules), packages=set(packages))
    for dirpath, dirnames, filenames in os.walk(repo):
        dirnames[:] = [d for d in dirnames if d not in _SCAN_SKIP_DIRS]
        for fname in filenames:
            if not (fname.endswith(".kt") or fname.endswith(".java")):
                continue
            full = Path(dirpath) / fname
            rel = full.relative_to(repo).as_posix()
            if probe_scope.matches_file(repo, rel, pkg_cache):
                matches.append(rel)
    return matches


def resolve_positional_targets(raw_targets: list[str]) -> list[tuple[Path, set[str], set[str]]]:
    """Resolve positional repo/module/dir/file paths into grouped (repo_root, pos_files, pos_modules) entries."""
    grouped: dict[Path, tuple[set[str], set[str]]] = {}
    order: list[Path] = []
    for raw in raw_targets:
        p = Path(raw).resolve()
        if not p.exists():
            raise FileNotFoundError(f"Path does not exist: {raw}")
        repo = find_repo_root(p)
        if repo not in grouped:
            grouped[repo] = (set(), set())
            order.append(repo)
        if p == repo:
            continue
        rel = p.relative_to(repo).as_posix().strip("/")
        pos_files, pos_modules = grouped[repo]
        if p.is_file():
            pos_files.add(rel)
        elif (p / "build.gradle.kts").is_file() or (p / "build.gradle").is_file():
            pos_modules.add(normalize_module_key(rel))
        else:
            pos_files.add(rel)
    return [(repo, grouped[repo][0], grouped[repo][1]) for repo in order]


def build_repo_scope(
    repo: Path,
    pos_files: set[str],
    pos_modules: set[str],
    cli_files: list[str],
    cli_modules: list[str],
    cli_packages: list[str],
    changed: bool,
    staged: bool,
    since_ref: str | None,
    pkg_cache: dict[Path, str],
) -> InspectionScope:
    files: set[str] = set(pos_files)
    for raw in cli_files:
        norm = normalize_file_key(raw, repo)
        if norm:
            files.add(norm)
    modules: set[str] = set(pos_modules) | {normalize_module_key(m) for m in cli_modules}
    packages: set[str] = {p for p in (normalize_package_key(x) for x in cli_packages) if p}

    changed_mode: str | None = None
    if staged:
        changed_mode = "staged"
        git_files = get_git_changed_files(repo, "staged")
    elif since_ref:
        changed_mode = f"since:{since_ref}"
        git_files = get_git_changed_files(repo, "since", since_ref)
    elif changed:
        changed_mode = "changed"
        git_files = get_git_changed_files(repo, "changed")
    else:
        git_files = None

    if git_files is not None:
        if not git_files:
            return InspectionScope(
                files=set(),
                modules=modules,
                packages=packages,
                changed_mode=changed_mode,
                empty_reason="0 changed files",
            )
        pre_mods = modules if all((m == "" or (repo / m).exists()) for m in modules) else set()
        pre_filter = InspectionScope(files=files, modules=pre_mods, packages=packages)
        matched_git = {f for f in git_files if pre_filter.matches_file(repo, f, pkg_cache)}
        if not matched_git:
            return InspectionScope(
                files=set(),
                modules=modules,
                packages=packages,
                changed_mode=changed_mode,
                empty_reason="0 matching changed files",
            )
        files = matched_git

    if packages and not files:
        pkg_files = find_files_matching_packages(repo, packages, modules, files, pkg_cache)
        if not pkg_files:
            return InspectionScope(
                files=set(),
                modules=modules,
                packages=packages,
                changed_mode=changed_mode,
                empty_reason="0 files in package(s)",
            )

    return InspectionScope(files=files, modules=modules, packages=packages, changed_mode=changed_mode)


def compute_active_gradle_projects(
    repo: Path,
    scope: InspectionScope,
    module_dir_map: dict[str, str],
    pkg_cache: dict[Path, str],
) -> set[str] | None:
    if not scope.is_scoped:
        return None
    if not module_dir_map:
        return None
    candidates: set[str] = set(module_dir_map.keys())

    if scope.modules:
        mod_matches = {
            proj
            for proj, mod_rel in module_dir_map.items()
            if normalize_module_key(proj) in scope.modules or normalize_module_key(mod_rel) in scope.modules
        }
        candidates &= mod_matches

    if scope.files:
        file_projects: set[str] = set()
        for rel in scope.files:
            if not is_gradle_relevant_path(repo, rel):
                continue
            owner = find_owner_project_path(rel, module_dir_map)
            if owner is not None:
                file_projects.add(owner)
            if (repo / rel).is_dir():
                for proj, mod_rel in module_dir_map.items():
                    if mod_rel == rel or mod_rel.startswith(rel + "/"):
                        file_projects.add(proj)
        candidates &= file_projects

    if scope.packages:
        pkg_files = find_files_matching_packages(repo, scope.packages, scope.effective_modules, scope.files, pkg_cache)
        pkg_projects: set[str] = set()
        for rel in pkg_files:
            owner = find_owner_project_path(rel, module_dir_map)
            if owner is not None:
                pkg_projects.add(owner)
        candidates &= pkg_projects

    return candidates


def filter_findings(
    findings: list[dict[str, Any]],
    disabled_rules: set[str],
    only_rules: set[str],
) -> list[dict[str, Any]]:
    if not disabled_rules and not only_rules:
        return findings
    out: list[dict[str, Any]] = []
    for f in findings:
        r = (f.get("rule") or "").lower()
        if only_rules and r not in only_rules:
            continue
        if disabled_rules and r in disabled_rules:
            continue
        out.append(f)
    return out


def should_fail(counts: Counter[str], fail_on: str) -> bool:
    if not fail_on or fail_on == "none":
        return False
    if fail_on not in CATEGORY_SEVERITY_ORDER:
        return False
    cutoff = CATEGORY_SEVERITY_ORDER.index(fail_on)
    return any(counts.get(cat, 0) > 0 for cat in CATEGORY_SEVERITY_ORDER[: cutoff + 1])


