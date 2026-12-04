#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")

patch_conversion() {
    case "$1" in
        unsupported-schema)
            sed 's/^schema_version: 1$/schema_version: 2/' "$2"
            ;;
        fractional-schema)
            sed 's/^schema_version: 1$/schema_version: 1.5/' "$2"
            ;;
        oversized-schema)
            sed 's/^schema_version: 1$/schema_version: 4294967297/' "$2"
            ;;
        fractional-identity)
            sed 's/^  version: 1$/  version: 1.5/' "$2"
            ;;
        oversized-identity)
            sed 's/^  version: 1$/  version: 4294967297/' "$2"
            ;;
        duplicate-node)
            cat "$2"
            printf '%s\n' '  compose:' '    "performance":' '      pipeline: {"id":"example.acting.review","version":1}'
            ;;
        invalid-type-versions)
            sed '/sarga[.]acting[.]performance/s/"version":1/"version":0/
                 /sarga[.]blender[.]render-tool/s/"version":1/"version":1.5/
                 /sarga[.]blender[.]native-asset-bundle/s/"version":1/"version":4294967297/' "$2"
            ;;
        untyped-graph-bindings)
            sed '/^  steps:/i\
  parameters:\
    "caption": {"required":false}
            /sarga[.]acting[.]preview-frames/s/"id":"sarga.acting.preview-frames"/"id":" "/
            /"animation": {"output":/a\
        "unresolved": {"step":"performance"}
            /        "scene": {"input":/a\
      parameters: {"parameter":"caption"}
            ' "$2"
            ;;
        *)
            printf 'Unknown conversion fixture mode %s\n' "$1" >&2
            return 1
            ;;
    esac
}

if [ "${1-}" = "--help" ]; then
    "$installed_sdk" "$@" | awk '$1 != "ide"'
    exit
fi

case "${3-}" in
    convert)
        if [ -e "$2/move-before-conversion" ]; then
            mv "$5" "$2/moved-preview.yaml"
            printf '%s\n' "$9" > "$2/conversion-output-path"
            exec "$installed_sdk" "$@"
        fi
        "$installed_sdk" "$@"
        if [ -f "$directory/authored-inspection-only" ]; then
            exit
        fi
        if [ -f "$2/conversion-fault" ]; then
            patch_conversion "$(cat "$2/conversion-fault")" "$9" > "$9.updated"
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
