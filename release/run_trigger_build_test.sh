#!/bin/bash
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
#
# Unit tests for release/run_trigger_build.sh.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
readonly REPO_ROOT
readonly SCRIPT="${REPO_ROOT}/release/run_trigger_build.sh"
readonly VALID_SHA="0123456789abcdef0123456789abcdef01234567"
readonly TAG="nomulus-20261210-RC00"
readonly PROJECT="domain-registry-dev"
readonly BUILD_ID="11111111-2222-3333-4444-555555555555"
readonly LOG_URL="https://console.cloud.google.com/cloud-build/builds;region=global/${BUILD_ID}?project=${PROJECT}"

TMP_ROOT="$(mktemp -d)"
trap 'rm -rf "${TMP_ROOT}"' EXIT

MOCK_BIN="${TMP_ROOT}/bin"
mkdir -p "${MOCK_BIN}"

cat > "${MOCK_BIN}/sleep" <<'EOF'
#!/bin/bash
echo "sleep $*" >> "${MOCK_LOG}"
EOF
chmod +x "${MOCK_BIN}/sleep"

cat > "${MOCK_BIN}/gcloud" <<'EOF'
#!/bin/bash
set -euo pipefail
echo "gcloud $*" >> "${MOCK_LOG}"
if [[ "${1:-}" == "builds" && "${2:-}" == "triggers" && "${3:-}" == "run" ]]; then
  if [[ -n "${MOCK_RUN_EXIT:-}" && "${MOCK_RUN_EXIT}" != "0" ]]; then
    echo "simulated trigger error" >&2
    exit "${MOCK_RUN_EXIT}"
  fi
  printf '%s\n' "${MOCK_BUILD_ID}"
  exit 0
