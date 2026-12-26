#!/usr/bin/env bash
# 운영 서버를 밖에서 확인하고, 직전 실행과 상태가 달라졌을 때만 Discord로 알린다(LLD-0237).
#
# 입력(환경변수): HEALTH_URL, DISCORD_DEPLOY_WEBHOOK_URL, RUN_URL, GH_TOKEN, GITHUB_REPOSITORY, GITHUB_OUTPUT.
#   UPTIME_RETRY_DELAY(재시도 간격 초, 기본 30).
# 출력: GITHUB_OUTPUT에 state=up|down. 워크플로가 down일 때만 "Record down state" 단계를 실행하고,
#   다음 실행은 그 단계가 실행됐는지로 직전 상태를 안다.
# 상태 조회나 알림 전송이 실패하면 0이 아닌 코드로 끝낸다. 실패한 실행은 직전 상태로 치지 않으므로 다음 실행이 다시 알린다.
set -euo pipefail

is_up() {
  curl -fsS -m 10 "$HEALTH_URL" | jq -e '.status == "UP"' >/dev/null
}

state=down
for attempt in 1 2 3 4; do
  if is_up; then
    state=up
    break
  fi
  echo "Health check attempt $attempt failed."
  if [ "$attempt" -lt 4 ]; then
    sleep "${UPTIME_RETRY_DELAY:-30}"
  fi
done

# 실행 기록이 없는 첫 실행은 직전을 정상으로 본다.
previous=up
last_run="$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/uptime.yml/runs?status=success&per_page=1" \
  --jq '.workflow_runs[0].id // empty')"
if [ -n "$last_run" ]; then
  previous="$(gh api "repos/$GITHUB_REPOSITORY/actions/runs/$last_run/jobs" \
    --jq 'if any(.jobs[].steps[]; .name == "Record down state" and .conclusion == "success") then "down" else "up" end')"
fi
echo "previous=$previous current=$state"

if [ "$state" != "$previous" ]; then
  if [ "$state" = "down" ]; then
    title="❌ [PROD] 서버 응답 없음"
    detail="서버 밖에서 상태 확인을 4번 시도했지만 정상 응답을 받지 못했습니다. 복구되면 다시 알립니다."
    color=15022157
  else
    title="✅ [PROD] 서버 응답 복구"
    detail="서버 밖에서 보낸 상태 확인에 다시 정상으로 응답합니다."
    color=3066993
  fi
  payload="$(jq -n --arg title "$title" --arg detail "$detail" --argjson color "$color" --arg run "$RUN_URL" \
    '{embeds: [{title: $title, color: $color, description: "\($detail)\n🔗 [실행 기록 보기](\($run))"}],
      allowed_mentions: {parse: []}}')"
  curl -fsS -m 10 --retry 3 -H "Content-Type: application/json" -d "$payload" "$DISCORD_DEPLOY_WEBHOOK_URL" >/dev/null
fi

echo "state=$state" >> "$GITHUB_OUTPUT"
