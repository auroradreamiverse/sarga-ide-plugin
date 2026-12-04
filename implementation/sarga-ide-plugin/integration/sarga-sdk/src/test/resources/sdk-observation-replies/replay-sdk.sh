#!/bin/sh
set -eu

directory=${0%/*}
[ "${1-}:${2-}:${3-}" = "ide:request:--session" ]
request=$(cat)
request_id=$(printf '%s\n' "$request" | sed -n 's/^.*"requestId":"\([a-f0-9-]*\)".*$/\1/p')
operation=$(printf '%s\n' "$request" | sed -n 's/^.*"operation":"\([^"]*\)".*$/\1/p')
[ -n "$request_id" ] && [ -n "$operation" ]
index=0
while [ -f "$directory/request-$index.json" ]; do
    index=$((index + 1))
done
printf '%s\n' "$request" > "$directory/request-$index.json"
[ "$operation" = "$(cat "$directory/operation-$index")" ]
sed "s/sdk-test-request-id/$request_id/g" "$directory/reply-$index.ndjson"
exit "$(cat "$directory/exit-$index")"
