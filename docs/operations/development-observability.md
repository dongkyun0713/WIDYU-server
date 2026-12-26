# 개발 서버 오류 관측

`docker compose`는 Grafana(3000), Prometheus(9090), Loki(3100), Node Exporter(9100)를 Oracle loopback에만 바인딩한다. Grafana는 Nginx가 HTTPS 경로로 프록시하며, 나머지 도구 포트는 외부에 열지 않는다.

프론트 개발자는 `https://dev.widyu.store/grafana/`에서 Grafana에 접속한다. Grafana 계정을 사용하며 익명 접근과 공개 회원가입은 비활성화한다.

로컬 `scripts/docker/dev-up.sh`는 Grafana 대시보드와 데이터소스만 시작한다. alert rule과 알림 중계 서버(`alert-relay`)는 `docker-compose.dev-server.yml`에서 Oracle 개발 서버에만 띄우므로, 로컬 API ERROR 로그는 Discord로 전송되지 않는다.

## Discord 알림 (LLD-0084)

Grafana 규칙은 아래 다섯 가지로 나뉘고, `alert-relay`가 Discord 메시지를 만든다. 같은 기능의 오류는 몇 건이든 메시지 하나로 묶이고, 메시지에 최근 15분 건수와 앞 3건의 요청자·대상·예외·traceId가 붙는다.

| 알림 | 조건 |
| --- | --- |
| 🚨 API 실패 | 5xx로 끝난 요청(처리하지 못한 예외, 5xx로 분류된 업무 예외). 첫 줄은 Swagger summary(기능 이름) |
| 🔌 WebSocket 실패 | 심박·위치·센서 등 STOMP 메시지 처리 중 난 서버 오류. 목적지와 보낸 회원을 보여 준다 |
| ⏰ 스케줄러 실패 | `scheduling-N` 스레드의 ERROR |
| 📵 푸시 알림 발송 실패 | FCM 재시도를 다 쓴 최종 실패 |
| ⚠️ 기타 ERROR | 위에 속하지 않는 ERROR |

오류 로그 없이 생기는 이상은 Prometheus 지표로 따로 알린다(LLD-0213). 로그를 다시 읽지 않고 현재 값과 먼저 볼 곳만 보내며 AI 분석은 붙이지 않는다.

| 알림 | 조건 |
| --- | --- |
| 📉 앱이 5분 넘게 응답하지 않습니다 (빨강) | `up{job="widyu-api"}`가 5분 동안 0이거나 수집 대상이 사라짐. 배포 중 재시작(약 2분)은 울리지 않는다 |
| 📉 요청이 거의 들어오지 않습니다 | 앱은 살아 있는데 30분 요청이 100건 미만으로 10분 지속(평소 약 500건) |
| 📉 4xx 응답이 갑자기 늘었습니다 | 같은 상태 코드의 4xx가 10분에 30건 초과. 상태 코드별로 따로 온다 |
| 📉 평균 응답 시간이 1초를 넘었습니다 | 5분 평균 응답 시간이 1초 초과로 5분 지속 |
| 📉 심박 판정 서버 호출이 계속 실패합니다 (빨강) | 심박 판정 서버(`/api/hr`) 호출의 실패나 시간 초과가 5분 동안 매 2분 창마다 있음(LLD-0222). 호출이 실패한 묶음은 남은 심박의 위급 판정을 건너뛴다. 한 번의 실패는 기타 ERROR가 알린다 |

4xx 비즈니스 예외·입력 검증 실패와 해소 알림은 보내지 않는다. `ANTHROPIC_API_KEY`가 있으면 relay가 오류 시점의 배포 커밋 소스와 스택으로 Claude 분석을 같은 메시지에 덧붙인다. AI에는 회원 ID·traceId·실제 URI를 보내지 않고, 예외 메시지의 입력값도 가린다. 하루 분석 수는 `ALERT_AI_DAILY_LIMIT`(기본 50)로 제한한다. 분석은 이력으로 계속 보관하고, 같은 원인이면 `ALERT_AI_REUSE_DAYS`(기본 7일) 안에서 재사용한다. 재사용 조건은 그 사이 스택에 나온 코드, `resources/` 설정, `build.gradle`이 바뀌지 않았다는 것이다.

잘못된 분석을 다시 받으려면 키 일부(예: 기능 이름)로 무효화한다. 다음 발생 때 새로 분석하고, 이전 분석은 이력으로 남는다.

```bash
docker exec widyu-alert-relay python relay.py --invalidate "앨범 업로드 완료"
```

분석 이력과 작업 큐는 Docker 볼륨(`alert_relay_data`)의 SQLite에 있다. 볼륨은 컨테이너를 바꿔도 남지만 호스트 디스크 손실은 막지 못하므로, 필요하면 백업 파일을 만들어 서버 밖에 보관한다.

