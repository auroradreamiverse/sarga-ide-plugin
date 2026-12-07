#!/bin/sh
set -eu

directory=${0%/*}
if [ "${1-}:${3-}:${4-}:${5-}" = "-C:ide:serve:--session" ]; then
    [ -n "${6-}" ]
    sed "s/sdk-test-session/$6/g" "$directory/ready.json"
    exec sleep 60
fi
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
gate="$directory/paused-reply-$index"
waits=0
while [ -f "$gate" ]; do
    waits=$((waits + 1))
    [ "$waits" -le 400 ] || exit 124
    sleep 0.025
done
sed "s/sdk-test-request-id/$request_id/g" "$directory/reply-$index.ndjson"
exit "$(cat "$directory/exit-$index")"
