#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/fault" ] || exec "$installed_sdk" "$@"
mode=$(cat "$directory/fault")

# Exercise the channels of the actual CLI reply. The SDK supplies the exit status.
case "${1-}:$mode" in
    run:stdout-failure)
        exec "$installed_sdk" "$@" 2>&1
        ;;
    run:silent-failure)
        status=0
        "$installed_sdk" "$@" >/dev/null 2>&1 || status=$?
        printf '%s\n' "$status" > "$directory/native-exit-status"
        exit "$status"
        ;;
    run:relocated-run-log)
        status=0
        "$installed_sdk" "$@" || status=$?
        mv "${3%/*}/stdout.log" "$directory/relocated-stdout.log"
        exit "$status"
        ;;
    --help:missing-run-command)
        "$installed_sdk" "$@" | sed '/^  run  /d'
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac
