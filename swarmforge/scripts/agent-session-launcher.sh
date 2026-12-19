#!/usr/bin/env bash
set -u

# Run one single-agent child while keeping its tmux pane alive. The pane is the
# boundary that exposes only bounded process and exit facts to agent-runner;
# the child's terminal output remains in tmux and is never copied to a file.

if [[ $# -ne 4 ]]; then
  echo "usage: agent-session-launcher.sh ENV_LOADER COMMAND GENERATION STATE_DIR" >&2
  exit 64
fi

env_loader="$1"
agent_command="$2"
generation="$3"
state_dir="$4"

launcher_dir="$(
  CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd
)"
foreground="$launcher_dir/agent-session-child.bb"

if [[ ! -f "$foreground" ]]; then
  echo "agent-session-launcher: foreground child boundary not found" >&2
  exit 70
fi

# Exec keeps this script from becoming another process between tmux and the
# foreground boundary. The Babashka child inherits stdin, stdout and stderr for
# the TUI process instead of reopening /dev/tty.
exec bb "$foreground" "$env_loader" "$agent_command" "$generation" "$state_dir"
