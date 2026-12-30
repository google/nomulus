#!/usr/bin/env python3
# Copyright 2026 The Nomulus Authors. All Rights Reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import subprocess
import re
import sys
import datetime
import os
import time

# Color codes
RED = "\033[91m"
YELLOW = "\033[93m"
GREEN = "\033[92m"
RESET = "\033[0m"

errors_found = 0
warnings_found = 0

SCRIPT_PATH = ".agents/skills/pr-polisher/scripts/check_diff.py"

# Modules whose src/main Java changes should be accompanied by test changes.
TESTED_MODULES = (
    "common", "core", "db", "networking", "prober", "proxy", "release", "util")

FLYWAY_SCRIPT_PATTERN = re.compile(r'^db/src/main/resources/sql/flyway/V[^/]*\.sql$')
JPA_ENTITY_PATTERN = re.compile(r'^\s*@(Entity|Embeddable|MappedSuperclass)\b', re.MULTILINE)

# Entities and embedded types serialized to Valkey via Protostuff RuntimeSchema
# without @Tag annotations (SimplifiedJedisClient). Changing non-transient field
# layouts breaks N/N+1 rolling upgrades unless @Tag or cache key prefixes migrate first.
PROTOSTUFF_CACHED_FILES = frozenset((
    "core/src/main/java/google/registry/model/EppResource.java",
    "core/src/main/java/google/registry/model/UpdateAutoTimestampEntity.java",
    "core/src/main/java/google/registry/model/domain/Domain.java",
    "core/src/main/java/google/registry/model/domain/DomainBase.java",
    "core/src/main/java/google/registry/model/domain/GracePeriod.java",
    "core/src/main/java/google/registry/model/domain/GracePeriodBase.java",
    "core/src/main/java/google/registry/model/domain/secdns/DomainDsData.java",
    "core/src/main/java/google/registry/model/domain/secdns/DomainDsDataBase.java",
    "core/src/main/java/google/registry/model/host/Host.java",
    "core/src/main/java/google/registry/model/host/HostBase.java",
    "core/src/main/java/google/registry/model/transfer/BaseTransferObject.java",
    "core/src/main/java/google/registry/model/transfer/DomainTransferData.java",
))
PROTOSTUFF_FIELD_PATTERN = re.compile(
    r'^  (?:(?:private|protected|public|final)\s+)*'
    r'(?!return\b|class\b|interface\b|enum\b|record\b|void\b|new\b|throw\b|case\b|default\b|else\b|import\b|package\b)'
    r'[A-Za-z_][A-Za-z0-9_<>, ?\[\].]*\s+[a-z][A-Za-z0-9_]*\s*(?:=|;)'
)
PROTOSTUFF_SKIP_MODIFIER_PATTERN = re.compile(r'\b(?:static|transient)\b')
TIMED_TRANSITION_FROM_VALUE_MAP_EXEMPT = frozenset((
    "core/src/main/java/google/registry/model/common/TimedTransitionProperty.java",
    "core/src/main/java/google/registry/persistence/converter/TimedTransitionBaseUserType.java",
))

K8S_MEMORY_UNITS = {
    "": 1,
    "Ki": 1024,
    "Mi": 1024**2,
    "Gi": 1024**3,
    "Ti": 1024**4,
    "Pi": 1024**5,
    "Ei": 1024**6,
    "k": 1000,
    "K": 1000,
    "M": 1000**2,
    "G": 1000**3,
    "T": 1000**4,
    "P": 1000**5,
    "E": 1000**6,
}
K8S_MEMORY_QUANTITY_PATTERN = re.compile(
    r'^"?([0-9]+(?:\.[0-9]+)?)(Ki|Mi|Gi|Ti|Pi|Ei|k|K|M|G|T|P|E)?"?$'
)
MAX_RAM_PERCENTAGE_PATTERN = re.compile(r'-XX:MaxRAMPercentage=([0-9]+(?:\.[0-9]+)?)')
DEFAULT_NOMULUS_MAX_RAM_PERCENTAGE = 50.0
DEFAULT_JDK_MAX_RAM_PERCENTAGE = 25.0

DIRECT_PAYLOAD_ANNOTATION_PATTERN = re.compile(r'@(OptionalJsonPayload|JsonPayload|Payload)\b')
PARAMETER_ANNOTATION_PATTERN = re.compile(r'@Parameter\s*\(\s*"([^"]+)"\s*\)')
PAYLOAD_BINDING_PATTERN = re.compile(
    r'@(OptionalJsonPayload|JsonPayload|Payload)\b|@Parameter\s*\(\s*"([^"]+)"\s*\)'
)
PROVIDES_METHOD_PATTERN = re.compile(
    r'@Provides\b(.*?)\{',
    re.DOTALL,
)

# Internal-only references that must never land in this public repository.
# Buganizer references (b/123, http://b/123) are allowed and do not match.
INTERNAL_LEAK_PATTERNS = (
    (re.compile(r'corp\.google\.com'), "internal corp hostname"),
    (re.compile(r'/google/src/'), "internal source path"),
    (re.compile(r'//depot/(?:google3|configs)'), "internal depot path"),
    (re.compile(r'(?:\bhttps?://|(?<![\w./-]))go/[A-Za-z0-9_-]'), "internal go/ shortlink"),
    (re.compile(r'(?:\bhttps?://|(?<![\w./-]))cl/[0-9]+'), "internal cl/ shortlink"),
)

# Warn when both the last git fetch and upstream/master tip are older than this.
UPSTREAM_MAX_AGE_HOURS = 24

# Soft per-file diff growth thresholds for console-webapp to prompt extracting
# reusable Angular components or parameterizing Vitest specs before committing.
CONSOLE_HTML_ADDED_LINES_WARNING = 100
CONSOLE_SPEC_ADDED_LINES_WARNING = 250

