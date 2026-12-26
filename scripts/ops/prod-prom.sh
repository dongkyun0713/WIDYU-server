#!/usr/bin/env bash
# 운영 Prometheus를 조회한다. 읽기 전용.
#   prod-prom.sh '<PromQL>'              지금 값
#   prod-prom.sh '<PromQL>' --range 1h   최근 1시간의 변화(약 30개 시점, 한국 시간). 단위는 s, m, h, d
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/prod-common.sh"

query="${1:-}"
case "$query" in '' | -h | --help) usage ;; esac
path=query
params=""
case "$#:${2:-}" in
  1:) ;;
  3:--range)
    seconds="$(to_seconds "$3")" || usage
    step=$((seconds / 30))
    if [ "$step" -lt 15 ]; then step=15; fi
    now="$(date +%s)"
    path=query_range
    params=" -d start=$((now - seconds)) -d end=$now -d step=$step"
    ;;
  *) usage ;;
esac

printf '%s' "$query" |
  prod_ssh "curl -sS -m 30 -G --data-urlencode query@-$params http://127.0.0.1:9090/api/v1/$path" |
  python3 "$here/prod_format.py"
