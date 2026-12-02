#!/usr/bin/env bash
set -euo pipefail

fail() {
  printf 'workflow supply-chain check failed: %s\n' "$*" >&2
  exit 1
}

repo_root="$(git rev-parse --show-toplevel)" || fail "not inside a Git worktree"
cd "$repo_root"

# Keep NUL-delimited names while supporting macOS's bundled Bash 3.2.
workflow_files=()
while IFS= read -r -d '' workflow_file; do
  workflow_files+=("$workflow_file")
done < <(
  git ls-files -z -- '.github/workflows/*.yml' '.github/workflows/*.yaml'
)
((${#workflow_files[@]} > 0)) || fail "no tracked workflow files found"

total_uses=0
checkout_uses=0
checkout_persist_false=0
setup_gradle_uses=0
setup_gradle_basic_cache=0

current_file=""
current_job=""
job_runner=""
job_timeout=""
job_permissions_seen=0
job_permission_count=0
job_permission_name=""
job_permission_level=""
job_actions_read=0
inside_jobs=false
inside_permissions=false

finish_job() {
  [[ -n "$current_job" ]] || return 0

  [[ -n "$job_runner" ]] ||
    fail "$current_file: job '$current_job' has no fixed runs-on value"
  if [[ ( "$current_file" == ".github/workflows/release.yml" && "$current_job" == "ios" ) ||
        ( "$current_file" == ".github/workflows/build.yml" && ( "$current_job" == "ios_simulator_jobs" || "$current_job" == "ios_device" ) ) ]]; then
    [[ "$job_runner" == "xcode-27" ]] ||
      fail "$current_file: iOS job must use the reviewed xcode-27 image, got '$job_runner'"
  else
    [[ "$job_runner" == "ubuntu-24.04" ]] ||
      fail "$current_file: job '$current_job' must use ubuntu-24.04, got '$job_runner'"
  fi

  [[ "$job_timeout" =~ ^[0-9]+$ ]] ||
    fail "$current_file: job '$current_job' has no numeric timeout-minutes"
  ((job_timeout >= 1 && job_timeout <= 120)) ||
    fail "$current_file: job '$current_job' timeout must be between 1 and 120 minutes"

  ((job_permissions_seen == 1)) ||
    fail "$current_file: job '$current_job' must define one job-level permissions map"
  ((job_permission_count == 1)) ||
    fail "$current_file: job '$current_job' requires exactly one contents entry besides any reviewed actions: read"
  [[ "$job_permission_name" == "contents" ]] ||
    fail "$current_file: job '$current_job' grants unexpected '$job_permission_name' permission"
  if [[ "$current_file" == ".github/workflows/release.yml" && "$current_job" == "validate" ]]; then
    ((job_actions_read == 1)) || fail "release validation requires actions: read for exact-commit CI checks"
  else
    ((job_actions_read == 0)) || fail "$current_file: job '$current_job' must not grant Actions permissions"
  fi

  if [[ "$current_file" == ".github/workflows/release.yml" && "$current_job" == "publish" ]]; then
    [[ "$job_permission_level" == "write" ]] ||
      fail "$current_file: publish job requires contents: write"
  else
    [[ "$job_permission_level" == "read" ]] ||
      fail "$current_file: job '$current_job' must use contents: read"
  fi
}

for current_file in "${workflow_files[@]}"; do
  [[ -f "$current_file" && ! -L "$current_file" ]] ||
    fail "$current_file must be a regular, non-symlink file"

  current_job=""
  inside_jobs=false
  inside_permissions=false
  line_number=0

  while IFS= read -r line || [[ -n "$line" ]]; do
    ((++line_number))
    [[ "$line" != *$'\t'* ]] || fail "$current_file:$line_number contains a tab"

    if [[ "$line" =~ ^permissions: ]]; then
      fail "$current_file:$line_number uses workflow-level permissions; scope permissions per job"
    fi

    if [[ "$line" == "jobs:" ]]; then
      inside_jobs=true
      continue
    fi

    if [[ "$inside_jobs" == true && "$line" =~ ^\ \ ([A-Za-z0-9_-]+):[[:space:]]*$ ]]; then
      next_job="${BASH_REMATCH[1]}"
      finish_job
      current_job="$next_job"
      job_runner=""
      job_timeout=""
      job_permissions_seen=0
      job_permission_count=0
      job_permission_name=""
      job_permission_level=""
      job_actions_read=0
      inside_permissions=false
      continue
    fi

    if [[ -n "$current_job" && "$line" =~ ^\ \ \ \ runs-on:[[:space:]]*([^[:space:]#]+) ]]; then
      [[ -z "$job_runner" ]] || fail "$current_file:$line_number duplicates runs-on"
      job_runner="${BASH_REMATCH[1]}"
    fi

    if [[ -n "$current_job" && "$line" =~ ^\ \ \ \ timeout-minutes:[[:space:]]*([^[:space:]#]+) ]]; then
      [[ -z "$job_timeout" ]] || fail "$current_file:$line_number duplicates timeout-minutes"
      job_timeout="${BASH_REMATCH[1]}"
    fi

    if [[ -n "$current_job" && "$line" =~ ^\ \ \ \ permissions:[[:space:]]*$ ]]; then
      ((++job_permissions_seen))
      inside_permissions=true
      continue
    fi

    if [[ "$inside_permissions" == true ]]; then
      if [[ "$line" =~ ^\ \ \ \ \ \ ([a-z-]+):[[:space:]]*(read|write|none)([[:space:]]*#.*)?$ ]]; then
        if [[ "${BASH_REMATCH[1]}" == "actions" ]]; then
          [[ "${BASH_REMATCH[2]}" == "read" ]] || fail "Actions permission must be read-only"
          ((++job_actions_read))
          continue
        fi
        ((++job_permission_count))
        job_permission_name="${BASH_REMATCH[1]}"
        job_permission_level="${BASH_REMATCH[2]}"
        continue
      fi
      if [[ "$line" =~ ^\ \ \ \ \ \ [^[:space:]#] ]]; then
        fail "$current_file:$line_number has an invalid permission entry"
      fi
      if [[ "$line" =~ ^\ \ \ \ [^[:space:]#] ]]; then
        inside_permissions=false
      fi
    fi

    if [[ "$line" =~ ^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*([^[:space:]#]+) ]]; then
      action_ref="${BASH_REMATCH[2]}"
      ((++total_uses))
      [[ "$action_ref" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(/[A-Za-z0-9_.@/-]+)?@[0-9a-f]{40}$ ]] ||
        fail "$current_file:$line_number action is not pinned to a full lowercase commit SHA: $action_ref"
      [[ "$line" == *" # "* ]] ||
        fail "$current_file:$line_number pinned action is missing a human-readable version comment"

      if [[ "$action_ref" == actions/checkout@* ]]; then
        ((++checkout_uses))
      elif [[ "$action_ref" == gradle/actions/setup-gradle@* ]]; then
        ((++setup_gradle_uses))
      fi
    fi

    if [[ "$line" =~ ^[[:space:]]*persist-credentials:[[:space:]]*([^[:space:]#]+) ]]; then
      [[ "${BASH_REMATCH[1]}" == "false" ]] ||
        fail "$current_file:$line_number checkout credentials must not persist"
      ((++checkout_persist_false))
    fi

    if [[ "$line" =~ ^[[:space:]]*cache-provider:[[:space:]]*([^[:space:]#]+) ]]; then
      [[ "${BASH_REMATCH[1]}" == "basic" ]] ||
        fail "$current_file:$line_number setup-gradle must use the basic cache provider"
      ((++setup_gradle_basic_cache))
    fi
  done < "$current_file"

  finish_job
done

((total_uses > 0)) || fail "no action references found"
((checkout_uses == checkout_persist_false)) ||
  fail "each checkout action must set persist-credentials: false"
((setup_gradle_uses == setup_gradle_basic_cache)) ||
  fail "each setup-gradle action must set cache-provider: basic"

release_workflow=.github/workflows/release.yml
for required_release_marker in \
  'environment: android-signing' \
  'secrets.ANA_ANDROID_SIGNING_PKCS12_BASE64' \
  'secrets.ANA_ANDROID_SIGNING_PKCS12_PASSWORD' \
  'ANA_ANDROID_SIGNING_CERT_SHA256: 0cfc2811d48cdeab3e6d857029d879e001ab9531c06784b4d48d15a847771421' \
  'assembleRelease' \
  'apksigner' \
  'org.sarmg.ana'; do
  grep -q -F "$required_release_marker" "$release_workflow" ||
    fail "$release_workflow is missing Android release marker: $required_release_marker"
done
python3 scripts/release/check-signing-secret-references.py "$release_workflow"
python3 scripts/tests/test-signing-secret-references.py
if grep -R -I -n -E 'assembleDebug|app-debug[.]apk' "$release_workflow"; then
  fail "$release_workflow contains a debug APK publication path"
fi
if grep -q -E '(ANA|XSZC)_ANDROID_SIGNING_PKCS12_' .github/workflows/build.yml; then
  fail "ordinary CI must not receive formal Android signing Secrets"
fi

printf 'workflow supply-chain check passed (%d workflows, %d pinned actions)\n' \
  "${#workflow_files[@]}" "$total_uses"