def log_error(msg):
    global errors_found
    errors_found += 1
    print(f"{RED}[ERROR]{RESET} {msg}")

def log_warning(msg):
    global warnings_found
    warnings_found += 1
    print(f"{YELLOW}[WARNING]{RESET} {msg}")

def log_success(msg):
    print(f"{GREEN}[OK]{RESET} {msg}")

def run_cmd(cmd):
    return subprocess.check_output(cmd, shell=True, text=True).strip()

def ref_exists(ref):
    return subprocess.run(
        ["git", "rev-parse", "--verify", "--quiet", ref],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
    ).returncode == 0

def merge_base(ref):
    """Returns merge-base of HEAD and ref, or None if missing/unrelated/shallow."""
    if not ref_exists(ref):
        return None
    try:
        return run_cmd(f"git merge-base HEAD {ref}")
    except subprocess.CalledProcessError:
        return None

def get_diff_base():
    """Returns the read-only merge-base against the freshest master ref."""
    upstream_base = merge_base("refs/remotes/upstream/master")
    origin_base = merge_base("refs/remotes/origin/master")

    if upstream_base and origin_base:
        is_upstream_ancestor = subprocess.run(
            ["git", "merge-base", "--is-ancestor", upstream_base, origin_base],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        ).returncode == 0
        base = origin_base if is_upstream_ancestor else upstream_base
    else:
        base = upstream_base or origin_base or merge_base("refs/heads/master")

    if base:
        head = run_cmd("git rev-parse HEAD")
        if base != head:
            return base
    if ref_exists("HEAD^"):
        return "HEAD^"
    return "HEAD"

def get_diff_files():
    return [f for f in run_cmd(f"git diff {get_diff_base()} --name-only").split('\n') if f]

def check_single_commit():
    print("--- Checking Commit Count ---")
    try:
        base_refs = [
            f"^{ref}"
            for ref in (
                "refs/heads/master",
                "refs/remotes/upstream/master",
                "refs/remotes/origin/master",
            )
            if ref_exists(ref)
        ]
        if not base_refs:
            return
        refs_arg = " ".join(base_refs)
        count = int(run_cmd(f"git rev-list --count HEAD {refs_arg}"))
        if count > 1:
            log_error(f"Branch contains {count} commits ahead of master. All changes for a single PR must be squashed into a single commit.")
        else:
            log_success("Branch contains a single commit.")
    except Exception:
        # Ignore errors if the git command fails (e.g. not a git repo or no master branch)
        pass

def check_commit_message():
    print("--- Checking Commit Message ---")
    start_errors = errors_found
    try:
        msg = run_cmd("git log -1 --pretty=format:%B")
        lines = msg.split('\n')
        subject = lines[0]
        if len(subject) > 50:
            log_error(f"Commit subject exceeds 50 characters ({len(subject)} chars): '{subject}'")
        if not subject[0].isupper():
            log_error(f"Commit subject must be capitalized: '{subject}'")
        if subject[-1] in ['.', '!', '?']:
            log_error(f"Commit subject must not end with punctuation: '{subject}'")

        has_body = False
        for line in lines[1:]:
            if line.strip() != "":
                has_body = True
                break
        if not has_body:
            log_error("Commit message must contain a comprehensive body detailing the 'what' and 'why'.")

        if errors_found == start_errors:
            log_success("Commit message format looks good.")
    except Exception as e:
        log_error(f"Failed to check commit message: {e}")

def check_workspace_clean():
    print("\n--- Checking Workspace State ---")
    status = run_cmd("git status --porcelain")
    if status:
        log_error("Workspace is not clean. Uncommitted changes found:\n" + status)
    else:
        log_success("Working directory is clean.")

def check_package_lock():
    print("\n--- Checking package-lock.json ---")
    diff_files = get_diff_files()
    if "console-webapp/package-lock.json" in diff_files:
        if "console-webapp/package.json" in diff_files or "dependencies.gradle" in diff_files:
            log_warning("console-webapp/package-lock.json is modified in the diff. This is expected since dependencies were updated.")
        else:
            log_error("console-webapp/package-lock.json is modified in the diff. Unless NPM dependencies were explicitly changed, revert this file using: git checkout console-webapp/package-lock.json")
    else:
        log_success("console-webapp/package-lock.json is untouched.")

def check_license_headers():
    print("\n--- Checking License Headers on New Files ---")
    current_year = str(datetime.datetime.now().year)
    added_files = run_cmd(f"git diff {get_diff_base()} --name-status --diff-filter=A").split('\n')

    java_header = f"// Copyright {current_year} The Nomulus Authors. All Rights Reserved."
    script_header = f"# Copyright {current_year} The Nomulus Authors. All Rights Reserved."
    sql_header = f"-- Copyright {current_year} The Nomulus Authors. All Rights Reserved."
    ftl_header = f"<#-- Copyright {current_year} The Nomulus Authors. All Rights Reserved."

    files_checked = 0

    for f_line in added_files:
        if not f_line:
            continue
        f = f_line.split('\t')[-1]

        expected_header = None
        if f.endswith('.java') or f.endswith('.js') or f.endswith('.gradle') or f.endswith('.ts'):
            expected_header = java_header
        elif f.endswith('.py') or f.endswith('.sh'):
            expected_header = script_header
        elif f.endswith('.sql'):
            expected_header = sql_header
        elif f.endswith('.ftl'):
            expected_header = ftl_header

        if expected_header:
            files_checked += 1
            try:
                with open(f, 'r') as file:
                    content = file.read()
                    if expected_header not in content:
                        log_error(f"Missing or incorrect copyright year in {f}. Expected: {expected_header}")
            except FileNotFoundError:
                # File might have been deleted or renamed; ignore missing files.
                pass

    if files_checked == 0:
         log_success("No new files requiring license headers added.")

