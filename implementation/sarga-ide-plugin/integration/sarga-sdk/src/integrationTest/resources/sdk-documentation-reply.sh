#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/fault" ] || exec "$installed_sdk" "$@"
fault=$(cat "$directory/fault")

if [ "$fault" = missing-docs-command ] && [ "${1-}" = --help ]; then
    "$installed_sdk" "$@" | sed '/^  docs /d'
    exit
fi
[ "${3-}" = docs ] || exec "$installed_sdk" "$@"

case "$fault" in
    silent-failure)
        status=0
        "$installed_sdk" "$@" >/dev/null 2>&1 || status=$?
        printf '%s\n' "$status" > "$directory/native-exit-status"
        exit "$status"
        ;;
    stdout-failure)
        exec "$installed_sdk" "$@" 2>&1
        ;;
    remote-address)
        address='http://example.invalid:8000'
        ;;
    missing-authority)
        address='http:/127.0.0.1:8000'
        ;;
    unusable-port)
        address='http://127.0.0.1:65536'
        ;;
    credentials)
        address='http://preview@127.0.0.1:8000'
        ;;
    wrong-scheme)
        address='https://127.0.0.1:8000'
        ;;
    missing-port)
        address='http://127.0.0.1/'
        ;;
    hold-address|continued-output)
        address=''
        ;;
    invalid-uri)
        address='http://[invalid'
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac

(
    status=0
    "$installed_sdk" "$@" || status=$?
    printf '%s\n' "$status" > "$directory/native-exit-status"
) | while IFS= read -r line; do
    case "$line" in
        'Open: '*)
            printf '%s\n' "${line#Open: }" > "$directory/native-address"
            if [ "$fault" = continued-output ]; then
                printf '%s\n' "$line" 'Open: http://example.invalid:8000'
            elif [ -n "$address" ]; then
                printf 'Open: %s\n' "$address"
            fi
            ;;
        *)
            printf '%s\n' "$line"
            ;;
    esac
done
exit "$(cat "$directory/native-exit-status")"
