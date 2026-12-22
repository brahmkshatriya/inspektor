# inspektor

Fast, zero-IDE static code inspector for **Kotlin, Kotlin Multiplatform (KMP), Compose Multiplatform, and Android** repositories.

Combines four engines without requiring Android Studio, IntelliJ, Docker, or modifying any files in inspected projects:

1. **Gradle Compiler & Lint (`gradle-init/inspect-init.gradle`)**
   - Injects Kotlin `-Wextra` / `extraWarnings` + `-Xrender-internal-diagnostic-names` (exact compiler diagnostic IDs across Kotlin 2.x).
   - Runs Android Lint with extended bug/correctness checks (`WrongThread`, `GuardedBy`, `Immutable`, `NoOp`, `StopShip`, `UnusedResources`, `IconDuplicates`, `UseKtx`, `UseTomlInstead`, etc.).
   - Dynamically discovers host-runnable KMP targets, module kinds (`library` vs `app` from Maven/Gradle publishing plugins), full KMP source-set hierarchies (`KMP_SRC`), and resolved external `.jar`/`.klib`/Android/Kotlin-Native classpaths (Gradle 9 + configuration-cache safe).
2. **Standalone Kotlin PSI & Bytecode/KLIB Analyzer (`analyzer/`)**
   - Parses Kotlin sources with the official `kotlin-compiler-embeddable` PSI parser.
   - Indexes real dependency metadata via ASM 9 (`.jar`, `android.jar`, JDK `jrt:/modules/java.base`), `.kotlin_builtins`, and `KlibMetadataProtoBuf` (`.klib`) with an on-disk cache — discovering suspend functions, `@RequiresOptIn` markers/APIs, unannotated Java platform types, and external symbols with zero hardcoded API tables.
   - Checks KMP `expect`/`actual` coverage across all configured targets, coroutine cancellation/structured-concurrency hazards, unused symbols/imports/receivers/parameters, destructuring safety, KDoc links, ProGuard/R8 broad `-keep` rules, excessive indentation depth (`MaxIndentationDepth`), inline package-qualified names that should be imported (`UnnecessaryQualifiedName`), and Kotlin style/idiom inspections.
3. **Version Checker**
   - Checks `gradle-wrapper.properties` against Gradle releases and `gradle/libs.versions.toml` against Google Maven & Maven Central.
4. **Module Dependency Checker**
   - Detects unused `project(":...")` Gradle subproject dependencies.

## Quick Start

Requires **Python 3.10+** and **JDK 17+** (JDK 21 recommended). The first run automatically builds the analyzer distribution via `./gradlew :analyzer:installDist`.

```bash
# Inspect one or more repositories
./inspektor /path/to/repo1 /path/to/repo2

# Pre-commit: inspect only git-modified / staged files (scopes Gradle tasks automatically)
./inspektor /path/to/repo --changed
./inspektor /path/to/repo --staged

# Inspect an individual file, directory, module, or Kotlin package
./inspektor /path/to/repo/client/src/commonMain/kotlin/ui/App.kt
./inspektor /path/to/repo/client
./inspektor /path/to/repo --module :client,:host
./inspektor /path/to/repo --package ui.extensions
./inspektor /path/to/repo --file client/src/commonMain/kotlin/ui/App.kt

# Fast PSI-only check without invoking Gradle (~2s per repo)
./inspektor /path/to/repo --analyzer-only --offline

# Auto-discover dirty git repos in a workspace (excluding upstream forks)
./inspektor --workspace /path/to/workspace --exclude upstream-fork1,upstream-fork2

# CI mode: fail on errors or high-signal bugs and emit SARIF 2.1.0
./inspektor /path/to/repo --fail-on bug --sarif results.sarif

# Run built-in 43-rule self-test
./inspektor --self-test
```

## CLI Options

