#!/bin/sh
set -eu

html_dir="/usr/share/nginx/html"
api_base_url="${API_BASE_URL:-}"

case "$api_base_url" in
    ""|http://*|https://*) ;;
    *)
        echo "API_BASE_URL must be empty or an http(s) URL" >&2
        exit 1
        ;;
esac

if [ -n "$api_base_url" ] && printf '%s' "$api_base_url" | grep -q '[[:space:]<>]'; then
    echo "API_BASE_URL contains unsupported characters" >&2
    exit 1
fi

json_file="${html_dir}/.runtime-config.$$.json"
js_file="${html_dir}/.runtime-config.$$.js"
cleanup() {
    rm -f "$json_file" "$js_file"
}
trap cleanup EXIT HUP INT TERM

jq -nc --arg apiBaseUrl "$api_base_url" '{API_BASE_URL: $apiBaseUrl}' > "$json_file"
printf 'window.__TASKFORGE_CONFIG__ = Object.freeze(%s);\n' "$(cat "$json_file")" > "$js_file"
mv "$js_file" "${html_dir}/runtime-config.js"
trap - EXIT HUP INT TERM
