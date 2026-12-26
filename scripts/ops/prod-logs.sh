#!/usr/bin/env bash
# 운영 Loki의 로그를 오래된 것부터 보여 준다. 읽기 전용. 40자 이상의 토큰 모양 문자열은 가린다.
#   prod-logs.sh '<LogQL>' [--since 1h] [--limit 100]
# 예: prod-logs.sh '{service="widyu-api-prod", level="ERROR"}' --since 30m
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/prod-common.sh"

query="${1:-}"
case "$query" in '' | -h | --help) usage ;; esac
shift
since=1h
limit=100
while [ "$#" -gt 0 ]; do
  [ "$#" -ge 2 ] || usage
  case "$1" in
    --since) since="$2" ;;
    --limit) limit="$2" ;;
    *) usage ;;
  esac
  shift 2
done
seconds="$(to_seconds "$since")" || usage
case "$limit" in '' | 0* | *[!0-9]*) usage ;; esac

printf '%s' "$query" |
  prod_ssh "curl -sS -m 60 -G --data-urlencode query@- -d since=${seconds}s -d limit=$limit http://127.0.0.1:3100/loki/api/v1/query_range" |
  python3 "$here/prod_format.py" "$limit"
