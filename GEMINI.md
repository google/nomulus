# Nomulus Engineering Guide for Gemini

Core mandates, architectural patterns, and conventions for Nomulus. Review the whole file when editing to keep it coherent and non-redundant.

## Architecture Overview
- **Transaction Management:** Custom JPA wrapper; always use `tm()` (from `TransactionManagerFactory`).
- **Dependency Injection:** Dagger 2. `"cannot find symbol"` for `Dagger...` means annotation processing failed; fix core model compilation first (or `git checkout` a corrupted builder/component and re-apply surgically).
- **Value Types:** AutoValue and `ImmutableObject` (`Buildable` + nested `Builder`).
- **Temporal Logic:** `java.time` with `DateTimeUtils.START_INSTANT` (Unix Epoch) and `DateTimeUtils.END_INSTANT` (`Long.MAX_VALUE / 1000`).

## Core Mandates

### 1. Imports and Formatting
- **Addition / Removal:** Add the import for every new symbol. When removing the last usage of a symbol (e.g., an `@Inject Clock clock;` field), **immediately remove its import**.
- **No Redundant Qualifications:** NEVER use fully qualified class names (e.g., `java.time.temporal.ChronoUnit.DAYS`) when an import can be used. *Exception:* if the file already imports a class with the same simple name (e.g., `java.util.Date` and `java.sql.Date`), one must remain fully qualified.
- **Static Imports for Utilities:** Statically import methods from utility classes like `DateTimeUtils` or `CacheUtils` (e.g., `toInstant(...)`, not `DateTimeUtils.toInstant(...)`).
- **Checkstyle:** Proactively avoid common checkstyle errors (line length > 100, formatting, unused imports) when first writing code.
- **Formatting Tools:** Never hand-roll scripts or regexes to fix formatting. Run `./gradlew spotlessApply` (`*.gradle` files) and `./gradlew javaIncrementalFormatApply` (Java formatting and import sorting on changed lines; or `google-java-format --replace <files>`). Checkstyle runs via `checkstyleMain`/`checkstyleTest`.
- **License Headers:** New files use the current year (e.g., 2026). Existing files retain their original year.

### 2. Time and Precision
- **UTC:** Never use `ZoneId.of("UTC")`; use statically imported `ZoneOffset.UTC`.
- **Clock Injection:** Avoid `Instant.now()`, `OffsetDateTime.now()`, and `System.currentTimeMillis()`. Inject `google.registry.util.Clock` (production) or `google.registry.testing.FakeClock` (tests). Use `clock.nowDate()` for a UTC `LocalDate` and `clock.nowDateTime()` for a UTC `OffsetDateTime`.
- **Test Timestamps:** Prefer fixed constants (e.g., `Instant.parse("2024-03-27T10:15:30.105Z")`) over capturing `clock.now()` to avoid flakiness.
- **Serialization Precision (`.000Z`):** Format `Instant`s with statically imported `formatInstant(...)` from `DateTimeUtils`, never `Instant.toString()` (which drops `.000Z` for whole seconds). Keep this in mind when editing `.xml`/`.yaml` test data.

### 3. Dependency Injection (Dagger)
- **Concrete Types:** Dagger `inject` methods must use explicit concrete types; generic `inject(Command)` methods do not work.

### 4. Database Consistency
- **Top-Level Transactions:** Define `tm().transact(...)` at the highest level of the call chain (Action, Command, or Flow) so all work is atomic and covered by retries.
- **DAO Methods:** Never open transactions inside low-level DAO methods; use `tm().assertInTransaction()`.
- **`reTransact`:** Use `tm().reTransact(...)` for utility methods or Caffeine cache loaders reachable from both transactional and non-transactional paths (it joins an existing transaction or starts a new one). Test helpers may use `tm().reTransact(tm()::getTxTime)`, but NEVER `tm().transact(() -> tm().reTransact(...))`; when exact DB time is not needed, use a fixed static `Instant.parse(...)` constant. In production code, wrap the *caller* in a transaction instead of adding `reTransact()` around `getTxTime()`.
- **`tm()` vs. `replicaTm()`:** Transaction state lives in a static `ThreadLocal` shared by every `JpaTransactionManagerImpl`, so a `replicaTm()` call inside a `tm()` transaction (or vice versa) is a nested transaction on the *outer* database. Finish one before starting the other.
- **2-PR Schema Split:** Read `db/README.md` before any schema change. Never mix Flyway scripts (`db/src/main/resources/sql/flyway/V*.sql`) with Java ORM or `db-schema.sql.generated` changes in one PR; ship schema-only first (`flyway.txt`, `nomulus.golden.sql`, ER diagrams), then ORM/entity changes after prod deploy.