| Flag | Description |
| --- | --- |
| `repos...` | Repo, module, directory, or file path(s) to inspect (defaults to auto-discovering dirty git repos under `--workspace`) |
| `--workspace <dir>` | Workspace root used for dirty-repo discovery |
| `--exclude <list>` | Comma-separated repo names/paths to skip during auto-discovery |
| `--file <paths>` | Restrict inspection to specific file or directory path(s) (comma-separated or repeatable) |
| `--module <mods>` | Restrict inspection to Gradle module(s), e.g. `:client`, `apps/android` (comma-separated or repeatable) |
| `--package <pkgs>` | Restrict inspection to Kotlin package prefix(es), e.g. `ui.extensions` (comma-separated or repeatable) |
| `--changed` | Inspect only git-modified, staged, and untracked files (only compiles affected Gradle modules) |
| `--staged` | Inspect only git-staged files (ideal for pre-commit verification) |
| `--since <ref>` | Inspect files changed since git ref (e.g. `HEAD~1`, `main`) plus untracked files |
| `--config <path>` | Path to JSON config file (otherwise auto-loads `<repo>/.inspektor.json` if present) |
| `--disable <rules>` | Rule IDs to suppress (comma-separated or repeatable) |
| `--only <rules>` | Restrict output to specific rule IDs |
| `--max-indent <n>` | Maximum allowed indentation depth in Kotlin blocks (default: `6`; `0` disables `MaxIndentationDepth`) |
| `--fail-on <level>` | Exit with code `1` if findings meet or exceed `error`, `bug`, `unused`, `warning`, `style` (default: `none`) |
| `--sarif <path>` | Write SARIF 2.1.0 report to a custom path (also always written to `<out>/results.sarif`) |
| `--out <dir>` | Output directory for `report.md`, `summary.json`, `results.sarif`, and logs (default: `/tmp/inspektor-report`) |
| `--include-style` | Include `WEAK WARNING` / style findings in `report.md` and SARIF |
| `--gradle-only` / `--analyzer-only` | Run only the Gradle or standalone Kotlin PSI analyzer phase |
| `--offline` | Skip Maven Central / Google Maven / Gradle network version checks |
| `--fresh-compile` | Force `--rerun` on JVM/Android Kotlin compile tasks (incremental compilation is the default) |
| `--rerun-compile` | Pass `--rerun-tasks` to Gradle |
| `--all-targets` | Compile all host-runnable KMP targets even for scoped `commonMain` files |
| `--deep-lint` | Enable slower interprocedural Android Lint checks (`WrongThreadInterprocedural`) |
| `--no-lint` | Skip Android Lint tasks and run Kotlin compiler + PSI analyzer only |
| `--no-cache` | Bypass cached Gradle task/classpath metadata |
| `--keep-daemons` | Keep newly spawned Gradle and Kotlin compile daemons alive (default for single-repo runs) |
| `--stop-daemons` | Stop newly spawned Gradle and Kotlin compile daemons after inspection (default for multi-repo sweeps) |
| `--rebuild` | Force rebuilding `:analyzer:installDist` before running |
| `--self-test` | Verify all 43 baseline rules, rule filtering, exit codes, and SARIF export |

## Configuration (`.inspektor.json`)

Place an optional `.inspektor.json` in a repository root (or pass `--config`):

```json
{
  "disable": ["ConstPropertyName"],
  "only": [],
  "fail_on": "error",
  "max_indent": 6,
  "exclude_repos": [],
  "include_style": false
}
```

CLI flags override config values.

## GitHub Actions (SARIF Code Scanning)

```yaml
- name: Run inspektor
  run: ./inspektor . --fail-on error --sarif inspektor.sarif

- name: Upload SARIF
  if: always()
  uses: github/codeql-action/upload-sarif@v3
  with:
    sarif_file: inspektor.sarif
```

## Building & Testing the Analyzer Directly

```bash
./gradlew :analyzer:test :analyzer:installDist
```

## License

Apache License 2.0 — see [LICENSE](LICENSE).