def latest_fetch_head_mtime():
    candidates = []
    for cmd in (
        "git rev-parse --git-path FETCH_HEAD",
        "git rev-parse --git-common-dir",
    ):
        try:
            path = run_cmd(cmd)
        except subprocess.CalledProcessError:
            continue
        if cmd.endswith("--git-common-dir"):
            path = os.path.join(path, "FETCH_HEAD")
        candidates.append(path)
    mtimes = []
    for path in candidates:
        try:
            mtimes.append(os.path.getmtime(path))
        except OSError:
            continue
    return max(mtimes) if mtimes else None

def check_upstream_freshness():
    print("\n--- Checking upstream/master Freshness ---")
    upstream_ref = "refs/remotes/upstream/master"
    if not ref_exists(upstream_ref):
        log_success("No upstream remote configured; skipping freshness check.")
        return
    behind_count = int(run_cmd(f"git rev-list --count HEAD..{upstream_ref}"))
    if behind_count > 0:
        log_error(
            f"Branch is {behind_count} commit(s) behind upstream/master. Run"
            " 'git fetch upstream master && git rebase upstream/master' before"
            " finalizing or pushing (including in-flight PR reviews)."
        )
    commit_time = int(run_cmd(f"git log -1 --format=%ct {upstream_ref}"))
    commit_age_hours = (time.time() - commit_time) / 3600
    fetch_mtime = latest_fetch_head_mtime()
    warned = False
    if fetch_mtime is not None:
        fetch_age_hours = (time.time() - fetch_mtime) / 3600
        if (
            fetch_age_hours > UPSTREAM_MAX_AGE_HOURS
            and commit_age_hours > UPSTREAM_MAX_AGE_HOURS
        ):
            warned = True
            log_warning(
                f"Last git fetch was {fetch_age_hours:.0f}h ago"
                f" (upstream/master tip is {commit_age_hours:.0f}h old)."
                " Run 'git fetch upstream master' and rebase if upstream"
                " advanced."
            )
    elif commit_age_hours > UPSTREAM_MAX_AGE_HOURS:
        warned = True
        log_warning(
            f"Local upstream/master tip is {commit_age_hours:.0f}h old."
            " Run 'git fetch upstream master' and rebase if upstream advanced."
        )
    if behind_count == 0 and not warned:
        log_success("Branch is rebased onto up-to-date upstream/master.")

def check_formatting():
    print("\n--- Checking Project Formatting ---")
    try:
        run_cmd("./gradlew spotlessCheck javaIncrementalFormatCheck")
        log_success("All formatting checks (spotless and javaIncrementalFormat) passed.")
    except Exception as e:
        log_error("Formatting checks failed. Run './gradlew spotlessApply javaIncrementalFormatApply' to fix.")
    finally:
        if os.path.exists("gjf.out"):
            os.remove("gjf.out")

