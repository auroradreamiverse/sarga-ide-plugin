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
        exec "$installed_sdk" "$@" >/dev/null 2>&1
        ;;
    remote-address)
        address='http://example.invalid:8000'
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
    hold-address)
        address=''
        ;;
    invalid-uri)
        address='http://[invalid'
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac

"$installed_sdk" "$@" | while IFS= read -r line; do
    case "$line" in
        'Open: '*)
            printf '%s\n' "${line#Open: }" > "$directory/native-address"
            [ -z "$address" ] || printf 'Open: %s\n' "$address"
            ;;
        *)
            printf '%s\n' "$line"
            ;;
    esac
done
