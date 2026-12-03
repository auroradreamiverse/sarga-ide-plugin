#!/bin/sh
set -eu

installed_sdk=$(cat "${0%/*}/installed-sdk")
case "${3-}" in
    convert)
        if [ -e "$2/move-before-conversion" ]; then
            mv "$5" "$2/moved-preview.yaml"
            printf '%s\n' "$9" > "$2/conversion-output-path"
            exec "$installed_sdk" "$@"
        fi
        "$installed_sdk" "$@"
        if [ -e "$2/unsupported-conversion" ]; then
            sed 's/^schema_version: 1$/schema_version: 2/' "$9" > "$9.updated"
            mv "$9.updated" "$9"
            printf '%s\n' "$9" > "$2/conversion-output-path"
        elif [ ! -e "$2/conversion-output-path" ]; then
            mv "$5" "$2/moved-preview.yaml"
            printf '%s\n' "$9" > "$2/conversion-output-path"
        fi
        ;;
    compile)
        "$installed_sdk" "$@"
        if [ -f "$2/relocate-compile-output" ]; then
            destination=$(cat "$2/relocate-compile-output")
            mv "$7" "$destination"
            ln -s "$destination" "$7"
        else
            mv "$7" "$2/moved-code.jar"
        fi
        ;;
    *)
        exec "$installed_sdk" "$@"
        ;;
esac
