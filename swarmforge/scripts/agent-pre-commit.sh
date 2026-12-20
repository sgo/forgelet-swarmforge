#!/usr/bin/env bash
set -euo pipefail

root="$(git rev-parse --show-toplevel)"
[[ -f "$root/.swarmforge/single-agent" ]] || exit 0

# The host records the operator-supplied mission before any agent card exists.
# That one operator-owned file is not agent work and must not wait for a spec.
staged="$(git -C "$root" diff --cached --name-only --diff-filter=ACMRTUXB)"
[[ "$staged" == "mission.md" ]] && exit 0

# Opening a project records refreshed runtime files as one managed checkpoint.
# This exception is deliberately narrow: the invoking process must identify the
# managed sync, and every staged path must be one forge.bb owns.
if [[ "${SWARMFORGE_MANAGED_RUNTIME_SYNC:-}" == "1" && -n "$staged" ]]; then
  managed_runtime=true
  while IFS= read -r path; do
    case "$path" in
      swarmforge/scripts/*|\
      swarmforge/roles/*|\
      swarmforge/constitution/articles/*|\
      swarmforge/swarmforge.conf|\
      swarmforge/constitution.prompt)
        ;;
      *)
        managed_runtime=false
        ;;
    esac
  done <<< "$staged"
  [[ "$managed_runtime" == "true" ]] && exit 0
fi

# Family-spec is a committed project configuration, not an inference from an
# absent features directory and not an agent-supplied environment override.
# A missing file keeps the historical project-spec gate. A malformed or
# unsupported file fails closed before any helper can report approval.
parse_spec_policy() {
  spec_policy=""
  spec_policy_count=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    trimmed="${line#"${line%%[![:space:]]*}"}"
    trimmed="${trimmed%"${trimmed##*[![:space:]]}"}"
    [[ -z "$trimmed" || "$trimmed" == \#* ]] && continue
    case "$trimmed" in
      spec_policy=project|spec_policy=family)
        spec_policy="${trimmed#spec_policy=}"
        spec_policy_count=$((spec_policy_count + 1))
        ;;
      *)
        return 1
        ;;
    esac
  done
  [[ "$spec_policy_count" -eq 1 ]] || return 1
  case "$spec_policy" in
    project|family) return 0 ;;
    *) return 1 ;;
  esac
}

valid_git_oid() {
  [[ "$1" =~ ^[0-9a-f]{40}([0-9a-f]{24})?$ ]]
}

parse_migration_record() {
  migration_schema=""
  migration_source_policy=""
  migration_target_policy=""
  migration_source_commit=""
  migration_source_tree=""
  migration_source_policy_blob=""
  migration_source_stages_blob=""
  migration_target_policy_blob=""
  migration_target_stages_blob=""
  migration_template_state=""
  migration_language=""
  migration_migrated_at=""
  migration_count=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%$'\r'}"
    trimmed="${line#"${line%%[![:space:]]*}"}"
    trimmed="${trimmed%"${trimmed##*[![:space:]]}"}"
    [[ -z "$trimmed" || "$trimmed" == \#* ]] && continue
    [[ "$trimmed" == *=* ]] || return 1
    key="${trimmed%%=*}"
    value="${trimmed#*=}"
    variable=""
    case "$key" in
      schema) variable=migration_schema ;;
      source_policy) variable=migration_source_policy ;;
      target_policy) variable=migration_target_policy ;;
      source_commit) variable=migration_source_commit ;;
      source_tree) variable=migration_source_tree ;;
      source_policy_blob) variable=migration_source_policy_blob ;;
      source_stages_blob) variable=migration_source_stages_blob ;;
      target_policy_blob) variable=migration_target_policy_blob ;;
      target_stages_blob) variable=migration_target_stages_blob ;;
      template_state) variable=migration_template_state ;;
      language) variable=migration_language ;;
      migrated_at) variable=migration_migrated_at ;;
      *) return 1 ;;
    esac
    [[ -z "${!variable}" ]] || return 1
    printf -v "$variable" '%s' "$value"
    migration_count=$((migration_count + 1))
  done
  [[ "$migration_count" -eq 12 ]] || return 1
  [[ "$migration_schema" == "forgelet.spec-policy-migration/v1" ]] || return 1
  [[ "$migration_source_policy" == "project"
     || "$migration_source_policy" == "absent" ]] || return 1
  [[ "$migration_target_policy" == "family" ]] || return 1
  [[ "$migration_template_state" == "generic"
     || "$migration_template_state" == "java-maven" ]] || return 1
  [[ -n "$migration_language" && -n "$migration_migrated_at" ]] || return 1
  valid_git_oid "$migration_source_commit" || return 1
  valid_git_oid "$migration_source_tree" || return 1
  valid_git_oid "$migration_source_stages_blob" || return 1
  valid_git_oid "$migration_target_policy_blob" || return 1
  valid_git_oid "$migration_target_stages_blob" || return 1
  if [[ "$migration_source_policy_blob" != "absent" ]]; then
    valid_git_oid "$migration_source_policy_blob" || return 1
  fi
}

authorize_spec_policy_migration() {
  local record="$root/.swarmforge/spec-policy-migration.conf"
  [[ -f "$record" && ! -L "$record" ]] || return 1
  local mode
  mode="$(stat -f '%Lp' "$record" 2>/dev/null || stat -c '%a' "$record" 2>/dev/null || true)"
  [[ "$mode" =~ ^[0-7]+$ ]] || return 1
  (( (8#$mode & 077) == 0 )) || return 1
  parse_migration_record < "$record" || return 1
  [[ "$(git -C "$root" rev-parse --verify HEAD^{commit} 2>/dev/null || true)" == "$migration_source_commit" ]] || return 1
  [[ "$(git -C "$root" rev-parse --verify HEAD^{tree} 2>/dev/null || true)" == "$migration_source_tree" ]] || return 1
  [[ "$(git -C "$root" rev-parse --verify HEAD:stages.edn 2>/dev/null || true)" == "$migration_source_stages_blob" ]] || return 1

  local status_lines="$(
    git -C "$root" status --porcelain=v1 --untracked-files=all 2>/dev/null || true
  )"
  local seen_stages=0 seen_policy=0 status_count=0
  local line xy path
  while IFS= read -r line; do
    [[ -n "$line" ]] || continue
    [[ "${#line}" -ge 4 ]] || return 1
    xy="${line:0:2}"
    path="${line:3}"
    case "$xy" in
      "M "|"A ") ;;
      *) return 1 ;;
    esac
    case "$path" in
      stages.edn) seen_stages=$((seen_stages + 1)) ;;
      swarmforge/spec-policy.conf) seen_policy=$((seen_policy + 1)) ;;
      *) return 1 ;;
    esac
    status_count=$((status_count + 1))
  done <<< "$status_lines"
  [[ "$status_count" -eq 2 && "$seen_stages" -eq 1 && "$seen_policy" -eq 1 ]] || return 1

  if git -C "$root" cat-file -e HEAD:swarmforge/spec-policy.conf 2>/dev/null; then
    [[ "$migration_source_policy" == "project" ]] || return 1
    [[ "$migration_source_policy_blob" != "absent" ]] || return 1
    [[ "$(git -C "$root" rev-parse --verify HEAD:swarmforge/spec-policy.conf 2>/dev/null || true)" == "$migration_source_policy_blob" ]] || return 1
    local head_policy
    head_policy="$(git -C "$root" show HEAD:swarmforge/spec-policy.conf 2>/dev/null || true)"
    parse_spec_policy <<< "$head_policy" || return 1
    [[ "$spec_policy" == "project" ]] || return 1
  else
    [[ "$migration_source_policy" == "absent" ]] || return 1
    [[ "$migration_source_policy_blob" == "absent" ]] || return 1
  fi

  [[ "$(git -C "$root" rev-parse --verify :swarmforge/spec-policy.conf 2>/dev/null || true)" == "$migration_target_policy_blob" ]] || return 1
  [[ "$(git -C "$root" rev-parse --verify :stages.edn 2>/dev/null || true)" == "$migration_target_stages_blob" ]] || return 1
  local stages_mode policy_mode
  stages_mode="$(git -C "$root" ls-files -s -- stages.edn 2>/dev/null | awk '{print $1}')"
  policy_mode="$(git -C "$root" ls-files -s -- swarmforge/spec-policy.conf 2>/dev/null | awk '{print $1}')"
  [[ "$stages_mode" == "100644" && "$policy_mode" == "100644" ]] || return 1

  local staged_policy staged_stages
  staged_policy="$(git -C "$root" show :swarmforge/spec-policy.conf 2>/dev/null || true)"
  parse_spec_policy <<< "$staged_policy" || return 1
  [[ "$spec_policy" == "family" ]] || return 1
  staged_stages="$(git -C "$root" show :stages.edn 2>/dev/null || true)"
  if grep -Eq ':name[[:space:]]+"spec"|gherkin-mutation' <<< "$staged_stages"; then
    return 1
  fi
  grep -Eq ':name[[:space:]]+"harden"' <<< "$staged_stages" || return 1
  return 0
}

policy_file="$root/swarmforge/spec-policy.conf"
if [[ -e "$policy_file" || -L "$policy_file" ]]; then
  refuse_invalid_policy() {
    cat >&2 <<'MSG'
Commit refused: swarmforge/spec-policy.conf is malformed or unsupported.
Use exactly one spec_policy=project or spec_policy=family assignment.
A missing policy defaults to project; an invalid policy never exempts a commit.
Do not use --no-verify.
MSG
    exit 1
  }
  refuse_unrecorded_family() {
    cat >&2 <<'MSG'
Commit refused: Family-spec policy is not recorded at HEAD.
Create new projects with the policy. Convert an existing idle project with:
  get-agent-project --migrate-spec-policy family <project>
Do not introduce the policy through a hand-edited commit.
Do not use --no-verify.
MSG
    exit 1
  }
  [[ -f "$policy_file" && ! -L "$policy_file" ]] ||
    refuse_invalid_policy
  parse_spec_policy < "$policy_file" || refuse_invalid_policy
  case "$spec_policy" in
    project) ;;
    family)
      head_policy="$(git -C "$root" show HEAD:swarmforge/spec-policy.conf 2>/dev/null || true)"
      if parse_spec_policy <<< "$head_policy" && [[ "$spec_policy" == "family" ]]; then
        exit 0
      fi
      authorize_spec_policy_migration || refuse_unrecorded_family
      exit 0
      ;;
    *) refuse_invalid_policy ;;
  esac
fi

export PATH="/opt/homebrew/bin:${HOME:-}/.local/bin:$PATH"

helper="${SWARMFORGE_STAGE_HELPER:-}"
if [[ -z "$helper" && -f "$root/swarmforge/scripts/stage.bb" ]]; then
  helper="$root/swarmforge/scripts/stage.bb"
fi
if [[ -z "$helper" && -f "$root/swarmforge/scripts/stage.sh" ]]; then
  helper="$root/swarmforge/scripts/stage.sh"
fi
if [[ -z "$helper" ]]; then
  runtime_config="${FORGELET_STAGE_RUNTIME_CONFIG:-${XDG_CONFIG_HOME:-${HOME:-}/.config}/forgelet/stage-runtime.json}"
  if [[ -f "$runtime_config" && ! -L "$runtime_config" ]]; then
    runtime_mode="$(stat -f '%Lp' "$runtime_config" 2>/dev/null || stat -c '%a' "$runtime_config" 2>/dev/null || true)"
    if [[ "$runtime_mode" =~ ^[0-7]+$ ]] && (( (8#$runtime_mode & 077) == 0 )); then
      stage_home="$(
        python3 -c 'import json,sys; data=json.load(open(sys.argv[1])); value=data.get("stageHome"); print(value if isinstance(value,str) else "")' \
          "$runtime_config" 2>/dev/null || true
      )"
    fi
    if [[ -n "${stage_home:-}" && -f "$stage_home/stage.sh" && ! -L "$stage_home/stage.sh" ]]; then
      helper="$stage_home/stage.sh"
    elif [[ -n "${stage_home:-}" && -f "$stage_home/stage.bb" && ! -L "$stage_home/stage.bb" ]]; then
      helper="$stage_home/stage.bb"
    fi
  fi
fi

if [[ -z "$helper" || ( ! -f "$helper" && ! -L "$helper" ) ]]; then
  cat >&2 <<'MSG'
Commit refused: no stage approval interface is available.
Set SWARMFORGE_STAGE_HELPER or configure the MCP stage runtime's stageHome.
The approval check fails closed; do not use --no-verify.
MSG
  exit 1
fi

if [[ "$helper" == *.bb ]]; then
  approval_output="$(
    bb "$helper" approval-status --root "$root" 2>/dev/null || true
  )"
else
  approval_output="$(
    "$helper" approval-status --root "$root" 2>/dev/null || true
  )"
fi

if [[ "$approval_output" != "approved" ]]; then
  cat >&2 <<'MSG'
Commit refused: the current spec bundle is not approved.
If approval was expected, the stage approval interface was unavailable or
returned invalid state.
Run:
  bb swarmforge/scripts/stage.bb propose spec <files...>
  bb swarmforge/scripts/stage.bb approve <proposal> --words "<operator words>"
Do not use --no-verify.
MSG
  exit 1
fi
