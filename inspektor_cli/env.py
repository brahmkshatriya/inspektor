from __future__ import annotations

import json
import os
import re
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

from .constants import ANALYZER_DIST_LIB, REPO_DIR

# ---------------------------------------------------------------------------
# Dynamic Environment Discovery & Analyzer Build
# ---------------------------------------------------------------------------

def _java_major_version(java_bin: Path) -> int:
    try:
        proc = subprocess.run([str(java_bin), "-version"], capture_output=True, text=True, timeout=5)
        first = (proc.stderr or proc.stdout).splitlines()[0] if (proc.stderr or proc.stdout) else ""
        m = re.search(r'"(\d+)(?:\.\d+)?', first)
        return int(m.group(1)) if m else 0
    except Exception:
        return 0


def discover_java_home() -> tuple[str | None, str]:
    """Discover a suitable JDK (prefer JDK 21 for Gradle compatibility, then highest 17+)."""
    candidates: list[tuple[int, Path]] = []

    env_home = os.environ.get("JAVA_HOME")
    if env_home:
        p = Path(env_home)
        if (p / "bin" / "java").is_file():
            maj = _java_major_version(p / "bin" / "java")
            if maj >= 17:
                candidates.append((maj, p))

    search_roots = [
        Path.home() / ".jdks",
        Path("/usr/lib/jvm"),
        Path("/opt"),
        Path("/Library/Java/JavaVirtualMachines"),
    ]
    for root in search_roots:
        if not root.is_dir():
            continue
        for child in sorted(root.iterdir()):
            for jhome in (child, child / "Contents" / "Home"):
                jbin = jhome / "bin" / "java"
                if jbin.is_file():
                    maj = _java_major_version(jbin)
                    if maj >= 17:
                        candidates.append((maj, jhome))

    which_java = shutil.which("java")
    if which_java:
        resolved = Path(which_java).resolve()
        jhome = resolved.parent.parent
        maj = _java_major_version(resolved)
        if maj >= 17:
            candidates.append((maj, jhome))

    if candidates:
        def rank(item: tuple[int, Path]) -> tuple[int, int]:
            maj, _ = item
            if maj == 21:
                return (3, maj)
            if 17 <= maj <= 24:
                return (2, maj)
            return (1, maj)

        _, best_home = max(candidates, key=rank)
        return str(best_home), str(best_home / "bin" / "java")

    if which_java:
        return None, which_java
    raise RuntimeError("Could not locate a Java 17+ runtime. Set JAVA_HOME or install a JDK.")


def discover_android_home(workspace_root: Path, repo: Path | None = None) -> str | None:
    """Discover Android SDK root from env vars, local.properties, or standard SDK paths."""
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val and Path(val).is_dir():
            return val

    prop_candidates: list[Path] = []
    if repo is not None:
        prop_candidates.append(repo / "local.properties")
    if workspace_root.is_dir():
        prop_candidates.extend(sorted(workspace_root.glob("*/local.properties")))
    for prop in prop_candidates:
        if not prop.is_file():
            continue
        try:
            for line in prop.read_text(encoding="utf-8", errors="ignore").splitlines():
                if line.strip().startswith("sdk.dir="):
                    sdk = line.split("=", 1)[1].strip().replace("\\:", ":").replace("\\\\", "\\")
                    if sdk and Path(sdk).is_dir():
                        return sdk
        except Exception:
            pass

    std_paths = [
        Path.home() / "Android" / "Sdk",
        Path.home() / "Library" / "Android" / "sdk",
        Path("/opt/android-sdk"),
        Path("/usr/lib/android-sdk"),
    ]
    for p in std_paths:
        if p.is_dir():
            return str(p)
    return None


