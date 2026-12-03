#!/bin/sh
set -eu

directory=${0%/*}
installed_sdk=$(cat "$directory/installed-sdk")
[ "${1-}" = init ] || exec "$installed_sdk" "$@"
mode=$(cat "$directory/fault")
printf '%s\n' "${2%/*}" > "$directory/starter-scratch"

case "$mode" in
    native-stderr)
        mkdir "$2"
        exec "$installed_sdk" "$@"
        ;;
    native-stdout)
        mkdir "$2"
        exec "$installed_sdk" "$@" 2>&1
        ;;
esac

"$installed_sdk" "$@"
case "$mode" in
    missing-project)
        mv "$2" "$2-authored"
        ;;
    transient-project)
        mv "$2" "$2-authored"
        mkdir "$2"
        mv "$2-authored" "$2/build"
        ;;
    transient-files|nonexecutable-wrapper)
        if [ "$mode" = nonexecutable-wrapper ]; then
            chmod a-x "$2/gradlew"
        fi
        mkdir -p "$2/.sarga"
        printf 'SDK build state\n' > "$2/.sarga/review-cache"
        ln -s build.gradle.kts "$2/linked.gradle.kts"
        ;;
esac
