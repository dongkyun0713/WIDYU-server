#!/usr/bin/env bash
# Run from a release directory; secrets stay outside release artifacts.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${PROD_ENV_FILE:?Set PROD_ENV_FILE to the absolute server environment file}"
: "${DOCKER_IMAGE_NAME:?Set DOCKER_IMAGE_NAME}"
: "${IMAGE_TAG:?Set IMAGE_TAG to the release commit SHA}"
: "${PROD_DOMAIN:?Set PROD_DOMAIN}"
[[ "$IMAGE_TAG" =~ ^[a-f0-9]{40}$ ]] || { echo "A full commit SHA is required." >&2; exit 1; }
[[ "$PROD_DOMAIN" =~ ^[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?$ ]] || exit 1
[[ "$PROD_ENV_FILE" = /* ]] || exit 1
# 새 환경 파일(LLD-0227). 사전 확인을 모두 통과한 뒤에만 PROD_ENV_FILE을 바꾼다. 비우면 기존 파일을 그대로 쓴다.
: "${PROD_ENV_CANDIDATE:=}"
env_file="$PROD_ENV_FILE"
if [[ -n "$PROD_ENV_CANDIDATE" ]]; then
  # 같은 디렉터리여야 이름 바꾸기 한 번으로 바뀐다.
  [[ "$PROD_ENV_CANDIDATE" != "$PROD_ENV_FILE" && "$PROD_ENV_CANDIDATE" != "$PROD_ENV_FILE.previous" \
    && "$(dirname "$PROD_ENV_CANDIDATE")" = "$(dirname "$PROD_ENV_FILE")" ]] \
    || { echo "PROD_ENV_CANDIDATE must be a separate file next to PROD_ENV_FILE." >&2; exit 1; }
  trap 'rm -f "$PROD_ENV_CANDIDATE"' EXIT
  env_file="$PROD_ENV_CANDIDATE"
fi
[[ -f "$env_file" ]] || { echo "Production environment file is missing." >&2; exit 1; }
: "${PROD_DEPLOY_LOCK_FILE:=/home/ec2-user/widyu-prod-deploy.lock}"
[[ "$PROD_DEPLOY_LOCK_FILE" = /* ]] || exit 1
exec 9>"$PROD_DEPLOY_LOCK_FILE"
flock -n 9 || { echo "Another production deployment is running." >&2; exit 1; }
use_env_file() {
  compose=(docker compose --project-name widyu-prod --env-file "$1" -f docker-compose.yml -f docker-compose.prod.yml)
}
use_env_file "$env_file"
# Compose의 구문 오류 문구에는 환경 파일 내용이 섞일 수 있어 빠진 항목의 이름만 출력한다.
if ! config_error=$("${compose[@]}" config --quiet 2>&1); then
  grep -oE 'required variable [A-Za-z0-9_]+ is missing a value' <<< "$config_error" >&2 || true
  echo "Compose configuration is invalid." >&2
  exit 1
fi
python3 scripts/docker/validate-prod.py "${compose[@]}"
test -s admin/dist/index.html
"${compose[@]}" pull widyu-api
# Check certificates and the rendered proxy configuration before replacing a working API.
"${compose[@]}" run --rm --no-deps --entrypoint sh certbot -c 'test -s "/etc/letsencrypt/live/$1/fullchain.pem" && test -s "/etc/letsencrypt/live/$1/privkey.pem"' sh "$PROD_DOMAIN"
"${compose[@]}" run --rm --no-deps nginx nginx -t
if [[ -n "$PROD_ENV_CANDIDATE" ]]; then
  chmod 600 "$PROD_ENV_CANDIDATE"
  if [[ -f "$PROD_ENV_FILE" ]] && cmp -s "$PROD_ENV_CANDIDATE" "$PROD_ENV_FILE"; then
    chmod 600 "$PROD_ENV_FILE"
    # 같은 값으로 다시 배포할 때 직전 파일을 덮어쓰지 않는다.
    echo "Production environment file is unchanged."
  else
    if [[ -f "$PROD_ENV_FILE" ]]; then
      trap 'rm -f "$PROD_ENV_CANDIDATE" "$PROD_ENV_FILE.previous.tmp"' EXIT
      cp -p "$PROD_ENV_FILE" "$PROD_ENV_FILE.previous.tmp"
      chmod 600 "$PROD_ENV_FILE.previous.tmp"
      mv -f "$PROD_ENV_FILE.previous.tmp" "$PROD_ENV_FILE.previous"
    fi
    mv -f "$PROD_ENV_CANDIDATE" "$PROD_ENV_FILE"
    echo "Production environment file was replaced."
  fi
  use_env_file "$PROD_ENV_FILE"
fi
"${compose[@]}" up -d --wait --wait-timeout 180 --no-build --no-deps redis widyu-ai
# ver3 판정 서버는 STAGE0_IMAGE가 있을 때만 띄운다. 이미지가 없으면 profile을 켠 설정이 거절된다.
# 자료만 쌓고 판정에 쓰지 않으므로 실패해도 API 배포를 이어 간다(LLD-0227 13절).
if "${compose[@]}" --profile stage0 config --quiet 2>/dev/null; then
  "${compose[@]}" --profile stage0 up -d --wait --wait-timeout 120 --no-build --no-deps widyu-stage0 \
    || echo "widyu-stage0 did not become healthy; continuing the API deployment." >&2
fi
"${compose[@]}" up -d --wait --wait-timeout 240 --no-build --no-deps widyu-api
for endpoint in http://127.0.0.1:8080/actuator/health http://127.0.0.1:8080/actuator/prometheus; do
  curl --fail --silent --show-error --output /dev/null --retry 12 --retry-all-errors --retry-delay 5 --connect-timeout 5 --max-time 10 "$endpoint"
done
"${compose[@]}" up -d --no-build --no-deps --force-recreate nginx
curl --fail --silent --show-error --retry 12 --retry-all-errors --retry-delay 5 --connect-timeout 5 --max-time 10 --resolve "$PROD_DOMAIN:443:127.0.0.1" "https://$PROD_DOMAIN/actuator/health"
echo "API and Nginx are healthy; starting monitoring services."
"${compose[@]}" up -d --wait --wait-timeout 180 --no-build node-exporter prometheus loki promtail grafana
for endpoint in http://127.0.0.1:9090/-/ready http://127.0.0.1:3100/ready http://127.0.0.1:3000/api/health; do
  curl --fail --silent --show-error --output /dev/null --retry 12 --retry-all-errors --retry-delay 5 --connect-timeout 5 --max-time 10 "$endpoint"
done
echo "Production deployment succeeded: $IMAGE_TAG"
# 정리 실패는 배포 결과를 바꾸지 않는다(LLD-0234).
bash scripts/docker/prod-cleanup.sh || echo "Old release cleanup failed; disk usage may keep growing." >&2
