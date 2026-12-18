# Source in ~/.bashrc:  source /home/surajwork/Coding/misc/the-thing/scripts/shell_hook.bash
# Sends ONLY command basename (never arguments/secrets), cwd, exit code, and duration.

__tt_send_hook() {
    local sock="${XDG_RUNTIME_DIR:-/tmp}/the-thing-hooks.sock"
    [ -S "$sock" ] || sock="/tmp/the-thing-$(id -u)-hooks.sock"
    [ -S "$sock" ] || return 0
    (python3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); s.settimeout(0.15); s.connect(sys.argv[1]); s.sendall(sys.argv[2].encode()); s.close()" "$sock" "$1" 2>/dev/null &)
}

__tt_preexec_bash() {
    [ -n "${COMP_LINE:-}" ] && return
    local cmd="${BASH_COMMAND%% *}"
    cmd="${cmd##*/}"
    [ "$cmd" = "__tt_precmd_bash" ] && return
    __tt_cmd_name="$cmd"
    __tt_cmd_start="$SECONDS"
    __tt_send_hook "{\"type\":\"shell.started\",\"source\":\"bash\",\"data\":{\"cmd\":\"${__tt_cmd_name}\",\"cwd\":\"$PWD\"}}"
}

__tt_precmd_bash() {
    local rc=$?
    if [ -n "${__tt_cmd_name:-}" ]; then
        local dur=$(( SECONDS - ${__tt_cmd_start:-$SECONDS} ))
        __tt_send_hook "{\"type\":\"shell.completed\",\"source\":\"bash\",\"data\":{\"cmd\":\"${__tt_cmd_name}\",\"exit_code\":$rc,\"duration_sec\":$dur,\"cwd\":\"$PWD\"}}"
        unset __tt_cmd_name __tt_cmd_start
    fi
}

trap '__tt_preexec_bash' DEBUG
PROMPT_COMMAND="__tt_precmd_bash${PROMPT_COMMAND:+;$PROMPT_COMMAND}"