def check_diff_anti_patterns(diff=None):
    print("\n--- Checking Code Anti-Patterns in Diff ---")
    if diff is None:
        diff = run_cmd(f"git diff {get_diff_base()} -U0")
    current_file = ""
    is_cli_tool = False

    # Regex Patterns
    fqn_pattern = re.compile(r'(?<!import\s)(?:java|google\.registry|com\.google|org)\.[a-z0-9.]+\.[A-Z][a-zA-Z0-9]+')
    visibility_pattern = re.compile(r'/\*\s*package\s*\*/')
    utc_pattern = re.compile(r'ZoneId\.of\("UTC"\)')
    now_pattern = re.compile(r'(Instant\.now\(\)|OffsetDateTime\.now\(\)|System\.currentTimeMillis\(\))')
    catch_generic_pattern = re.compile(r'catch\s*\(\s*(Exception|Throwable)\s+[a-zA-Z0-9_]+\s*\)')
    is_equal_optional_pattern = re.compile(r'\.isEqualTo\(Optional\.of\(')
    sleep_pattern = re.compile(r'Thread\.sleep\(')
    suppress_pattern = re.compile(r'@SuppressWarnings\(')
    wrong_nullable_pattern = re.compile(r'import\s+(?!javax\.annotation\.Nullable;)[a-zA-Z0-9_.]+\.Nullable;')
    utility_class_pattern = re.compile(r'\b(DateTimeUtils|CacheUtils)\.[a-z]')
    redundant_tx_pattern = re.compile(r'tm\(\)\.transact\(\s*\(\)\s*->\s*tm\(\)\.reTransact')
    mutable_collection_pattern = re.compile(r'new\s+(ArrayList|HashMap|HashSet)\s*[<()]')
    trailing_space_pattern = re.compile(r'[ \t]+$')
    system_print_pattern = re.compile(r'System\.(out|err)\.print')
    print_stack_trace_pattern = re.compile(r'\.printStackTrace\(\)')
    cli_tool_pattern = re.compile(
        r'^core/src/(?:main|nonprod)/java/google/registry/tools/'
        r'(?!server/|params/)(?:(?:[^/]+/)*[^/]*Command|RegistryCli|ForwardingServerReceiver|CreateCdnsTld)\.java$')
    todo_pattern = re.compile(r'\b(TODO|FIXME)\b')
    unnecessary_cast_pattern = re.compile(r'\(\s*(?:Instant|ImmutableSet|ImmutableList|ImmutableMap)(?:<[^>]+>)?\s*\)')
    instant_tostring_pattern = re.compile(r'(?i)(?:instant|time|now|clock\.now\(\))\.toString\(\)')
    dao_transact_pattern = re.compile(r'tm\(\)\.transact\(')
    retransact_txtime_pattern = re.compile(r'tm\(\)\.reTransact\(\s*(?:\(\)\s*->\s*)?tm\(\)(?:\.|::)get(?:Transaction|Tx)Time\(\)?\s*\)')
    inject_command_pattern = re.compile(r'inject\(Command\s+[a-zA-Z0-9_]+\)')
    clock_now_pattern = re.compile(r'clock\.now\(\)')
    timed_transition_from_map_pattern = re.compile(
        r'TimedTransitionProperty\.(?:<[^>]+>)?fromValueMap\(')
    state_compareto_pattern = re.compile(
        r'\b[a-zA-Z0-9_]*(?:Stage|State|Status)\b\s*\.compareTo\('
        r'|\b(?:stage|state|status)\s*\.compareTo\(')
    angular_set_timeout_pattern = re.compile(r'\bsetTimeout\s*\(')
    angular_global_loader_pattern = re.compile(r'\bGlobalLoaderService\b')
    angular_bool_flag_pattern = re.compile(
        r'^\s*(?:(?:private|protected|public|readonly)\s+)*'
        r'(?:is|in|has|show)[A-Z][a-zA-Z0-9]*\s*(?::\s*boolean)?\s*=\s*'
        r'(?:true|false|signal\s*(?:<boolean>)?\s*\(\s*(?:true|false)\s*\))')
    angular_double_cast_pattern = re.compile(r'\bas\s+unknown\s+as\b')

    suppress_count = 0
    angular_bool_flags_by_file = {}
    angular_double_casts_by_file = {}
    console_html_added_lines = {}
    console_spec_added_lines = {}

    for line in diff.split('\n'):
        if line.startswith('+++ b/'):
            current_file = line[6:]
            is_cli_tool = bool(cli_tool_pattern.match(current_file))
            suppress_count = 0
            continue

        if line.startswith('+') and not line.startswith('+++'):
            code_line = line[1:]
            stripped = code_line.strip()

            # Trailing whitespace
            if trailing_space_pattern.search(code_line):
                log_error(f"[{current_file}] Found trailing whitespace.")

            # Skip regex definitions in this script from triggering false positives
            if current_file != SCRIPT_PATH and 're.compile' not in code_line:
                # Debug prints
                if print_stack_trace_pattern.search(code_line) or (
                    not is_cli_tool and system_print_pattern.search(code_line)
                ):
                    log_error(f"[{current_file}] Found leftover debug print or stack trace (System. out. println / printStackTrace).")

                # TODOs / FIXMEs
                if todo_pattern.search(code_line):
                    log_warning(f"[{current_file}] Found new T" "ODO or F" "IXME. Ensure this is intentional before completing the PR.")

            # Angular frontend state-machine hygiene (console-webapp non-test .ts)
            if (current_file.startswith('console-webapp/src/app/')
                    and current_file.endswith('.ts')
                    and not current_file.endswith('.spec.ts')
                    and not stripped.startswith('//')
                    and not stripped.startswith('*')):
                if angular_set_timeout_pattern.search(code_line):
                    log_warning(
                        f"[{current_file}] Found setTimeout() in Angular app code. Under zoneless"
                        " OnPush, prefer Signals or RxJS timers (timeout/timer + takeUntilDestroyed).")
                if angular_global_loader_pattern.search(code_line):
                    log_warning(
                        f"[{current_file}] Added GlobalLoaderService usage. Prefer Signal"
                        " discriminated unions with RxJS timeout()/switchMap/takeUntilDestroyed"
                        " over detached global loader timers.")
                if angular_bool_flag_pattern.search(code_line):
                    angular_bool_flags_by_file[current_file] = (
                        angular_bool_flags_by_file.get(current_file, 0) + 1)

            # Console webapp template/spec growth and strict-mode cast checks
            if current_file.startswith('console-webapp/src/app/'):
                if current_file.endswith('.html'):
                    console_html_added_lines[current_file] = (
                        console_html_added_lines.get(current_file, 0) + 1)
                elif current_file.endswith('.spec.ts'):
                    console_spec_added_lines[current_file] = (
                        console_spec_added_lines.get(current_file, 0) + 1)
                    if (not stripped.startswith('//')
                            and not stripped.startswith('*')
                            and angular_double_cast_pattern.search(code_line)):
                        angular_double_casts_by_file[current_file] = (
                            angular_double_casts_by_file.get(current_file, 0) + 1)

            if not current_file.endswith('.java'):
                continue

            # Package visibility (checked before skipping /* comment lines)
            if visibility_pattern.search(code_line):
                log_error(f"[{current_file}] Found '/* package */' modifier. Leave modifier blank instead.")

            # Skip Java comment and Javadoc lines to avoid false positives on examples.
            if stripped.startswith('//') or stripped.startswith('*') or stripped.startswith('/*'):
                continue

            # FQN Check
            fqn_matches = fqn_pattern.findall(code_line)
            if fqn_matches:
                 # Skip if the match is exactly part of an import or package declaration
                 if not stripped.startswith('import') and not stripped.startswith('package'):
                     log_warning(f"[{current_file}] Potential Fully-Qualified Name found: {fqn_matches}. Use imports instead.")

            # Time zones
            if utc_pattern.search(code_line):
                log_error(f"[{current_file}] Found ZoneId.of(\"UTC\"). Use statically imported ZoneOffset.UTC instead.")

            # System clocks
            if now_pattern.search(code_line):
                log_error(f"[{current_file}] Found un-injected clock (Instant.now / System.currentTimeMillis). Inject Clock (or use a fixed Instant.parse(...) constant in tests) instead.")

            # Catch generic
            if catch_generic_pattern.search(code_line):
                log_warning(f"[{current_file}] Catching generic Exception/Throwable. Use specific exceptions.")

            # Truth Optionals
            if is_equal_optional_pattern.search(code_line):
                log_warning(f"[{current_file}] Found .isEqualTo(Optional.of(...)). Use Truth's .hasValue(...) instead.")

            # Thread.sleep
            if sleep_pattern.search(code_line):
                log_warning(f"[{current_file}] Found Thread.sleep(). Use Sleeper instead in tests.")

            # SuppressWarnings
            if suppress_pattern.search(code_line):
                suppress_count += 1
                if suppress_count > 1:
                    log_error(f"[{current_file}] Multiple @SuppressWarnings detected. They must be merged (e.g. {{\"unchecked\", \"foo\"}}).")
            else:
                suppress_count = 0

            # Wrong Nullable
            if wrong_nullable_pattern.search(code_line):
                log_error(f"[{current_file}] Found incorrect Nullable import. Always use javax.annotation.Nullable.")

            # Missing static imports for utilities
            if utility_class_pattern.search(code_line):
                if not code_line.strip().startswith('import'):
                    log_warning(f"[{current_file}] Found un-statically imported method from DateTimeUtils/CacheUtils. Use static imports.")

            # Redundant transaction wrapping
            if redundant_tx_pattern.search(code_line):
                log_error(f"[{current_file}] Found redundant transaction wrapping (tm().transact(() -> tm().reTransact(...))).")

            # Mutable collection instantiation
            if mutable_collection_pattern.search(code_line):
                log_warning(f"[{current_file}] Found mutable collection instantiation (ArrayList/HashMap/HashSet). Prefer Guava Immutable collections.")

            # Unnecessary casts
            if unnecessary_cast_pattern.search(code_line):
                log_warning(f"[{current_file}] Potential unnecessary cast to Instant or Guava Immutable type. Remove if it compiles without it.")

            # Instant toString
            if instant_tostring_pattern.search(code_line):
                log_error(f"[{current_file}] Found potential Instant.toString(). Statically import formatInstant(...) from DateTimeUtils to preserve .000Z precision.")

            # DAO transactions
            if current_file.lower().endswith('dao.java') and dao_transact_pattern.search(code_line):
                log_error(f"[{current_file}] Found tm().transact(...) inside a DAO. Use tm().assertInTransaction() instead.")

            # reTransact around getTxTime in production code
            if 'src/main/' in current_file and retransact_txtime_pattern.search(code_line):
                log_error(f"[{current_file}] Unnecessary reTransact() around getTxTime() in production code. Wrap the caller in a transaction instead.")

            # inject(Command)
            if inject_command_pattern.search(code_line):
                log_error(f"[{current_file}] Generic inject(Command) methods do not work with Dagger. Use explicit concrete types.")

            # clock.now() in tests
            if 'src/test/' in current_file and clock_now_pattern.search(code_line):
                log_warning(f"[{current_file}] Prefer using a fixed, static constant Instant over capturing clock.now() in tests to prevent flakiness.")

            # State-machine anti-patterns in production Java code
            if ('src/main/' in current_file
                    and not stripped.startswith('//')
                    and not stripped.startswith('*')):
                if (current_file not in TIMED_TRANSITION_FROM_VALUE_MAP_EXEMPT
                        and timed_transition_from_map_pattern.search(code_line)):
                    log_warning(
                        f"[{current_file}] Found TimedTransitionProperty.fromValueMap(...). For"
                        " stateful enums (TldState, TokenStatus, FeatureFlag), enforce a transition"
                        " map rather than bypassing transition validation.")
                if state_compareto_pattern.search(code_line):
                    log_warning(
                        f"[{current_file}] Found compareTo() on a state/stage/status enum or"
                        " variable. Ordinal comparison allows illegal transitions; use an explicit"
                        " ImmutableMultimap/transition table instead.")

    for ts_file, flag_count in sorted(angular_bool_flags_by_file.items()):
        if flag_count >= 3:
            log_warning(
                f"[{ts_file}] Added {flag_count} boolean UI-state flags. Prefer a single Signal"
                " discriminated union rendered via @switch so impossible UI states are unrepresentable.")

    for html_file, added in sorted(console_html_added_lines.items()):
        if added >= CONSOLE_HTML_ADDED_LINES_WARNING:
            log_warning(
                f"[{html_file}] Added {added} lines to a single Angular template"
                f" (threshold: {CONSOLE_HTML_ADDED_LINES_WARNING}). Consider extracting a reusable"
                " standalone component instead of duplicating markup (see console-webapp/AGENTS.md).")

    for spec_file, added in sorted(console_spec_added_lines.items()):
        if added >= CONSOLE_SPEC_ADDED_LINES_WARNING:
            log_warning(
                f"[{spec_file}] Added {added} lines to a single Vitest spec"
                f" (threshold: {CONSOLE_SPEC_ADDED_LINES_WARNING}). Consider fresh per-test signals,"
                " it.each/helpers, or moving repeated DOM tests into a child component spec.")

    for spec_file, cast_count in sorted(angular_double_casts_by_file.items()):
        log_warning(
            f"[{spec_file}] Found {cast_count} 'as unknown as' cast(s) in spec code."
            " console-webapp compiles with strict: true; avoid testing type-impossible null/undefined"
            " states unless at an untrusted API boundary.")