```bash
docker exec widyu-alert-relay python relay.py --backup /data/backup.sqlite3
docker cp widyu-alert-relay:/data/backup.sqlite3 ./relay-backup-$(date +%F).sqlite3
# 복구: 컨테이너를 멈추고 백업 파일을 볼륨의 relay.sqlite3로 되돌린 뒤 다시 띄운다
docker compose -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.dev-server.yml stop alert-relay
docker run --rm -v widyu_alert_relay_data:/data -v "$PWD":/backup alpine \
  sh -c 'rm -f /data/relay.sqlite3-wal /data/relay.sqlite3-shm && cp /backup/relay-backup-YYYY-MM-DD.sqlite3 /data/relay.sqlite3 && chown 65534 /data/relay.sqlite3'
docker compose -f docker-compose.yml -f docker-compose.dev.yml -f docker-compose.dev-server.yml up -d alert-relay
```

볼륨 이름은 compose 프로젝트 이름(배포 폴더 이름)에 따라 달라지므로 `docker volume ls | grep alert_relay_data`로 확인한다.

DEV 배포 중에는 GitHub Actions가 다음 두 단계의 알림을 보낸다(LLD-0112).

- `🟠 [DEV] 서버 배포로 인한 앱 중단`: 이미지와 의존 서비스 준비 후, 실행 중이던 기존 앱 컨테이너를 중지하고 중지 상태가 확인됐을 때.
- `🟢 [DEV] 앱 재가동 완료`: 새 앱이 기동하고 Nginx를 통한 HTTPS `/actuator/health`가 성공했을 때.

새 버전 기동에 실패해 이전 버전이 정상 응답하면 `🟡 [DEV] 이전 버전 앱 재가동 완료`로 구분한다. 배포 자체는 실패로 남고 기존 실패 알림도 보낸다. 최초 배포·이미 중지된 앱에는 중단 알림을 보내지 않는다. 일반 DEV `배포 완료` 메시지는 생략한다. PROD 결과·DEV 인증서 갱신 실패는 유지한다.

SSH 출력의 단계 신호를 runner에서 중계하므로 기존 `DISCORD_DEPLOY_WEBHOOK_URL` secret을 서버에 전달하거나 저장하지 않는다. webhook 미설정·전송 실패는 배포 결과를 바꾸지 않는다. 실제 채널 수신은 다음 배포에서 확인해야 한다. 이 기능은 배포 과정의 알림이며, 평상시 장애를 주기적으로 감시하지 않는다.

로그인 뒤 **WIDYU Development / WIDYU Development Errors** 대시보드를 연다. Loki Explore에서는 다음 LogQL로 특정 오류를 찾는다.

```logql
{service="widyu-api-dev", environment="dev"} |= "ERROR"
```

응답의 `X-Trace-Id` 또는 JSON `traceId`를 복사해 로그 본문에서 검색한다. 같은 값이 Nginx 접속 로그에는 `rid=`로 남는다. 개발 Nginx 로그는 Loki에 없으므로 서버에서 본다.

개발 서버의 5xx 응답에는 프론트 진단용 `debug.exceptionType`, `debug.requestUri`가 포함된다. 예외 메시지와 스택 트레이스는 응답에 노출하지 않으므로 `traceId`로 Grafana 로그를 연다.

Oracle `/home/ubuntu/.env`에는 다음 값을 모두 지정한다. 값이 없으면 배포가 실패하므로 기본 비밀번호나 localhost 링크로 실행되지 않는다.

```dotenv
GRAFANA_ADMIN_PASSWORD=<strong-password>
DISCORD_WEBHOOK_URL=<discord-webhook-url>
GRAFANA_EXTERNAL_URL=https://dev.widyu.store/grafana
# 선택: 없으면 AI 분석 없이 알림만 보낸다
ANTHROPIC_API_KEY=<anthropic-api-key>
```

`GRAFANA_EXTERNAL_URL`은 끝 슬래시 없이 Grafana 공개 주소를 지정한다. Discord 알림 링크는 이 주소와 traceId를 사용해 해당 로그가 필터링된 대시보드를 연다. 에러 알림 webhook URL은 Git과 GitHub Actions Secret에 저장하지 않는다. 배포 알림은 GitHub Actions가 보내야 하므로 **에러 알림과 다른 별도 webhook**을 만들어 GitHub secret `DISCORD_DEPLOY_WEBHOOK_URL`에 둔다(같은 채널에 webhook을 하나 더 만들면 된다). 이 secret이 없으면 배포 알림만 건너뛴다. Grafana는 개인 계정을 만들어 사용하고 계정을 공유하지 않는다. 팀 이탈 시 즉시 계정을 삭제하며, 관리자 비밀번호, Discord webhook, Anthropic API 키는 분기마다 또는 유출이 의심되면 즉시 교체한다. Loki 로그 보존 기간은 7일이다.
