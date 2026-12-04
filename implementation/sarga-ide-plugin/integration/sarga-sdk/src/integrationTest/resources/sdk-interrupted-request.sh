#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/interrupted-command" ] || exec "$installed_sdk" "$@"
command_name=$(cat "$directory/interrupted-command")
payload=

case "$command_name:${1-}:${3-}:${4-}" in
    version:--version::|operation-search:-C:run:search|pipeline-search:-C:run:pipeline)
        ;;
    init:init:*)
        printf '%s\n' "${2%/*}" > "$directory/native-temporary"
        ;;
    pipeline-graph:ide:--session:*)
        payload=$(mktemp "$directory/native-request.XXXXXX")
        trap 'rm -f "$payload"' EXIT
        cat > "$payload"
        case "$(cat "$payload")" in
            *'"operation":"pipeline.graph"'*) ;;
            *) "$installed_sdk" "$@" < "$payload"; exit $? ;;
        esac
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac

# Run the installed CLI and hold its reply so the test can interrupt the caller.
status=0
if [ -n "$payload" ]; then
    "$installed_sdk" "$@" < "$payload" > "$directory/native-reply" &
    native=$!
else
    "$installed_sdk" "$@" > "$directory/native-reply" || status=$?
fi
mkfifo "$directory/resume-command"
printf '%s\n' "$$" > "$directory/waiting-process.tmp"
mv "$directory/waiting-process.tmp" "$directory/waiting-process"
if [ -n "$payload" ]; then
    wait "$native" || status=$?
fi
IFS= read -r _ < "$directory/resume-command"
cat "$directory/native-reply"
exit "$status"