def check_internal_link_leaks():
    print("\n--- Checking for Internal Link and Path Leaks ---")
    diff = run_cmd(f"git diff {get_diff_base()} -U0")
    current_file = ""
    leaks_found = False

    for line in diff.split('\n'):
        if line.startswith('+++ '):
            current_file = line[6:] if line.startswith('+++ b/') else ""
            continue
        if not line.startswith('+') or not current_file:
            continue
        code_line = line[1:]
        # Skip this script's own pattern definitions.
        if current_file == SCRIPT_PATH and 're.compile(' in code_line:
            continue
        for pattern, description in INTERNAL_LEAK_PATTERNS:
            if pattern.search(code_line):
                leaks_found = True
                log_error(
                    f"[{current_file}] Found {description} in an added line. This repository"
                    f" is public; remove internal references: {code_line.strip()}")

    if not leaks_found:
        log_success("No internal links or paths found in added lines.")

def is_jpa_entity(path):
    if not path.endswith('.java') or '/src/main/' not in path:
        return False
    try:
        with open(path, 'r') as file:
            return bool(JPA_ENTITY_PATTERN.search(file.read()))
    except FileNotFoundError:
        # Deleted files cannot be inspected.
        return False

def strip_leading_java_annotations(code_line):
    """Strips leading inline @Annotation(...) tokens while preserving indentation."""
    indent_len = len(code_line) - len(code_line.lstrip(' '))
    prefix = code_line[:indent_len]
    rest = code_line[indent_len:]
    i = 0
    n = len(rest)
    while i < n and rest[i] == '@':
        i += 1
        while i < n and (rest[i].isalnum() or rest[i] in '._'):
            i += 1
        while i < n and rest[i] in ' \t':
            i += 1
        if i < n and rest[i] == '(':
            depth = 1
            i += 1
            while i < n and depth > 0:
                ch = rest[i]
                if ch == '"':
                    i += 1
                    while i < n and rest[i] != '"':
                        if rest[i] == '\\':
                            i += 1
                        i += 1
                elif ch == '(':
                    depth += 1
                elif ch == ')':
                    depth -= 1
                i += 1
        while i < n and rest[i] in ' \t':
            i += 1
    return prefix + rest[i:]

