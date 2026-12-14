#!/bin/sh
# Both values are substituted into the nginx config, where a quote, semicolon or newline would
# rewrite it. Each is checked whole with `case` (never grep, sed or expr, which look at one line
# at a time and would let a later line of a multi-line value through). The key rule mirrors
# `ApiKeys.KEY_FORMAT` in the control plane. Neither value is ever printed.
set -eu
LC_ALL=C
export LC_ALL

KEY_PREFIX='ar_'
KEY_BODY_LENGTH=43

fail() {
    echo "$1" >&2
    exit 1
}

key="${AGENT_RUNNER_CLIENT_KEY:-}"
case "$key" in
    "${KEY_PREFIX}"*) body="${key#"${KEY_PREFIX}"}" ;;
    *) fail "AGENT_RUNNER_CLIENT_KEY must be set to an API key" ;;
esac
[ "${#body}" -eq "$KEY_BODY_LENGTH" ] || fail "AGENT_RUNNER_CLIENT_KEY must be set to an API key"
case "$body" in
    *[!A-Za-z0-9_-]*) fail "AGENT_RUNNER_CLIENT_KEY must be set to an API key" ;;
esac

# An origin only: a path or trailing slash would become a URI part in `proxy_pass` and rewrite
# request paths. https is refused because nginx does not verify upstream certificates by default.
upstream="${CONTROL_PLANE_UPSTREAM:-}"
UPSTREAM_ERROR="CONTROL_PLANE_UPSTREAM must be an http origin"
case "$upstream" in
    http://*|https://*) rest="${upstream#*://}" ;;
    *) fail "$UPSTREAM_ERROR" ;;
esac
host="${rest%%:*}"
[ -n "$host" ] || fail "$UPSTREAM_ERROR"
case "$host" in
    *[!A-Za-z0-9.-]*) fail "$UPSTREAM_ERROR" ;;
esac
if [ "$host" != "$rest" ]; then
    port="${rest#*:}"
    case "$port" in
        *[!0-9]*) fail "$UPSTREAM_ERROR" ;;
    esac
    [ "${#port}" -ge 1 ] && [ "${#port}" -le 5 ] || fail "$UPSTREAM_ERROR"
fi
