#!/bin/sh
set -eu

installed_sdk=$(cat "${0%/*}/installed-sdk")
case "${3-}" in
    convert)
        "$installed_sdk" "$@"
        if [ ! -e "$2/conversion-output-path" ]; then
            mv "$5" "$2/moved-preview.yaml"
            printf '%s\n' "$9" > "$2/conversion-output-path"
        fi
        ;;
    compile)
        "$installed_sdk" "$@"
        mv "$7" "$2/moved-code.jar"
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac
