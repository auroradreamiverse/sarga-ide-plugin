#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ -f "$directory/fault" ] || exec "$installed_sdk" "$@"
fault=$(cat "$directory/fault")

case "${1-}:${2-}:${3-}:${4-}:$fault" in
    --version::::version-multiple-lines)
        "$installed_sdk" "$@"
        printf 'SDK launcher status\n'
        exit
        ;;
    --version::::version-without-revision)
        transform='s/^Sarga .*/Sarga /'
        ;;
    --help::::missing-command)
        transform='/^  modules list /d'
        ;;
    --help::::missing-version-command)
        transform='/^  --version /d'
        ;;
    --help::::missing-compile-command)
        transform='/^  compile  /d'
        ;;
    --help::::missing-pipeline-run)
        transform='/^  run  /d'
        ;;
    --help::::missing-operation-search)
        transform='/^  run search /d'
        ;;
    --help::::missing-pipeline-search)
        transform='/^  run pipeline search /d'
        ;;
    --help::::missing-pipeline-list)
        transform='/^  run pipeline list /d'
        ;;
    --help::::missing-search-commands)
        transform='/^  run search /d; /^  run pipeline search /d'
        ;;
    modules:list:--format:json:module-error-stderr)
        exec "$installed_sdk" modules list --format json --page 0
        ;;
    modules:list:--format:json:module-error-stdout)
        exec "$installed_sdk" modules list --format json --page 0 2>&1
        ;;
    modules:list:--format:json:module-error-silent)
        exec "$installed_sdk" modules list --format json --page 0 >/dev/null 2>&1
        ;;
    modules:list:--format:json:module-empty-response)
        exec "$installed_sdk" "$@" >/dev/null
        ;;
    modules:list:--format:json:module-null-response)
        transform='s/^.*$/null/'
        ;;
    modules:list:--format:json:module-empty-catalogue)
        exec "$installed_sdk" modules search vinyasa-unconfigured-module --format json --page-size 25 --page 1
        ;;
    modules:list:--format:json:module-missing-total)
        transform='s/,"totalCount":[0-9]+//'
        ;;
    modules:list:--format:json:module-nonobject-document)
        transform='s/^.*$/[]/'
        ;;
    modules:list:--format:json:module-nonarray-rows)
        transform='s/"rows":\[.*\],"sort":/"rows":null,"sort":/'
        ;;
    modules:list:--format:json:module-wrong-row-count)
        transform='s/"rows":\[.*\],"sort":/"rows":[],"sort":/'
        ;;
    modules:list:--format:json:module-negative-total)
        transform='s/"totalCount":[0-9]+/"totalCount":-1/'
        ;;
    modules:list:--format:json:module-out-of-range-total)
        transform='s/"totalCount":[0-9]+/"totalCount":9223372036854775808/'
        ;;
    modules:list:--format:json:module-out-of-range-page-count)
        transform='s/"totalCount":[0-9]+/"totalCount":9223372036854775807/'
        ;;
    modules:list:--format:json:module-out-of-range-page-number)
        transform='s/"page":[0-9]+,/"page":9223372036854775808,/'
        ;;
    modules:list:--format:json:module-missing-id)
        transform='s/"id":/"moduleIdentifier":/'
        ;;
    modules:list:--format:json:module-blank-id)
        transform='s/"id":"[^"]*"/"id":""/'
        ;;
    modules:list:--format:json:module-duplicate-id)
        transform='s/"id":"[^"]*"/"id":"core"/g'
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
    -C:*:run:pipeline:pipeline-text-run-status)
        transform='s/"runnable":true/"runnable":"true"/'
        ;;
    -C:*:run:pipeline:pipeline-text-project-version)
        transform='s/"version":1/"version":"1"/'
        ;;
    -C:*:run:pipeline:pipeline-zero-project-version)
        transform='s/"version":1/"version":0/'
        ;;
    -C:*:run:pipeline:pipeline-overflowing-version)
        transform='s/"version":1/"version":2147483648/'
        ;;
    -C:*:run:pipeline:pipeline-nonrunnable-selection)
        transform='s/"runnable":true/"runnable":false/'
        ;;
    -C:*:run:pipeline:pipeline-empty-library-version)
        transform='s/"runnable":true/"runnable":false/;s/"version":1/"version":""/'
        ;;
    -C:*:run:pipeline:pipeline-invalid-source)
        transform='s/"source":"[^"]*"/"source":false/'
        ;;
    -C:*:run:pipeline:pipeline-missing-registration)
        transform='s/"source":"[^"]*"/"source":null/;s/"origin":"sarga.run.json"/"origin":"unknown-registration"/'
        ;;
    -C:*:run:pipeline:pipeline-null-source)
        transform='s/"source":"[^"]*"/"source":null/'
        ;;
    -C:*:run:pipeline:pipeline-source-only)
        exec "$installed_sdk" "$@" --from "$2/preview.yaml"
        ;;
    -C:*:run:pipeline:pipeline-blank-origin)
        transform='s/"origin":"[^"]*"/"origin":""/'
        ;;
    -C:*:run:pipeline:pipeline-duplicate-id)
        transform='s/"id":":acting-preview-alternate"/"id":":acting-preview"/'
        ;;
    -C:*:run:pipeline:pipeline-registration-invalid)
        mv "$2/sarga.run.updated.json" "$2/sarga.run.json"
        exec "$installed_sdk" "$@"
        ;;
    -C:*:run:pipeline:pipeline-registration-changed|-C:*:run:pipeline:pipeline-source-relocated|-C:*:run:pipeline:pipeline-projecting-source)
        transform=''
        ;;
    modules:list:--format:json:module-trailing-document|-C:*:run:pipeline:pipeline-trailing-document)
        transform=''
        ;;
    -C:*:run:search:operation-wrong-size)
        transform='s/"pageSize":25,/"pageSize":50,/'
        ;;
    -C:*:run:search:operation-total-changed|-C:*:run:search:operation-registration-changed)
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
elif [ "$fault" = pipeline-registration-changed ]; then
    mv "$2/sarga.run.updated.json" "$2/sarga.run.json"
    mv "$2/preview.yaml" "$2/previous-preview.yaml"
elif [ "$fault" = pipeline-projecting-source ]; then
    mv "$2/expanded-preview.yaml" "$2/preview.yaml"
elif [ "$fault" = pipeline-source-relocated ]; then
    mv "$2/preview.yaml" "$directory/relocated-preview.yaml"
    ln -s "$directory/relocated-preview.yaml" "$2/preview.yaml"
elif [ "$fault" = operation-total-changed ] || [ "$fault" = operation-registration-changed ]; then
    mv "$2/sarga.run.updated.json" "$2/sarga.run.json"
fi
sed -E "$transform" "$reply"
case "$fault" in
    *-trailing-document) printf '\n{}\n' ;;
esac