### 5. Java, Guava, and Nomulus Idioms
- **Compiler Warnings are Errors (`-Werror`):** `@SuppressWarnings` is not repeatable; merge suppressions: `@SuppressWarnings({"unchecked", "MustBeClosedChecker"})`.
- **Immutable Types:** Declare fields, variables, and return types as Guava immutable types (`ImmutableList<T>`, `ImmutableMap<K, V>`) and collect with `toImmutableList()` / `toImmutableMap()` rather than accumulating into `ArrayList` / `HashMap`.
- **Null Safety:** Prefer `Optional` for possibly-absent values; otherwise annotate with `javax.annotation.Nullable` (never another `Nullable`).
- **Fail Fast:** Validate inputs at the highest level (`Preconditions.checkArgument`) instead of passing invalid state deeper.
- **Exceptions:** Catch specific exceptions, never generic `Exception`/`Throwable` when a narrower type is expected. Never log and re-throw. In batch jobs, catch per item/chunk so one failure does not abort the batch.
- **Constructors:** No heavy logic, I/O, or external calls in constructors; use factory methods or startup routines.
- **Magic Numbers:** Document hardcoded limits with an inline comment explaining the rationale.
- **No Unnecessary Casts:** e.g., avoid `(Instant) fakeClock.now()` if it compiles without the cast.
- **Visibility:** Never write `/* package */`; leave the modifier blank for package-private.
- **Kubernetes JVM Flags:** When changing `JDK_JAVA_OPTIONS`, update every container in every manifest under `jetty/kubernetes/` and `proxy/kubernetes/` (some deployments have multiple containers) so all pods and rollbacks stay in parity.
- **Node Version:** Keep the `node` block in the root `build.gradle` and the Node install in `release/builder/build.sh` on the same version.
- **Release Scripts:** Write new `release/` scripts over ~50-100 lines, or any
  with loops, retries, JSON, HTTP, or non-trivial parsing, in stdlib-only
  Python 3 (3.9-compatible, no new third-party dependencies) with `unittest`
  tests named `*_test.py` (auto-discovered by `config/presubmits.py`). Reuse
  `release/polling.py` for polling loops, and keep Bash only for short linear
  wrappers.

### 6. Explicit State Machines and Lifecycle Design
- **Model Multi-Step Lifecycles Explicitly:** Whenever an entity, protocol handler, async pipeline, or UI flow has 3+ states or coupled lifecycle fields (status sets + nullable timestamps, Netty connection phases, multi-step cron/Beam/GCS stages, or Angular view/edit/async states), model states and legal transitions explicitly using native language constructs—Java 25 `sealed interface` + `record` + exhaustive `switch`, Guava `ImmutableMultimap`/`ImmutableTable` transition maps, or Angular Signal discriminated unions rendered via `@switch`. Do not add third-party FSM frameworks, scatter state across orthogonal booleans or nullable timestamp constellations, or gate stage transitions with ordinal `Enum.compareTo`.
- **Netty Lifecycles & Retry Buffers:** Model Netty connection, relay, and quota phases with explicit state types, bundle rotated TLS key/certificate/`SslContext` atomically under one supplier (never split expiration timers), call `ByteBufHolder.retainedDuplicate()` (never `retain()`) before retryable outbound Netty writes so retries do not share a mutated `readerIndex`, and cover stateful handlers in full-pipeline `LocalChannel` tests. (See `core/AGENTS.md` for EPP entity, Valkey Protostuff, and async pipeline lifecycle rules, and `console-webapp/AGENTS.md` for Angular Signal/RxJS rules.)

## Testing
- **Mandatory Proactive Testing:** Write and update tests alongside every code change without being asked. New features, bug fixes, and logic changes require coverage in the corresponding `*Test.java` (including edge cases).
- **Empirical Reproduction:** Before fixing a bug, write a test that reproduces it.
- **FakeClock and Sleeper:** Use them for any timeout, delay, or expiration logic; never `Thread.sleep()`.
- **Base Classes:** Leverage `CommandTestCase`, `EppToolCommandTestCase`, etc., for consistent setup.
- **Sub-`INFO` Log Assertions (`Level.FINE`):** JUL defaults to `Level.INFO` in tests, silently dropping `FINE` logs before reaching `TestLogHandler`. Lower the logger in `@BeforeEach` (`JdkLoggerConfig.getConfig(MyClass.class).setLevel(Level.FINE)`) and always reset `.setLevel(null)` alongside `removeHandler(...)` in `@AfterEach` so logger state never leaks across tests.
- **Truth:** Prefer `.hasValue(...)` over `.isEqualTo(Optional.of(...))`.
- **JVM Reuse:** `:core:standardTest` reuses JVMs across test classes, so static state and `System.setProperty` values leak between tests. Give static singletons a `resetForTesting()` hook, publish shared state through a single `volatile` field, and validate inputs before mutating global properties.
- **Gradle Test Tasks:** In `core`, run `./gradlew :core:standardTest` first (faster than `:core:test`, which adds `fragileTest` and `:console-webapp:buildConsoleWebapp`); pass `-x :console-webapp:buildConsoleWebapp` when running `:core:test` or `:core:fragileTest` on backend-only changes.
- **SQL Integration:** Whenever a schema, Flyway script, or JPA entity changes, also run `./gradlew :db:test` and `./gradlew :core:sqlIntegrationTest`.

