#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/interrupted-command" ] || exec "$installed_sdk" "$@"
command_name=$(cat "$directory/interrupted-command")

case "$command_name:${1-}:${3-}:${4-}" in
    version:--version::|operation-search:-C:run:search|pipeline-search:-C:run:pipeline)
        ;;
    init:init:*)
        printf '%s\n' "${2%/*}" > "$directory/native-temporary"
        ;;
    convert:-C:convert:--pipeline)
        printf '%s\n' "${9%/*}" > "$directory/native-temporary"
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac

# Run the installed CLI and hold its reply so the test can interrupt the caller.
"$installed_sdk" "$@" > "$directory/native-reply"
mkfifo "$directory/resume-command"
printf '%s\n' "$$" > "$directory/waiting-process.tmp"
mv "$directory/waiting-process.tmp" "$directory/waiting-process"
IFS= read -r _ < "$directory/resume-command"
cat "$directory/native-reply"
