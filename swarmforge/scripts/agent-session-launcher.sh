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
process_file="$state_dir/agent-process.edn"
exit_file="$state_dir/agent-exit.edn"

bash "$env_loader" "$agent_command" < /dev/tty &
agent_pid=$!

start_identity="$(
  ps -o lstart= -p "$agent_pid" 2>/dev/null |
    tr -d '\r' |
    sed 's/^[[:space:]]*//;s/[[:space:]]*$//'
)"

process_tmp="$process_file.tmp.$$"
printf '{:schema "forgelet.agent-process/v1"\n :generation "%s"\n :pid %s\n :start_identity "%s"\n :state :running}\n' \
  "$generation" "$agent_pid" "$start_identity" > "$process_tmp"
mv -f "$process_tmp" "$process_file"

wait "$agent_pid"
exit_status=$?

exit_tmp="$exit_file.tmp.$$"
printf '{:schema "forgelet.agent-exit/v1"\n :generation "%s"\n :pid %s\n :exit_status %s}\n' \
  "$generation" "$agent_pid" "$exit_status" > "$exit_tmp"
mv -f "$exit_tmp" "$exit_file"

# A dead child must not take the tmux server with it. The runner observes the
# exit record, applies backoff and replaces this shell when recovery is due.
while :; do
  sleep 60
done