def find_protostuff_field_changes(diff):
    current_file = ""
    flagged_files = []
    seen = set()

    for line in diff.split('\n'):
        if line.startswith('+++ '):
            current_file = line[6:] if line.startswith('+++ b/') else ""
            continue
        if current_file not in PROTOSTUFF_CACHED_FILES or current_file in seen:
            continue
        if (line.startswith('+') and not line.startswith('+++')) or (
            line.startswith('-') and not line.startswith('---')
        ):
            code_line = line[1:]
            stripped = code_line.strip()
            if (not stripped or stripped.startswith('//')
                    or stripped.startswith('*')
                    or stripped.startswith('/*')):
                continue
            normalized = strip_leading_java_annotations(code_line)
            if not normalized.strip():
                continue
            if (not PROTOSTUFF_SKIP_MODIFIER_PATTERN.search(normalized)
                    and PROTOSTUFF_FIELD_PATTERN.match(normalized)
                    and '(' not in normalized.split('=')[0]):
                seen.add(current_file)
                flagged_files.append(current_file)
    return flagged_files

def check_protostuff_cached_entities():
    print("\n--- Checking Protostuff-Cached Entities (Valkey Compatibility) ---")
    diff = run_cmd(f"git diff {get_diff_base()} -U0")
    flagged_files = find_protostuff_field_changes(diff)

    for current_file in flagged_files:
        log_warning(
            f"[{current_file}] Modified a potential non-transient field on a Valkey"
            " Protostuff-cached entity (no @Tag annotations). Adding, removing, reordering,"
            " or retyping fields breaks N/N+1 rolling upgrades in SimplifiedJedisClient;"
            " never persist static state columns on time-projected Domain/Host entities.")

    if not flagged_files:
        log_success("No non-transient field changes detected on Protostuff-cached entities.")

def check_db_schema_split():
    print("\n--- Checking Database Schema Changes ---")
    diff_files = get_diff_files()
    flyway_files = [f for f in diff_files if FLYWAY_SCRIPT_PATTERN.match(f)]
    orm_files = [
        f for f in diff_files if f.endswith('.java') or f.endswith('db-schema.sql.generated')]
    entity_files = [f for f in diff_files if is_jpa_entity(f)]

    if flyway_files and orm_files:
        log_error(
            "Flyway scripts and Java/db-schema.sql.generated changes must be split into two"
            " PRs (schema first, then ORM after deployment). See db/README.md."
            f" Flyway: {flyway_files}; Java/generated: {orm_files}")
    if flyway_files or entity_files:
        log_warning(
            "Flyway scripts or JPA entities changed. Run './gradlew :db:test' and"
            " './gradlew :core:sqlIntegrationTest' in addition to the standard tests.")
    else:
        log_success("No database schema or JPA entity changes found.")

def parse_k8s_memory_bytes(raw_value):
    match = K8S_MEMORY_QUANTITY_PATTERN.match(raw_value.strip())
    if not match:
        return None
    amount = float(match.group(1))
    unit = match.group(2) or ""
    return int(amount * K8S_MEMORY_UNITS[unit])

def parse_max_ram_percentage(text):
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith('#'):
            continue
        match = MAX_RAM_PERCENTAGE_PATTERN.search(stripped)
        if match:
            return float(match.group(1))
    return None

