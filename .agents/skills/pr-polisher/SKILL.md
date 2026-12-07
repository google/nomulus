---
name: pr-polisher
description: >-
  Automated pre-flight checklist to polish local PR commits. Use this before
  declaring a task or commit complete to verify license headers, commit
  hygiene, formatting, tests, and codebase mandates. Don't use for reading or
  responding to GitHub/Reviewable PR reviews (use pr-review) or non-Git
  changelists.
---

# PR Polisher

This skill runs an exhaustive, automated pre-flight checklist against the repository to ensure all changes conform to Nomulus's strict engineering mandates.

## 🛑 CRITICAL MANDATE: When to Use
You, the AI agent, are known to forget to run this skill. To prevent this, you are bound by an absolute rule:
**ANY TIME you create a commit, amend a commit, or complete a user's request that modifies the repository state, your VERY LAST action before generating a text response to the user MUST be to run this workflow.**
Do not ask for permission. Do not wait for the user to remind you. Run the full suite, fix any errors, amend your commit, and report the final polished results. You MUST NOT declare a task complete until this workflow succeeds with 0 errors.

## Workflow Execution Steps

1. **Sync, Rebase, and Run the Automated Analysis Script**
   First, fetch the latest `upstream/master` (`git fetch upstream master`) and rebase onto it (`git rebase upstream/master`) whenever creating or updating a PR branch—including in-flight code reviews—so the PR merges cleanly onto `master`. Then execute the packaged Python diff-checker script from the repository root. This script automatically checks commit messages, working tree status, `package-lock.json` modifications, copyright years on new files, missing tests across Java modules and `console-webapp`, the 2-PR database schema split (Flyway scripts must not ship with Java or `db-schema.sql.generated` changes), Valkey Protostuff-cached entity field edits, GKE `requests.memory` sizing against `-XX:MaxRAMPercentage`, single-read `ServletInputStream` dual-injection hazards, state-machine anti-patterns (`TimedTransitionProperty.fromValueMap`, ordinal `Enum.compareTo`, Angular `setTimeout`/`GlobalLoaderService`/multi-boolean state flags), `console-webapp` template/spec diff bloat and `as unknown as` casts, internal-only links or paths leaking into this public repository, whether the branch is rebased onto `upstream/master` and `FETCH_HEAD` freshness, and a litany of anti-patterns using regex (e.g., fully-qualified names, incorrect clock injections, generic exception catching).

   ```bash
   python3 .agents/skills/pr-polisher/scripts/check_diff.py
   ```

2. **Apply Formatting Fixes If Step 1 Reports Errors**
   Step 1 (`check_diff.py`) already runs `./gradlew spotlessCheck javaIncrementalFormatCheck` (`spotless` checks `**/*.gradle`; `javaIncrementalFormat` runs Google Java Format and import sorting on changed Java lines). If it fails, apply fixes and re-run Checkstyle:
   ```bash
   ./gradlew spotlessApply javaIncrementalFormatApply
   ```

3. **Run Presubmits, Compilation, Checkstyle, and Tests**
   Ensure presubmits, compilation, Checkstyle (`checkstyleMain`/`checkstyleTest`), and tests pass. Use scoped compile targets for backend-only changes to avoid Docker image builds (`:core:buildToolImage`) and unnecessary `console-webapp` `npmInstallDeps` runs (which can dirty `console-webapp/package-lock.json` or fail on host Node.js mismatches):
   ```bash
   # Run presubmits (also executes check_diff_test.py and release script tests)
   ./gradlew runPresubmits

   # Verify backend compilation & Checkstyle (add :<module>:compileJava for sibling modules)
   ./gradlew :core:compileJava :core:compileTestJava :core:checkstyleMain :core:checkstyleTest
   # Run standard test suite if modifying core (add -x :console-webapp:buildConsoleWebapp if running :core:test)
   ./gradlew :core:standardTest

   # When modifying console-webapp/, also verify lint, formatting, and Vitest specs
   npm --prefix console-webapp run lint
   npm --prefix console-webapp run prettify:check
   npm --prefix console-webapp test
   ```