## Build Strategy
- **Compile Before Testing:** For backend-only changes, run `./gradlew :core:compileJava :core:compileTestJava :core:checkstyleMain :core:checkstyleTest` (and `:<module>:compileJava :<module>:compileTestJava` for touched sibling modules like `:proxy`, `:networking`, `:prober`, `:jetty`, `:util`). Avoid bare `:core:build` or root `build` for backend-only edits because `:core:build` triggers Docker `:core:buildToolImage` and root `build` triggers `console-webapp` `npmInstallDeps` (which can dirty `console-webapp/package-lock.json` or fail on host Node.js version mismatches). Run `./gradlew build -x test` when `console-webapp/` is modified.
- **Package Lock:** Revert `console-webapp/package-lock.json` (`git checkout console-webapp/package-lock.json`) before committing unless NPM dependencies intentionally changed.
- **Formatting Failures:** Never declare success if `spotlessCheck`, `javaIncrementalFormatCheck`, `checkstyleMain`/`checkstyleTest`, or tests fail. Run `./gradlew spotlessApply javaIncrementalFormatApply` and re-verify.

## Project Dependencies
- **Common Module:** Modules using `Clock` or other core utilities (e.g., `load-testing`) need `implementation project(':common')` in their `build.gradle`.
- **Updating Dependencies:** Follow this sequence exactly:
  1. Modify `dependencies.gradle`.
  2. Run `./gradlew dependencies --write-locks --update-locks '*:*'` to regenerate all Gradle lockfiles.
  3. Run `./gradlew clean build` against the new dependency tree. If APIs or output formats changed, **fix our codebase** to comply; only revert or cap the version if the required changes are prohibitively complex or out of scope.
  4. Commit `dependencies.gradle` and every modified lockfile. Run `git status` and confirm no modified or untracked `*.lockfile` (including `buildscript-gradle.lockfile`) remains.

## Search and Discovery
- This project is hosted on GitHub. Search it with local tools such as `git grep` or `grep`, not monorepo code search tools.

## Source Control and Pull Requests
- **Public Repository:** Never commit internal-only links, hostnames, file paths, or shortlinks. Bug-tracker references such as `b/123` are fine.
- **Sync & Rebase onto `upstream/master`:** Fetch the latest `upstream/master` (`git fetch upstream master`) before branching and run `git rebase upstream/master` whenever creating a PR or amending/pushing changes (including in-flight code review fixes) so branches merge cleanly. Do not spontaneously rebase untouched, already-approved PRs unless GitHub blocks merging.
- **One Commit Per PR:** Create one commit for the branch's work and amend follow-up fixes (`git commit --amend --no-edit`).
- **Commit Message Style:** Subject at most 50 characters, capitalized, no trailing punctuation. Open the body with 2–4 plain-English sentences stating **why** the change is being made, what problem, waste, or risk exists today, and **what concrete outcome improves**—before naming classes, flags, or implementation mechanics ("what"/"how"), including operational justification and CLI usage examples where relevant.
- **Completion Verification:** After every commit or amend, run `git status` and confirm `nothing to commit, working tree clean` before declaring work complete.
- **Diff Review:** Review the full branch diff before finalizing and revert formatting-only edits in unrelated files.
- **Default Push Gate:** Unless overridden by a user-level rule or an explicit user directive to open/update a PR, stop at the local commit (`git commit`), report the SHA and `git status`, and ask before running `git push` (use `--force-with-lease` when force-pushing an amended branch). Never chain `git push` (or any remote transfer) with `git commit` via `&&`, `||`, or `;`—run every remote transfer as a standalone command.
- **`gh` CLI:** Use `gh` for all GitHub operations. Never expose tokens or credentials in commands.
- **PR Reviews & Feedback:** Use the `pr-review` skill (`.agents/skills/pr-review/SKILL.md`) when reading or responding to GitHub/Reviewable comments, syncing PR descriptions, or conducting code reviews.

## Pre-Commit Verification
Before responding after any commit or amend, run the `pr-polisher` skill (`.agents/skills/pr-polisher/SKILL.md`): `python3 .agents/skills/pr-polisher/scripts/check_diff.py`, `./gradlew runPresubmits`, and scoped build/tests per Build Strategy. Fix errors, amend, and confirm `0` errors and a clean `git status`.

## Common Pitfalls & Efficiency
- **Large-File Edits:** Include generous surrounding context when editing files with many similar signatures (e.g., `Tld.java`, `DomainBase.java`).
- **Turn Minimization & Delegation:** Aim for checkstyle-clean code on the first pass; use sub-agents for batch refactoring or high-volume output.
- **Markdown Measurement:** Measure Markdown line lengths programmatically (`awk '{print length($0)}'`) rather than estimating.
- **Continuous Improvement:** When hitting recurring tool/script friction, false positives, or repeated corrections, proactively propose a targeted fix to `GEMINI.md`, `.agents/skills/`, or an automated check (asking before editing meta-files during an unrelated task).