def extract_k8s_containers(yaml_text):
    containers = []
    for doc in re.split(r'(?m)^---\s*$', yaml_text):
        lines = doc.splitlines()
        in_containers = False
        containers_indent = -1
        current = None
        container_indent = -1
        section = None
        section_indent = -1
        env_name = None
        env_indent = -1

        for raw_line in lines:
            stripped = raw_line.strip()
            if not stripped or stripped.startswith('#'):
                continue
            indent = len(raw_line) - len(raw_line.lstrip(' '))

            if not in_containers:
                if stripped == 'containers:':
                    in_containers = True
                    containers_indent = indent
                continue

            if indent <= containers_indent and not stripped.startswith('- '):
                in_containers = False
                current = None
                continue

            if stripped.startswith('- name:') and (
                container_indent == -1 or indent <= container_indent
            ):
                container_indent = indent
                current = {
                    'name': stripped.split(':', 1)[1].strip().strip('"\''),
                    'image': '',
                    'requests_memory': None,
                    'limits_memory': None,
                    'jdk_java_options': '',
                }
                containers.append(current)
                section = None
                section_indent = -1
                env_name = None
                env_indent = -1
                continue

            if current is None:
                continue

            if section is not None and (
                indent < section_indent
                or (indent == section_indent and not (section == 'env' and stripped.startswith('- ')))
            ):
                section = None
                section_indent = -1
            if env_name is not None and indent <= env_indent:
                env_name = None
                env_indent = -1

            if stripped.startswith('image:') and section is None:
                current['image'] = stripped.split(':', 1)[1].strip().strip('"\'')
            elif stripped == 'requests:':
                section = 'requests'
                section_indent = indent
            elif stripped == 'limits:':
                section = 'limits'
                section_indent = indent
            elif stripped == 'env:':
                section = 'env'
                section_indent = indent
            elif section == 'requests' and stripped.startswith('memory:'):
                current['requests_memory'] = stripped.split(':', 1)[1].strip()
            elif section == 'limits' and stripped.startswith('memory:'):
                current['limits_memory'] = stripped.split(':', 1)[1].strip()
            elif section == 'env' and stripped.startswith('- name:'):
                env_name = stripped.split(':', 1)[1].strip().strip('"\'')
                env_indent = indent
            elif section == 'env' and env_name == 'JDK_JAVA_OPTIONS' and stripped.startswith('value:'):
                current['jdk_java_options'] = stripped.split(':', 1)[1].strip().strip('"\'')

    return containers

def find_gke_memory_issues(yaml_path, yaml_text, default_nomulus_max_ram_pct=DEFAULT_NOMULUS_MAX_RAM_PERCENTAGE):
    issues = []
    for container in extract_k8s_containers(yaml_text):
        req_raw = container['requests_memory']
        lim_raw = container['limits_memory']
        if not req_raw or not lim_raw:
            continue
        req_bytes = parse_k8s_memory_bytes(req_raw)
        lim_bytes = parse_k8s_memory_bytes(lim_raw)
        if req_bytes is None or lim_bytes is None:
            continue

        max_ram_pct = parse_max_ram_percentage(container['jdk_java_options'])
        if max_ram_pct is None:
            image = container['image']
            if re.search(r'/nomulus(?:[:@]|$)', image):
                max_ram_pct = default_nomulus_max_ram_pct
            elif re.search(r'/proxy(?:[:@]|$)', image):
                max_ram_pct = DEFAULT_JDK_MAX_RAM_PERCENTAGE
            else:
                continue

        max_heap_bytes = lim_bytes * (max_ram_pct / 100.0)
        if req_bytes <= max_heap_bytes:
            max_heap_mib = max_heap_bytes / (1024 * 1024)
            req_mib = req_bytes / (1024 * 1024)
            req_display = req_raw.strip('"')
            lim_display = lim_raw.strip('"')
            issues.append(
                f"[{yaml_path}] Container '{container['name']}' has requests.memory={req_display}"
                f" ({req_mib:.0f} MiB) <= {max_ram_pct:g}% of limits.memory={lim_display}"
                f" ({max_heap_mib:.0f} MiB max JVM heap). -XX:MaxRAMPercentage scales off"
                " limits.memory, not requests.memory; size requests.memory strictly above max"
                " heap plus non-heap footprint to prevent kubelet evictions."
            )
    return issues

def check_gke_memory_requests(diff_files=None, root_dir="."):
    print("\n--- Checking GKE Memory Requests vs -XX:MaxRAMPercentage ---")
    if diff_files is None:
        diff_files = get_diff_files()

    k8s_files = []
    if "jetty/start.sh" in diff_files:
        k8s_dir = os.path.join(root_dir, "jetty", "kubernetes")
        if os.path.isdir(k8s_dir):
            for name in sorted(os.listdir(k8s_dir)):
                if name.endswith(".yaml"):
                    k8s_files.append(f"jetty/kubernetes/{name}")

    for path in diff_files:
        if (
            (path.startswith("jetty/kubernetes/") or path.startswith("proxy/kubernetes/"))
            and path.endswith(".yaml")
            and path not in k8s_files
        ):
            k8s_files.append(path)

    if not k8s_files:
        log_success("No GKE manifest or JVM heap flag changes found.")
        return

    default_nomulus_pct = DEFAULT_NOMULUS_MAX_RAM_PERCENTAGE
    start_sh_path = os.path.join(root_dir, "jetty", "start.sh")
    if os.path.isfile(start_sh_path):
        with open(start_sh_path, "r", encoding="utf-8") as f:
            parsed_pct = parse_max_ram_percentage(f.read())
            if parsed_pct is not None:
                default_nomulus_pct = parsed_pct

    found_any = False
    for rel_path in k8s_files:
        full_path = os.path.join(root_dir, rel_path)
        if not os.path.isfile(full_path):
            continue
        with open(full_path, "r", encoding="utf-8") as f:
            issues = find_gke_memory_issues(rel_path, f.read(), default_nomulus_pct)
        for issue in issues:
            found_any = True
            log_warning(issue)

    if not found_any:
        log_success("GKE requests.memory exceeds configured JVM max heap across touched manifests.")

def strip_java_comments(java_text):
    without_block = re.sub(r'/\*.*?\*/', ' ', java_text, flags=re.DOTALL)
    return re.sub(r'//[^\n]*', '', without_block)

