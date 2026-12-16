# Kotlin Linter Gradle Plugin

Ultra-fast, standalone, zero-dependency Gradle plugin for linting Kotlin codebases in a single
buffered streaming pass (~20–40 ms on typical multi-module projects, < 100 ms on 1,000 files):

- **Cognitive Complexity (`kotlin:S3776`)**: pure Kotlin streaming lexer & recursive-descent
  complexity scorer running directly in the warm Gradle daemon (zero external dependencies,
  O(1) buffer memory even on multi-megabyte files).
- **Code Line Length**: O(1)-memory streaming scan executed simultaneously on every 16 KiB chunk
  as files are read once from disk, ignoring leading indentation, comments, and KDoc.
- **Unused Imports**: zero-allocation bitmask tracking across code, string templates (`$ident`),
  and KDoc links (`[Type]`, `@see [Type]`), ignoring wildcards (`*`) and Kotlin operator conventions.
- **Unused Functions**: detects dead `private` functions (including self-recursive dead functions)
  as well as cross-file unreferenced `internal`/`public` functions, excluding overrides, operators,
  abstract/interface contracts, `main`, test/framework entrypoints, and `@Suppress`.
- **Documentation (`checkKDoc`)**: ensures non-`override`, non-test functions carry complete KDoc
  (summary, `@param`, `@return` for non-`Unit` functions), forbids `@see` tags and KDoc on
  properties/constants/enum entries/constructor properties, and excludes all test source sets
  (`test`, `integrationTest`, `perfTest`, `testFixtures`).
- **Constant Placement (`checkConstantOrder`)**: ensures constants (`const val`,
  `UPPER_SNAKE_CASE` `val`, and constant-bearing `companion object` blocks) are placed before
  regular properties and methods.
- **Nested Class Placement (`checkNestedClassOrder`)**: ensures nested classes, interfaces, and
  non-companion objects (excluding `@Nested` test classes) are placed at the very start of their
  enclosing container.
- **Kotlin Style (`checkStyle`)**: enforces multi-line `if`/`else` layout, omits unnecessary `{}`
  on single-line `if`/`else` branches, `get()`/`set()` on new lines, expression body `=` starting
  on the following line with explicit return types (exempting `@Test`), forbids redundant `: Unit`
  return types, 4-space indentation and block/brace alignment, immutable `val` initializers over
  pure `get()` getters, merging consecutive `if (...) return` guards, single `.filter` calls,
  `filterNotNull()`/`mapNotNull` over `.filter { it != null }`, callable/method references over
  `{ it.member }` lambdas, chained calls after the first on new lines, and boolean condition operand
  limits (max 3 operands in `if`/`while`, one operand per line past 3).
- **Conventions (`checkConventions`)**: enforces `package` declarations, forbidden path segments,
  DTO conventions (`= null` defaults on nullable properties, one DTO class per file), `internal`
  top-level visibility on configured paths, test conventions (backtick names, `@DisplayName`, no return
  type on `@Test` methods, `@ExtendWith(MockKExtension::class)`, no direct `mockk()` outside builders),
  and configurable token-sequence forbidden patterns.

Designed to be embedded via Gradle `includeBuild` or extracted into its own Git repository and
mounted as a Git submodule across multiple projects.

## Usage in Any Gradle Project

### 1. Include the build (`settings.gradle.kts`)

```kotlin
pluginManagement {
    if (file("tools/kotlin-linter/settings.gradle.kts").isFile)
        includeBuild("tools/kotlin-linter")
}
```

### 2. Apply the plugin (`build.gradle.kts`)

```kotlin
plugins {
    id("kotlin-linter")
}
```

Optional configuration:

```kotlin
kotlinLinter {
    excludedDirectories.addAll("generated", "guidelines")
    failOnViolation.set(true)
    outputFormat.set("grouped") // grouped (default), flat, summary, json, compact-json
    // sourcePaths.from("src/main/kotlin") // optional, defaults to project root

    complexity {
        enabled.set(true)
        maxComplexity.set(15)
        suffixes.set(setOf(".kt"))
    }

    lineLength {
        enabled.set(true)
        maxLength.set(110)
        suffixes.set(setOf(".kt", ".kts"))
    }

    unusedImports {
        enabled.set(true)
        suffixes.set(setOf(".kt"))
    }

    unusedFunctions {
        enabled.set(true)
        checkPublic.set(true)
        suffixes.set(setOf(".kt"))
        // excludedPaths.addAll("models/src/main/kotlin")
    }

    kdoc {
        enabled.set(true)
        includePrivate.set(true)
        requireReturn.set(true)
        requireReturnForUnit.set(false)
        forbidSee.set(true)
        forbidOnProperties.set(true)
        excludeTestFiles.set(true)
        suffixes.set(setOf(".kt"))
    }

    constantOrder {
        enabled.set(true)
        suffixes.set(setOf(".kt"))
    }

    nestedClassOrder {
        enabled.set(true)
        suffixes.set(setOf(".kt"))
    }

    style {
        enabled.set(true)
        ifElseLayout.set(true)
        ifElseBraces.set(true)
        accessorNewLine.set(true)
        expressionBodyNewLine.set(true)
        explicitReturnType.set(true)
        redundantUnitReturnType.set(true)
        methodReference.set(true)
        chainedCallNewLine.set(true)
        indentation.set(true)
        immutableValGetter.set(true)
        mergeableIfReturn.set(true)
        consecutiveFilter.set(true)
        filterNotNull.set(true)
        maxConditionOperands.set(3)
        suffixes.set(setOf(".kt"))
    }

    conventions {
        enabled.set(true)
        requirePackage.set(true)
        forbidDtoNullableDefaults.set(true)
        oneDtoClassPerFile.set(true)
        requireBacktickTestNames.set(true)
        requireDisplayName.set(true)
        requireMockKExtension.set(true)
        forbidDirectMockK.set(true)
        forbidTestReturnType.set(true)
        // forbiddenPathSegments.add("/kotlin/com/example/")
        // internalPaths.add("database/src/main/kotlin/entities/")
        // forbid("no-legacy-api", "LegacyApi.call", message = "Use NewApi instead.")
        suffixes.set(setOf(".kt"))
    }
}
```

### 3. Run the tasks

```bash
# Unified single-pass linter (all 9 rules, 1 disk read per file; default format: grouped)
./gradlew lintKotlin
./gradlew -q lintKotlin --paths=jobs --explain
./gradlew -q lintKotlin --summary --no-fail
./gradlew -q lintKotlin --rules=kdoc,complexity --max-files=10 --no-fail
./gradlew -q lintKotlin --format=flat --no-fail
./gradlew -q lintKotlin --format=compact-json --no-fail
./gradlew -q lintKotlin --json --no-fail

# Individual rules
./gradlew checkComplexity --paths=jobs/src/main/kotlin/MyFile.kt --explain
./gradlew checkLineLength --paths=jobs,models --max-length=110
./gradlew checkUnusedImports
./gradlew checkUnusedFunctions --private-only
./gradlew checkKDoc
./gradlew checkConstantOrder
./gradlew checkNestedClassOrder
./gradlew checkStyle
./gradlew checkConventions
```

## Mounting as a Git Submodule

Add this repository as a Git submodule (use HTTPS so CI and Dependabot can fetch it without SSH keys):

```bash
git submodule add -b master https://github.com/Shikkanime/kotlin-linter.git tools/kotlin-linter
```

To keep the submodule automatically updated across projects, add the `gitsubmodules` ecosystem in `.github/dependabot.yml`:

```yaml
  - package-ecosystem: "gitsubmodules"
    directory: "/"
    schedule:
      interval: "daily"
      time: "10:00"
      timezone: "Europe/Paris"
    cooldown:
      default-days: 0
    assignees:
      - "Ziedelth"
```

## Shared GitHub Action

This repository provides a composite GitHub Action (`action.yml`) for running the linter in CI:

```yaml
jobs:
  kotlin-lint:
    name: Kotlin Linter
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v7
        with:
          submodules: true

      - name: Run Kotlin Linter
        uses: Shikkanime/kotlin-linter@master
```

Supported inputs:
- `java-version` (default `'25'`), `java-distribution` (default `'corretto'`), `setup-java` (default `'true'`)
- `task` (default `'lintKotlin'`), `args` (default `''`), `working-directory` (default `'.'`)
- `submodule-path` (default `'tools/kotlin-linter'`), `fail-on-violation` (default `'true'`)

## Portability & Testing

- **Zero runtime dependencies**: pure Kotlin stdlib — no Kotlin compiler version coupling and no
  classloader conflicts with `buildSrc`, KGP, AGP, or KSP.
- **Single-pass streaming I/O**: reads every file strictly once in 16 KiB chunks (handles
  multi-megabyte files without loading full file text into memory).
- **JVM compatibility**: bytecode targets JVM 17 (runs on JDK 17, 21, 25+).
- **Gradle Configuration Cache**: fully compatible (`org.gradle.configuration-cache=true`).
- **Tests & Benchmarks**: run `./gradlew test` (or `./gradlew -p tools/kotlin-linter test` from a parent project).