4. **Verify PR Scope and Extraneous Files (Line-by-Line Inspection)**
   You must carefully review the entirety of your changes (`git diff HEAD^` or `git diff --cached`). Examine every single file and line changed to explicitly verify that the change *belongs* in this PR. You MUST look for and revert:
   * **Irrelevant changes:** Formatting or refactoring in files unrelated to the PR's core purpose.
   * **Accidental files:** Test output files, temp scripts, plan files (e.g., `codebase_review_plan.md`), scratchpads, or anything else generated during your workflow that shouldn't be committed.
   * **Unintended side effects:** Changes to configuration files like `package-lock.json` unless explicitly required.

   Note: keeping a PR scoped applies to *unrelated* files—within files you already modify, unify identical types/helpers and extract repeated template blocks instead of copy-pasting parallel code (see `console-webapp/AGENTS.md` for frontend reuse guidance).

5. **Verify Test Coverage Additions (Line-by-Line Inspection)**
   While looking at all the diffs, thoroughly check every single line to determine if any test changes or additions are necessary. If you have modified existing logic, added new branches, added a null check, or added new public methods, you MUST manually verify that the corresponding `*Test.java` or `*.spec.ts` file covers these changes. Prefer parameterized cases (`it.each` / helpers) over copy-pasting long setup blocks. If the test file or specific test cases do not exist, you must create them. A code review is not thorough if it only checks for compilation.

6. **Verify Commit Description Accuracy**
   Re-read your commit message (`git log -1 --pretty=format:%B`). Compare it directly against the actual diff (`git diff HEAD^`) to verify that it completely and accurately describes ONLY the changes present in the commit.
   * If the scope of the PR changed during prompting, you MUST update the commit message to reflect the final state of the code.
   * Ensure that the primary purpose of the PR is mentioned first, and that no irrelevant or outdated changes from previous attempts are listed.
   * **Commit-message / PR-body parity:** The commit body and the GitHub PR description must BOTH contain the operational justification (why the change is needed) and, for new or changed commands, concrete CLI usage examples. Never leave this context in only one of the two.

7. **Verify `@Action` Reachability**
   If the diff adds or modifies a class annotated with `@Action`, confirm it is actually reachable in production:
   * It is wired into `core/src/main/java/google/registry/module/RequestComponent.java`.
   * Its path appears in `core/src/test/resources/google/registry/module/routing.txt` (update this golden file using the instructions printed by a failing `RequestComponentTest`).
   * Scheduled actions have a matching entry in the relevant `core/src/main/java/google/registry/config/files/tasks/cloud-scheduler-tasks-*.xml` files.

8. **Verify State-Machine and Serialization Hygiene**
   If the diff adds or modifies lifecycle fields (`Status`/`State`/`Stage` enums, nullable timestamps, `TimedTransitionProperty`, Netty handlers, cron/Cloud Tasks pipelines, or Angular view/edit/loading booleans):
   * Confirm multi-step states and transitions are explicit and centralized (Java 25 `sealed` projections + transitioners, `ImmutableMultimap` transition maps, or Angular Signal discriminated unions via `@switch`) rather than scattered `if` guards, ordinal `Enum.compareTo`, or orthogonal booleans.
   * Confirm no redundant persisted static `state` column is added to wall-clock time-projected entities (`Domain`, `Host`), and no non-`transient` field is added, removed, reordered, or retyped on Protostuff-cached entities (`UpdateAutoTimestampEntity`, `EppResource`, `DomainBase`, `Domain`, `BaseTransferObject`, `DomainTransferData`, `GracePeriodBase`, `GracePeriod`, `DomainDsDataBase`, `DomainDsData`, `HostBase`, `Host`) without a coordinated `@Tag` or cache key-prefix migration.
   * Confirm async pipelines have explicit failure states, return retryable HTTP codes (`503`, not `204`) when Cloud Tasks must retry, and keep external HTTP/email side effects outside DB transactions.

9. **Address Errors, Amend, and Re-Run (Iterative Checking)**
   If any script throws an error, if scope was reduced, if the commit message was inaccurate, or if formatting changes were applied, you must stage those fixes and amend your commit:
   ```bash
   git add -u
   git commit --amend # Or git commit --amend --no-edit if only files changed
   ```
   **CRITICAL:** You must loop back to Step 1 and run `python3 .agents/skills/pr-polisher/scripts/check_diff.py` again. Continue this loop of checking and amending until the script definitively returns `0 ERRORS`, the build/presubmits pass, and the working directory is perfectly clean. Do not assume your fixes worked without re-running the check.