def ensure_analyzer_built(java_home: str | None, force_rebuild: bool = False) -> bool:
    """Ensure the Gradle-packaged analyzer distribution is built under analyzer/build/install."""
    if not force_rebuild and ANALYZER_DIST_LIB.is_dir() and any(ANALYZER_DIST_LIB.glob("analyzer*.jar")):
        return True

    gradlew = REPO_DIR / ("gradlew.bat" if os.name == "nt" else "gradlew")
    if not gradlew.is_file():
        print(f"ERROR: Gradle wrapper not found at {gradlew}", file=sys.stderr)
        return False

    env = os.environ.copy()
    if java_home:
        env["JAVA_HOME"] = java_home
        env["PATH"] = f"{java_home}/bin:{env.get('PATH', '')}"

    print("[inspektor] Building analyzer distribution (:analyzer:installDist)...", flush=True)
    proc = subprocess.run(
        [str(gradlew), "-p", str(REPO_DIR), ":analyzer:installDist", "--console=plain"],
        env=env,
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        print(proc.stdout, file=sys.stderr)
        print(proc.stderr, file=sys.stderr)
        return False
    return ANALYZER_DIST_LIB.is_dir() and any(ANALYZER_DIST_LIB.glob("*.jar"))


def get_analyzer_classpath() -> str:
    """Build analyzer JVM classpath dynamically from the Gradle installDist lib/ directory."""
    if not ANALYZER_DIST_LIB.is_dir():
        return ""
    jars = sorted(ANALYZER_DIST_LIB.glob("*.jar"))
    return os.pathsep.join(str(j) for j in jars)


# ---------------------------------------------------------------------------
# Gradle & Kotlin Daemon Cleanup (prevents multi-repo daemon buildup)
# ---------------------------------------------------------------------------

_DAEMON_PROC_MARKERS = (
    "GradleDaemon",
    "kotlin-build-tools-compat",
    "KotlinCompileDaemon",
)


def _find_build_daemon_pids() -> set[int]:
    """Return PIDs of currently running Gradle / Kotlin compile daemons (Linux/macOS)."""
    if os.name == "nt":
        return set()
    try:
        proc = subprocess.run(["ps", "-eo", "pid,args"], capture_output=True, text=True, timeout=5)
        if proc.returncode != 0:
            return set()
        pids: set[int] = set()
        for line in proc.stdout.splitlines()[1:]:
            if "java" not in line:
                continue
            if any(m in line for m in _DAEMON_PROC_MARKERS):
                parts = line.strip().split(None, 1)
                if parts and parts[0].isdigit():
                    pids.add(int(parts[0]))
        return pids
    except Exception:
        return set()


def stop_spawned_daemons(baseline_pids: set[int], gradlew: Path | None = None, env: dict[str, str] | None = None) -> int:
    """Gracefully stop only Gradle/Kotlin daemons that were spawned after baseline_pids."""
    if gradlew is not None and gradlew.is_file():
        try:
            subprocess.run(
                [str(gradlew), "--stop", "-q"],
                env=env,
                capture_output=True,
                text=True,
                timeout=20,
            )
        except Exception:
            pass

    spawned = _find_build_daemon_pids() - baseline_pids
    if not spawned:
        return 0
    for pid in spawned:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            pass
    deadline = time.monotonic() + 3.0
    while time.monotonic() < deadline:
        remaining = _find_build_daemon_pids() & spawned
        if not remaining:
            break
        time.sleep(0.2)
    for pid in (_find_build_daemon_pids() & spawned):
        try:
            os.kill(pid, signal.SIGKILL)
        except OSError:
            pass
    return len(spawned)


# ---------------------------------------------------------------------------
# Config Loading & Rule Filtering
# ---------------------------------------------------------------------------

def load_config_file(path: Path | None) -> dict[str, Any]:
    if path is None or not path.is_file():
        return {}
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except Exception as e:
        print(f"Warning: failed to read config {path}: {e}", file=sys.stderr)
        return {}


def parse_rule_list(values: list[str] | None) -> set[str]:
    out: set[str] = set()
    for v in values or []:
        for tok in v.split(","):
            t = tok.strip()
            if t:
                out.add(t.lower())
    return out


def parse_csv_list(values: list[str] | None) -> list[str]:
    out: list[str] = []
    for v in values or []:
        for tok in v.split(","):
            t = tok.strip()
            if t:
                out.append(t)
    return out