fi
if [[ "${1:-}" == "builds" && "${2:-}" == "describe" ]]; then
  if [[ "$*" == *"--format=value(logUrl)"* ]]; then
    if [[ "${MOCK_LOG_URL_FAIL:-0}" == "1" ]]; then
      exit 1
    fi
    printf '%s\n' "${MOCK_LOG_URL}"
    exit 0
  fi
  if [[ "$*" == *"--format=value(status)"* ]]; then
    idx=0
    if [[ -f "${MOCK_STATE}" ]]; then
      idx="$(cat "${MOCK_STATE}")"
    fi
    echo $(( idx + 1 )) > "${MOCK_STATE}"
    IFS=',' read -r -a statuses <<< "${MOCK_STATUSES}"
    if (( idx >= ${#statuses[@]} )); then
      echo "ran out of mocked statuses at index ${idx}" >&2
      exit 1
    fi
    val="${statuses[idx]}"
    if [[ "${val}" == "ERROR" ]]; then
      exit 1
    elif [[ "${val}" == "EMPTY" ]]; then
      exit 0
    fi
    printf '%s\n' "${val}"
    exit 0
  fi
fi
echo "unexpected gcloud args: $*" >&2
exit 2
EOF
chmod +x "${MOCK_BIN}/gcloud"

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

run_case() {
  local case_dir="$1"
  shift
  mkdir -p "${case_dir}"
  MOCK_LOG="${case_dir}/calls.log" \
  MOCK_STATE="${case_dir}/state" \
  MOCK_BUILD_ID="${MOCK_BUILD_ID-${BUILD_ID}}" \
  MOCK_LOG_URL="${MOCK_LOG_URL-${LOG_URL}}" \
  MOCK_STATUSES="${MOCK_STATUSES:-SUCCESS}" \
  MOCK_RUN_EXIT="${MOCK_RUN_EXIT:-0}" \
  MOCK_LOG_URL_FAIL="${MOCK_LOG_URL_FAIL:-0}" \
  PATH="${MOCK_BIN}:${PATH}" \
    bash "${SCRIPT}" "$@" >"${case_dir}/stdout" 2>"${case_dir}/stderr"
}

# 1. Happy path: QUEUED -> PENDING -> WORKING -> SUCCESS.
case1="${TMP_ROOT}/happy"
MOCK_STATUSES="QUEUED,PENDING,WORKING,SUCCESS" \
  run_case "${case1}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"
grep -qF "gcloud builds triggers run nomulus-images --project=${PROJECT} --region=global --sha=${VALID_SHA} --substitutions=TAG_NAME=${TAG} --format=value(metadata.build.id)" \
  "${case1}/calls.log" || fail "unexpected trigger invocation args"
grep -qF "gcloud builds describe ${BUILD_ID} --project=${PROJECT} --region=global --format=value(status)" \
  "${case1}/calls.log" || fail "unexpected describe status args"
(( $(grep -c '^sleep 30$' "${case1}/calls.log") == 3 )) \
  || fail "expected 3 poll sleeps for QUEUED/PENDING/WORKING"
grep -qF "${LOG_URL}" "${case1}/stdout" \
  || fail "expected log URL in stdout"
grep -qF "Build ${BUILD_ID} succeeded." "${case1}/stdout" \
  || fail "expected success message in stdout"

# 2. All terminal failure statuses fail and print status and log URL to stderr.
for terminal_status in FAILURE INTERNAL_ERROR TIMEOUT CANCELLED EXPIRED; do
  case_dir="${TMP_ROOT}/fail_${terminal_status}"
  if MOCK_STATUSES="WORKING,${terminal_status}" \
      run_case "${case_dir}" proxy-images "${VALID_SHA}" "${TAG}" "${PROJECT}"; then
    fail "expected terminal status ${terminal_status} to fail"
  fi
  grep -qF "ended with status ${terminal_status}: ${LOG_URL}" "${case_dir}/stderr" \
    || fail "expected status and log URL on stderr for ${terminal_status}"
done

# 3. Transient describe failures/unknown/empty statuses reset when WORKING resumes.
# 9 failures + WORKING (resets counter) + 9 failures + SUCCESS must succeed.
case3="${TMP_ROOT}/transient_reset"
MOCK_STATUSES="ERROR,EMPTY,STATUS_UNKNOWN,ERROR,ERROR,ERROR,ERROR,ERROR,ERROR,WORKING,ERROR,EMPTY,STATUS_UNKNOWN,ERROR,ERROR,ERROR,ERROR,ERROR,ERROR,SUCCESS" \
  run_case "${case3}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"
grep -qF "Build ${BUILD_ID} succeeded." "${case3}/stdout" \
  || fail "expected build to succeed after transient errors reset on WORKING"

# 4. Ten consecutive unreadable statuses fail with exhaustion message.
case4="${TMP_ROOT}/exhausted"
if MOCK_STATUSES="ERROR,EMPTY,STATUS_UNKNOWN,WEIRD,ERROR,ERROR,ERROR,ERROR,ERROR,ERROR" \
    run_case "${case4}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"; then
  fail "expected 10 consecutive failed checks to exit non-zero"
fi
grep -qF "giving up after 10 failed checks in a row" "${case4}/stderr" \
  || fail "expected exhaustion error on stderr"

# 5. Input validation fails fast without invoking gcloud.
bad_cases=(
  "too_few|nomulus-images|${VALID_SHA}|${TAG}"
  "empty_trigger||${VALID_SHA}|${TAG}|${PROJECT}"
  "short_sha|nomulus-images|0123456789abcdef|${TAG}|${PROJECT}"
  "upper_sha|nomulus-images|0123456789ABCDEF0123456789ABCDEF01234567|${TAG}|${PROJECT}"
  "nonhex_sha|nomulus-images|zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz|${TAG}|${PROJECT}"
  "empty_tag|nomulus-images|${VALID_SHA}||${PROJECT}"
  "empty_project|nomulus-images|${VALID_SHA}|${TAG}|"
)
for spec in "${bad_cases[@]}"; do
  IFS='|' read -r name arg1 arg2 arg3 arg4 <<< "${spec}"
  case_dir="${TMP_ROOT}/invalid_${name}"
  if [[ "${name}" == "too_few" ]]; then
    if run_case "${case_dir}" "${arg1}" "${arg2}" "${arg3}"; then
      fail "expected ${name} to fail"
    fi
  else
    if run_case "${case_dir}" "${arg1}" "${arg2}" "${arg3}" "${arg4}"; then
      fail "expected ${name} to fail"
    fi
  fi
  if [[ -f "${case_dir}/calls.log" ]]; then
    fail "${name} invoked gcloud despite invalid arguments"
  fi
done

# 6. Trigger invocation errors (non-zero exit or empty build ID) fail.
case6a="${TMP_ROOT}/trigger_err"
if MOCK_RUN_EXIT=1 \
    run_case "${case6a}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"; then
  fail "expected gcloud triggers run failure to exit non-zero"
fi

case6b="${TMP_ROOT}/empty_build_id"
if MOCK_BUILD_ID="" \
    run_case "${case6b}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"; then
  fail "expected empty build ID to exit non-zero"
fi
grep -qF "returned no build ID" "${case6b}/stderr" \
  || fail "expected empty build ID message on stderr"

# 7. logUrl lookup failure degrades gracefully to placeholder without aborting.
case7="${TMP_ROOT}/log_url_fail"
MOCK_LOG_URL_FAIL=1 MOCK_STATUSES="SUCCESS" \
  run_case "${case7}" nomulus-images "${VALID_SHA}" "${TAG}" "${PROJECT}"
grep -qF "(log URL unavailable)" "${case7}/stdout" \
  || fail "expected fallback log URL placeholder"
grep -qF "Build ${BUILD_ID} succeeded." "${case7}/stdout" \
  || fail "expected build to succeed even when logUrl lookup fails"
