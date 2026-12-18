# Source in ~/.zshrc:  source /home/surajwork/Coding/misc/the-thing/scripts/shell_hook.zsh
# Sends ONLY command basename (never arguments/secrets), cwd, exit code, and duration.

__tt_send_hook() {
    local sock="${XDG_RUNTIME_DIR:-/tmp}/the-thing-hooks.sock"
    [[ -S "$sock" ]] || sock="/tmp/the-thing-$(id -u)-hooks.sock"
    [[ -S "$sock" ]] || return 0
    python3 -c "import socket,sys; s=socket.socket(socket.AF_UNIX); s.settimeout(0.15); s.connect(sys.argv[1]); s.sendall(sys.argv[2].encode()); s.close()" "$sock" "$1" 2>/dev/null &!
}

__tt_preexec() {
    local first_word="${1%% *}"
    __tt_cmd_name="${first_word:t}"
    __tt_cmd_start=$EPOCHSECONDS
    __tt_send_hook "{\"type\":\"shell.started\",\"source\":\"zsh\",\"data\":{\"cmd\":\"${__tt_cmd_name}\",\"cwd\":\"$PWD\"}}"
}

__tt_precmd() {
    local rc=$?
    if [[ -n "${__tt_cmd_name:-}" ]]; then
        local dur=$(( EPOCHSECONDS - ${__tt_cmd_start:-$EPOCHSECONDS} ))
        __tt_send_hook "{\"type\":\"shell.completed\",\"source\":\"zsh\",\"data\":{\"cmd\":\"${__tt_cmd_name}\",\"exit_code\":$rc,\"duration_sec\":$dur,\"cwd\":\"$PWD\"}}"
        unset __tt_cmd_name __tt_cmd_start
    fi
}

autoload -Uz add-zsh-hook
add-zsh-hook preexec __tt_preexec
add-zsh-hook precmd __tt_precmd
