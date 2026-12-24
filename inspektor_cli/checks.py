from __future__ import annotations

import concurrent.futures
import json
import re
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path
from typing import Any

from .classification import is_generated_or_build
from .constants import VERSION

# Caches shared across all repos in a single run
_LATEST_GRADLE_CACHE: str | None = None
_LATEST_GRADLE_FETCHED = False
_MAVEN_META_CACHE: dict[tuple[str, str], list[str]] = {}
_GOOGLE_GROUP_CACHE: dict[str, dict[str, list[str]]] = {}


# ---------------------------------------------------------------------------
# Version Checking (AndroidLintGradleVersion, AndroidLintGradleDependency,
#                   AndroidLintNewerVersionAvailable)
# ---------------------------------------------------------------------------

def _http_get_text(url: str, timeout: float = 3.0) -> str | None:
    try:
        req = urllib.request.Request(url, headers={"User-Agent": f"inspektor/{VERSION}"})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            if resp.status == 200:
                return resp.read().decode("utf-8", errors="ignore")
    except Exception:
        return None
    return None


def _is_prerelease(v: str) -> bool:
    vl = v.lower()
    return any(tok in vl for tok in ("alpha", "beta", "rc", "dev", "snapshot", "milestone", "-m", "eap"))


def _ver_tuple(v: str) -> tuple[int, ...]:
    nums = re.findall(r"\d+", v.split("-")[0])
    return tuple(int(x) for x in nums) if nums else (0,)


def _find_newer_version(current: str, available: list[str]) -> str | None:
    if not available or _is_prerelease(current) or current.endswith("-local"):
        return None
    cur_t = _ver_tuple(current)
    stable = [v for v in available if not _is_prerelease(v) and _ver_tuple(v) > cur_t]
    if not stable:
        return None
    return max(stable, key=_ver_tuple)


def get_latest_gradle_version() -> str | None:
    global _LATEST_GRADLE_CACHE, _LATEST_GRADLE_FETCHED
    if _LATEST_GRADLE_FETCHED:
        return _LATEST_GRADLE_CACHE
    _LATEST_GRADLE_FETCHED = True
    txt = _http_get_text("https://services.gradle.org/versions/current", timeout=8.0)
    if txt:
        try:
            data = json.loads(txt)
            _LATEST_GRADLE_CACHE = data.get("version")
        except Exception:
            pass
    return _LATEST_GRADLE_CACHE


def fetch_maven_versions(group: str, artifact: str) -> list[str]:
    key = (group, artifact)
    if key in _MAVEN_META_CACHE:
        return _MAVEN_META_CACHE[key]
    is_google = group.startswith("androidx.") or group.startswith("com.android.") or group.startswith("com.google.android.")
    versions: list[str] = []
    if is_google:
        if group not in _GOOGLE_GROUP_CACHE:
            gpath = group.replace(".", "/")
            xml_txt = _http_get_text(f"https://dl.google.com/dl/android/maven2/{gpath}/group-index.xml", timeout=3.5)
            parsed: dict[str, list[str]] = {}
            if xml_txt:
                try:
                    root = ET.fromstring(xml_txt)
                    for child in root:
                        vers = child.attrib.get("versions", "")
                        if vers:
                            parsed[child.tag] = [v.strip() for v in vers.split(",") if v.strip()]
                except Exception:
                    pass
            _GOOGLE_GROUP_CACHE[group] = parsed
        versions = _GOOGLE_GROUP_CACHE.get(group, {}).get(artifact, [])
    if not versions:
        gpath = group.replace(".", "/")
        xml_txt = _http_get_text(f"https://repo1.maven.org/maven2/{gpath}/{artifact}/maven-metadata.xml", timeout=3.5)
        if xml_txt:
            try:
                root = ET.fromstring(xml_txt)
                versions = [el.text.strip() for el in root.findall(".//versions/version") if el.text]
            except Exception:
                pass
    _MAVEN_META_CACHE[key] = versions
    return versions


