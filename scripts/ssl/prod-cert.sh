#!/usr/bin/env bash
# 운영 HTTPS 인증서의 첫 발급과 매일 갱신(LLD-0234). 서버에서 root로 실행한다.
#   sudo bash prod-cert.sh issue <도메인> <이메일>   첫 발급 뒤 타이머까지 설치한다. 80 포트가 비어 있어야 한다
#   sudo bash prod-cert.sh install <도메인>          이 파일과 타이머만 다시 설치한다
#   sudo widyu-prod-cert renew <도메인>              지금 한 번 갱신을 확인한다(타이머가 매일 부르는 명령)
set -euo pipefail

CERTS_VOLUME=widyu-prod_certbot_certs
WEBROOT_VOLUME=widyu-prod_certbot_webroot
NGINX_CONTAINER=widyu-nginx-prod
INSTALLED=/usr/local/sbin/widyu-prod-cert
# node-exporter가 읽는 위치(docker-compose.prod.yml). 아래 셋은 시험할 때만 바꾼다.
METRICS_DIR="${METRICS_DIR:-/var/lib/widyu-metrics}"
HTTPS_PORT="${HTTPS_PORT:-443}"
# certbot에 더 넘길 인자. --dry-run이면 인증서를 바꾸지 않고 갱신 경로만 확인한다.
read -r -a certbot_args <<< "${CERTBOT_ARGS:-}"

usage() { sed -n '2,5s/^# \{0,1\}//p' "$0" >&2; exit 2; }

issue() {
  docker volume create "$CERTS_VOLUME" > /dev/null
  docker run --rm -p 80:80 -v "$CERTS_VOLUME:/etc/letsencrypt" \
    certbot/certbot:latest certonly --standalone --keep-until-expiring \
    --non-interactive --agree-tos --email "$2" -d "$1" ${certbot_args[@]+"${certbot_args[@]}"}
}

install_timer() {
  # 릴리스 폴더는 배포 뒤 지워지므로 고정된 위치에 복사해 둔다.
  install -o root -g root -m 755 "$0" "$INSTALLED"
  install -d -m 755 "$METRICS_DIR"
  cat > /etc/systemd/system/widyu-prod-cert.service <<UNIT
[Unit]
Description=WIDYU HTTPS certificate renewal
After=docker.service network-online.target
Wants=network-online.target

[Service]
Type=oneshot
ExecStart=$INSTALLED renew $1
TimeoutStartSec=15min
UNIT
  cat > /etc/systemd/system/widyu-prod-cert.timer <<'UNIT'
[Unit]
Description=Daily WIDYU HTTPS certificate renewal

[Timer]
OnCalendar=*-*-* 19:20:00 UTC
RandomizedDelaySec=30min
Persistent=true

[Install]
WantedBy=timers.target
UNIT
  systemctl daemon-reload
  systemctl enable --now widyu-prod-cert.timer
  systemctl list-timers widyu-prod-cert.timer --no-pager
}

# Nginx가 실제로 내보내는 인증서를 본다. 파일만 보면 다시 읽기에 실패한 것을 놓친다.
served_is_current() {
  python3 - "$1" "$HTTPS_PORT" "$2" <<'PY'
import socket, ssl, sys
domain, port, pem = sys.argv[1:]
end = "-----END CERTIFICATE-----"
context = ssl.create_default_context()
context.check_hostname = False
context.verify_mode = ssl.CERT_NONE
with socket.create_connection(("127.0.0.1", int(port)), 10) as raw, context.wrap_socket(raw, server_hostname=domain) as tls:
    served = tls.getpeercert(binary_form=True)
sys.exit(0 if served == ssl.PEM_cert_to_DER_cert(pem[:pem.index(end) + len(end)]) else 1)
PY
}

served_not_after() {
  python3 - "$1" "$HTTPS_PORT" <<'PY'
import socket, ssl, sys
domain, port = sys.argv[1:]
with socket.create_connection(("127.0.0.1", int(port)), 10) as raw, \
        ssl.create_default_context().wrap_socket(raw, server_hostname=domain) as tls:
    print(ssl.cert_time_to_seconds(tls.getpeercert()["notAfter"]))
PY
}

# 어느 단계든 실패하면 지표를 갱신하지 않는다. 마지막 성공 시각이 멈춰 「인증서 갱신 실패」 알림이 온다.
renew() {
  local pem not_after file="$METRICS_DIR/widyu_tls.prom"
  docker run --rm -v "$CERTS_VOLUME:/etc/letsencrypt" -v "$WEBROOT_VOLUME:/var/www/certbot" \
    certbot/certbot:latest renew --webroot -w /var/www/certbot --quiet --no-random-sleep-on-renew ${certbot_args[@]+"${certbot_args[@]}"}
  pem=$(docker exec "$NGINX_CONTAINER" cat "/etc/letsencrypt/live/$1/fullchain.pem")
  # 다시 읽을 때마다 WebSocket을 쥔 옛 작업 프로세스가 남으므로 인증서가 바뀐 날에만 한다.
  if ! served_is_current "$1" "$pem"; then
    docker exec "$NGINX_CONTAINER" nginx -t
    docker exec "$NGINX_CONTAINER" nginx -s reload
    sleep 3
    # reload는 신호만 보내고 끝난다. 적용에 실패하면 Nginx는 옛 인증서를 계속 내보낸다.
    if ! served_is_current "$1" "$pem"; then
      echo "Nginx still serves the old certificate after reload." >&2
      exit 1
    fi
  fi
  not_after=$(served_not_after "$1")
  cat > "$file.tmp" <<METRICS
# TYPE widyu_tls_cert_not_after_seconds gauge
widyu_tls_cert_not_after_seconds $not_after
# TYPE widyu_tls_renew_last_success_seconds gauge
widyu_tls_renew_last_success_seconds $(date +%s)
METRICS
  chmod 644 "$file.tmp"
  mv -f "$file.tmp" "$file"
  echo "Certificate check succeeded for $1"
}

[[ "${2:-}" =~ ^[a-zA-Z0-9]([a-zA-Z0-9.-]*[a-zA-Z0-9])?$ ]] || usage
case "$1:$#" in
  issue:3) issue "$2" "$3"; install_timer "$2" ;;
  install:2) install_timer "$2" ;;
  renew:2) renew "$2" ;;
  *) usage ;;
esac
