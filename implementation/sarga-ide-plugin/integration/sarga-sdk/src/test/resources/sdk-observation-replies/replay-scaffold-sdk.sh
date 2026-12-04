#!/bin/sh
set -eu

directory=${0%/*}
case "${1-}" in
    --version)
        printf '%s\n' 'Sarga recorded-sdk' ;;
    --help)
        cat "$directory/sdk-help.txt" ;;
    modules)
        printf '%s\n' '{"page":1,"pageSize":25,"totalCount":0,"pageCount":0,"rows":[]}' ;;
    *)
        exec "$directory/sdk-replay/sarga" "$@" ;;
esac
