#!/usr/bin/env bash
# 운영 서버의 상태를 한 번에 본다. 읽기 전용.
#   prod-status.sh [분]   ERROR 로그를 셀 최근 시간(기본 10분)
[ -n "${BASH_VERSION:-}" ] || exec bash "$0" "$@"
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
. "$here/prod-common.sh"

minutes="${1:-10}"
[ "$#" -le 1 ] || usage
case "$minutes" in '' | 0* | *[!0-9]* | ?????*) usage ;; esac

# 아래는 서버에서 돈다. 한 항목이 실패해도 나머지를 보여 준다.
prod_ssh "bash -s -- $minutes" <<'REMOTE'
echo "== 컨테이너 (상태, health, 재시작 횟수, OOM 종료 여부, 시작 시각 UTC)"
for name in widyu-api-prod widyu-nginx-prod widyu-redis-prod widyu-ai widyu-stage0 \
  widyu-prometheus-prod widyu-loki-prod widyu-promtail-prod widyu-grafana-prod widyu-node-exporter-prod; do
  info="$(docker inspect --type container -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}-{{end}} {{.RestartCount}} {{.State.OOMKilled}} {{printf "%.19s" .State.StartedAt}}' "$name" 2>&1)" ||
    info="확인 실패: ${info//$'\n'/}"
  echo "$name $info"
done

echo; echo "== 메모리와 스왑 (MB)"
free -m

echo; echo "== 디스크"
df -h /

echo; echo "== 컨테이너별 메모리"
docker stats --no-stream --format '{{.Name}}\t{{.MemUsage}}\t{{.MemPerc}}'

echo; echo "== health"
echo "API 직접: $(curl -sS -m 10 -w ' %{http_code}' http://127.0.0.1:8080/actuator/health 2>&1)"
echo "Nginx HTTPS: $(curl -sS -m 10 -w ' %{http_code}' --resolve widyu.store:443:127.0.0.1 https://widyu.store/actuator/health 2>&1)"

echo; echo "== 인증서"
metric() { awk -v name="$1" '$1 == name {printf "%d", $2}' /var/lib/widyu-metrics/widyu_tls.prom; }
expires="$(metric widyu_tls_cert_not_after_seconds)"
renewed="$(metric widyu_tls_renew_last_success_seconds)"
if [ -n "$expires" ] && [ -n "$renewed" ]; then
  echo "만료: $(TZ=Asia/Seoul date -d "@$expires" '+%F %T') ($(((expires - $(date +%s)) / 86400))일 남음)"
  echo "마지막 갱신 확인 성공: $(TZ=Asia/Seoul date -d "@$renewed" '+%F %T')"
else
  echo "확인 실패: 인증서 지표가 없습니다"
fi
TZ=Asia/Seoul systemctl list-timers widyu-prod-cert.timer --all --no-pager 2>&1

echo; echo "== 최근 $1분 API 로그"
count() {
  curl -sS -m 30 -G --data-urlencode "query=sum(count_over_time({service=\"widyu-api-prod\"$1} [$2m]))" \
    http://127.0.0.1:3100/loki/api/v1/query |
    python3 -c 'import json, sys; r = json.load(sys.stdin)["data"]["result"]; print(r[0]["value"][1] if r else 0)' 2> /dev/null ||
    echo "확인 실패"
}
# 전체가 0이면 오류가 없는 것이 아니라 로그 수집이 멈춘 것일 수 있다.
echo "ERROR: $(count ',level="ERROR"' "$1")"
echo "전체 줄: $(count '' "$1")"
exit 0
REMOTE