def parse_version_catalog(toml_path: Path) -> list[tuple[int, str, str, str]]:
    """Returns list of (line_no, group, artifact, version)."""
    text = toml_path.read_text(encoding="utf-8", errors="ignore")
    lines = text.splitlines()
    section = ""
    ver_map: dict[str, tuple[int, str]] = {}
    deps: list[tuple[int, str, str, str]] = []

    for idx, raw in enumerate(lines, start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if line.startswith("[") and line.endswith("]"):
            section = line[1:-1].strip()
            continue
        if section == "versions":
            m = re.match(r'^([A-Za-z0-9_.-]+)\s*=\s*"([^"]+)"', line)
            if m:
                ver_map[m.group(1)] = (idx, m.group(2))
        elif section == "libraries":
            mod_m = re.search(r'(?:module|group)\s*=\s*"([^"]+)"', line)
            if not mod_m:
                continue
            if "module" in line:
                mod = mod_m.group(1)
                if ":" not in mod:
                    continue
                group, artifact = mod.split(":", 1)
            else:
                group = mod_m.group(1)
                name_m = re.search(r'name\s*=\s*"([^"]+)"', line)
                if not name_m:
                    continue
                artifact = name_m.group(1)
            vref_m = re.search(r'version\.ref\s*=\s*"([^"]+)"', line)
            vinline_m = re.search(r'(?<!\.)version\s*=\s*"([^"]+)"', line)
            if vref_m and vref_m.group(1) in ver_map:
                v_line, ver = ver_map[vref_m.group(1)]
                deps.append((v_line, group, artifact, ver))
            elif vinline_m:
                deps.append((idx, group, artifact, vinline_m.group(1)))
    return deps


def run_version_checks(repo: Path, offline: bool = False) -> list[dict[str, Any]]:
    if offline:
        return []
    findings: list[dict[str, Any]] = []

    wrapper_props = repo / "gradle" / "wrapper" / "gradle-wrapper.properties"
    if wrapper_props.is_file():
        lines = wrapper_props.read_text(encoding="utf-8", errors="ignore").splitlines()
        latest_gradle = get_latest_gradle_version()
        if latest_gradle:
            for idx, line in enumerate(lines, start=1):
                m = re.search(r"gradle-([0-9]+\.[0-9]+(?:\.[0-9]+)?)-(?:bin|all)\.zip", line)
                if m:
                    cur = m.group(1)
                    if _ver_tuple(latest_gradle) > _ver_tuple(cur):
                        findings.append({
                            "source": "version",
                            "severity": "WARNING",
                            "rule": "AndroidLintGradleVersion",
                            "group": "Version Check",
                            "file": "gradle/wrapper/gradle-wrapper.properties",
                            "line": idx,
                            "col": None,
                            "message": f"A newer version of Gradle than {cur} is available: {latest_gradle}",
                            "category": "warning",
                        })
                    break

    toml_path = repo / "gradle" / "libs.versions.toml"
    if toml_path.is_file():
        deps = parse_version_catalog(toml_path)
        to_check = [
            (ln, g, a, v)
            for (ln, g, a, v) in deps
            if not v.endswith("-local") and not _is_prerelease(v)
        ]

        def _check_one(item: tuple[int, str, str, str]) -> dict[str, Any] | None:
            ln, g, a, v = item
            vers = fetch_maven_versions(g, a)
            newer = _find_newer_version(v, vers)
            if not newer:
                return None
            is_android = g.startswith("androidx.") or g.startswith("com.android.") or g.startswith("com.google.android.")
            rule = "AndroidLintGradleDependency" if is_android else "AndroidLintNewerVersionAvailable"
            return {
                "source": "version",
                "severity": "WARNING",
                "rule": rule,
                "group": "Version Check",
                "file": "gradle/libs.versions.toml",
                "line": ln,
                "col": None,
                "message": f"A newer version of {g}:{a} than {v} is available: {newer}",
                "category": "warning",
            }

        with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
            for res in ex.map(_check_one, to_check):
                if res is not None:
                    findings.append(res)

    return findings


# ---------------------------------------------------------------------------
# Module Dependency Checker (UnnecessaryModuleDependencyInspection)
# ---------------------------------------------------------------------------

def check_module_dependencies(repo: Path) -> list[dict[str, Any]]:
    findings: list[dict[str, Any]] = []
    build_files = [
        p for p in repo.glob("**/build.gradle.kts")
        if "/build/" not in str(p) and "/.gradle/" not in str(p)
    ]
    if len(build_files) < 2:
        return findings

    mod_dirs: dict[str, Path] = {}
    for bf in build_files:
        rel = bf.parent.relative_to(repo)
        if str(rel) == ".":
            continue
        mod_path = ":" + ":".join(rel.parts)
        mod_dirs[mod_path] = bf.parent

    mod_exports: dict[str, set[str]] = {}
    mod_pkgs: dict[str, set[str]] = {}
    decl_re = re.compile(r"^\s*(?:(?:public|internal|open|abstract|sealed|data|expect|actual|suspend|inline|value|enum|annotation)\s+)*(?:class|object|interface|fun|val|var|typealias)\s+([A-Za-z_][A-Za-z0-9_]*)", re.M)
    pkg_re = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)", re.M)
    proj_dep_re = re.compile(r'\b(?:implementation|api|compileOnly)\s*\(\s*project\(\s*"([^"]+)"\s*\)\s*\)')

    for mod_path, mdir in mod_dirs.items():
        exports: set[str] = set()
        pkgs: set[str] = set()
        for kt in mdir.glob("src/**/*.kt"):
            if "/test" in str(kt) or "Test/" in str(kt):
                continue
            txt = kt.read_text(encoding="utf-8", errors="ignore")
            for pm in pkg_re.finditer(txt):
                pkgs.add(pm.group(1))
            for dm in decl_re.finditer(txt):
                exports.add(dm.group(1))
        mod_exports[mod_path] = exports
        mod_pkgs[mod_path] = pkgs

    for mod_path, mdir in mod_dirs.items():
        bf = mdir / "build.gradle.kts"
        btxt = bf.read_text(encoding="utf-8", errors="ignore")
        blines = btxt.splitlines()
        src_text_parts: list[str] = []
        for kt in mdir.glob("src/**/*.kt"):
            src_text_parts.append(kt.read_text(encoding="utf-8", errors="ignore"))
        src_text = "\n".join(src_text_parts)
        if not src_text:
            continue
        rel_bf = str(bf.relative_to(repo))
        for idx, line in enumerate(blines, start=1):
            for m in proj_dep_re.finditer(line):
                dep = m.group(1)
                if not dep.startswith(":"):
                    dep = ":" + dep
                if dep not in mod_dirs or dep == mod_path:
                    continue
                target_pkgs = mod_pkgs.get(dep, set())
                target_exports = mod_exports.get(dep, set())
                if not target_pkgs and not target_exports:
                    continue
                pkg_used = any(p in src_text for p in target_pkgs)
                sym_used = any(re.search(rf"\b{re.escape(sym)}\b", src_text) for sym in list(target_exports)[:200])
                if not pkg_used and not sym_used:
                    findings.append({
                        "source": "moddep",
                        "severity": "WARNING",
                        "rule": "UnnecessaryModuleDependencyInspection",
                        "group": "Module Dependencies",
                        "file": rel_bf,
                        "line": idx,
                        "col": None,
                        "message": f"Module '{mod_path}' declares dependency on '{dep}' but no symbols/packages from it appear used",
                        "category": "warning",
                    })
    return findings


