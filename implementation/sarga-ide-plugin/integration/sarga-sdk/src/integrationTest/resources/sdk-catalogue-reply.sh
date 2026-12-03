#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/fault" ] || exec "$installed_sdk" "$@"
fault=$(cat "$directory/fault")

case "${1-}:${2-}:${3-}:${4-}:$fault" in
    --help::::missing-command)
        transform='/^  modules list /d'
        ;;
    --help::::missing-operation-search)
        transform='/^  run search /d'
        ;;
    --help::::missing-pipeline-search)
        transform='/^  run pipeline search /d'
        ;;
    --help::::missing-search-commands)
        transform='/^  run search /d; /^  run pipeline search /d'
        ;;
    modules:list:--format:json:module-missing-total)
        transform='s/,"totalCount":[0-9]+//'
        ;;
    modules:list:--format:json:module-wrong-page)
        [ "${8-}" = 2 ] || exec "$installed_sdk" "$@"
        transform='s/"page":2,/"page":1,/'
        ;;
    modules:list:--format:json:module-total-changed)
        [ "${8-}" = 1 ] || exec "$installed_sdk" "$@"
        transform=''
        ;;
    -C:*:run:pipeline:pipeline-missing-count)
        transform='s/"pageCount":[0-9]+,//'
        ;;
    -C:*:run:pipeline:pipeline-missing-name)
        transform='s/"name":/"displayName":/'
        ;;
    -C:*:run:search:operation-wrong-size)
        transform='s/"pageSize":25,/"pageSize":50,/'
        ;;
    -C:*:run:search:operation-total-changed)
        [ "${11-}" = 1 ] || exec "$installed_sdk" "$@"
        transform=''
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac

reply=$(mktemp "$directory/reply.XXXXXX")
trap 'rm -f -- "$reply"' 0
"$installed_sdk" "$@" > "$reply"
if [ "$fault" = module-total-changed ]; then
    total=$(grep -o '"totalCount":[0-9][0-9]*' "$reply" | cut -d: -f2)
    new_total=$((total + 1))
    pages=$(((new_total + 24) / 25))
    transform="s/\"totalCount\":[0-9]+/\"totalCount\":$new_total/;s/\"pageCount\":[0-9]+/\"pageCount\":$pages/"
elif [ "$fault" = operation-total-changed ]; then
    mv "$2/sarga.run.updated.json" "$2/sarga.run.json"
fi
sed -E "$transform" "$reply"