def discover_payload_backed_parameters(root_dir="."):
    payload_params = set()
    src_root = os.path.join(root_dir, "core", "src", "main", "java")
    if not os.path.isdir(src_root):
        return frozenset()
    for dirpath, _, filenames in os.walk(src_root):
        for filename in filenames:
            if not filename.endswith("Module.java"):
                continue
            full_path = os.path.join(dirpath, filename)
            with open(full_path, "r", encoding="utf-8") as f:
                text = strip_java_comments(f.read())
            for match in PROVIDES_METHOD_PATTERN.finditer(text):
                header = match.group(1)
                if not DIRECT_PAYLOAD_ANNOTATION_PATTERN.search(header):
                    continue
                for param_match in PARAMETER_ANNOTATION_PATTERN.finditer(header):
                    payload_params.add(param_match.group(1))
    return frozenset(payload_params)

def extract_inject_segments(cleaned_java):
    segments = []
    n = len(cleaned_java)
    for match in re.finditer(r'@Inject\b', cleaned_java):
        i = match.end()
        paren_depth = 0
        saw_param_list = False
        while i < n:
            ch = cleaned_java[i]
            if ch == '"':
                i += 1
                while i < n and cleaned_java[i] != '"':
                    if cleaned_java[i] == '\\':
                        i += 1
                    i += 1
            elif ch == '(':
                paren_depth += 1
                # Distinguish annotation args (@Foo(...)) from constructor/method param list.
                prefix = cleaned_java[match.end():i].rstrip()
                if paren_depth == 1 and not re.search(r'@[A-Za-z0-9_.]+\s*$', prefix):
                    saw_param_list = True
            elif ch == ')':
                paren_depth = max(0, paren_depth - 1)
                if paren_depth == 0 and saw_param_list:
                    i += 1
                    break
            elif paren_depth == 0 and ch in (';', '=', '{'):
                break
            i += 1
        segments.append(cleaned_java[match.start():i])
    return segments

def find_servlet_stream_dual_injections(java_text, payload_backed_params):
    cleaned = strip_java_comments(java_text)
    if re.search(r'@Module\b', cleaned):
        return []

    bindings = []
    for segment in extract_inject_segments(cleaned):
        for match in PAYLOAD_BINDING_PATTERN.finditer(segment):
            if match.group(1):
                bindings.append(f"@{match.group(1)}")
            elif match.group(2) in payload_backed_params:
                bindings.append(f'@Parameter("{match.group(2)}")')
    return bindings if len(bindings) >= 2 else []

def check_servlet_input_stream_dual_injection(diff_files=None, root_dir="."):
    print("\n--- Checking Single-Read ServletInputStream Invariant ---")
    if diff_files is None:
        diff_files = get_diff_files()

    java_files = [
        f for f in diff_files if f.startswith("core/src/main/") and f.endswith(".java")
    ]
    if not java_files:
        log_success("No core production Java files changed.")
        return

    payload_backed_params = discover_payload_backed_parameters(root_dir)
    found_any = False
    for rel_path in java_files:
        full_path = os.path.join(root_dir, rel_path)
        if not os.path.isfile(full_path):
            continue
        with open(full_path, "r", encoding="utf-8") as f:
            bindings = find_servlet_stream_dual_injections(f.read(), payload_backed_params)
        if bindings:
            found_any = True
            log_error(
                f"[{rel_path}] Injects multiple ServletInputStream-reading bindings"
                f" ({', '.join(bindings)}). RequestModule payload providers are intentionally"
                " unscoped and Jetty's ServletInputStream drains on the first read, leaving"
                " subsequent reads empty. Inject @OptionalJsonPayload once and deserialize"
                " inside the action with Gson."
            )

    if not found_any:
        log_success("No dual ServletInputStream injections detected.")

def check_missing_tests(diff_files=None):
    print("\n--- Checking for Missing Tests ---")
    if diff_files is None:
        diff_files = get_diff_files()
    main_prefixes = tuple(f"{m}/src/main/" for m in TESTED_MODULES)
    test_prefixes = tuple(f"{m}/src/test/" for m in TESTED_MODULES)
    main_files_modified = any(
        f.startswith(main_prefixes) and f.endswith('.java') for f in diff_files)
    test_files_modified = any(
        f.startswith(test_prefixes) and f.endswith('Test.java') for f in diff_files)
    console_ts_modified = any(
        f.startswith('console-webapp/src/app/')
        and f.endswith('.ts')
        and not f.endswith('.spec.ts')
        for f in diff_files)
    console_spec_modified = any(
        f.startswith('console-webapp/src/app/') and f.endswith('.spec.ts')
        for f in diff_files)

    warned = False
    if main_files_modified and not test_files_modified:
        warned = True
        log_warning("Production code (.java files in src/main/) was modified, but no corresponding tests (.java files in src/test/) were added or updated. You MUST proactively write tests for any new logic or bug fixes.")
    if console_ts_modified and not console_spec_modified:
        warned = True
        log_warning("Frontend code (.ts files in console-webapp/src/app/) was modified, but no corresponding Vitest specs (.spec.ts) were added or updated.")
    if not warned:
        log_success("Test coverage check passed (tests were included or no production code was changed).")

def main():
    print("========================================")
    print("     NOMULUS PR POLISHER CHECKLIST      ")
    print("========================================\n")

    check_single_commit()
    check_commit_message()
    check_license_headers()
    check_missing_tests()
    check_db_schema_split()
    check_protostuff_cached_entities()
    check_gke_memory_requests()
    check_servlet_input_stream_dual_injection()
    check_upstream_freshness()
    check_formatting()
    check_package_lock()
    check_workspace_clean()
    check_diff_anti_patterns()
    check_internal_link_leaks()

    print("\n========================================")
    if errors_found == 0 and warnings_found == 0:
        print(f"{GREEN}SUCCESS: All checks passed. PR is polished!{RESET}")
    else:
        print(f"RESULTS: {RED}{errors_found} ERRORS{RESET}, {YELLOW}{warnings_found} WARNINGS{RESET}")
        print("Please address the above issues before declaring the PR complete.")
        sys.exit(1 if errors_found > 0 else 0)

if __name__ == "__main__":
    main()
