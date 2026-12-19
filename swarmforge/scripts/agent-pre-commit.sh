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
Create projects with the policy; do not introduce it through an ordinary commit.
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
      parse_spec_policy <<< "$head_policy" || refuse_unrecorded_family
      [[ "$spec_policy" == "family" ]] || refuse_unrecorded_family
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
