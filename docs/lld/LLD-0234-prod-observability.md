# LLD-0234: 운영 서버의 로그 수집, 장애 알림, 인증서 갱신, 이미지 정리

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1315) |
| Issue | #1315 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포), [ADR-0024](../adr/ADR-0024-development-observability-stack.md)(관측 스택) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영에서는 장애가 나도 알 방법이 없다. promtail이 읽는 `/var/log/widyu/*.log`에 앱이 쓰지 않아 API 로그가 Loki에 들어가지 않고, 알림 규칙은 개발 서버에만 연결돼 있다. 인증서 갱신은 문서의 명령뿐이다. 배포할 때마다 이미지와 릴리스 폴더가 쌓이는데, 개발 서버는 2026-11-06에 이미지 111개(26GB)로 디스크가 가득 차 MySQL 쓰기가 멈췄다(#976).

이미 쓰는 Prometheus, Grafana, Loki, promtail, node-exporter로 이 네 가지를 채운다. 병합되지 않은 #607의 운영 규칙 4개는 조회식과 「Grafana가 Discord로 직접 보낸다」는 구성을 이어받았다.

## 2. 범위

### In scope
- `docker-compose.prod.yml`, `monitoring/`의 운영 전용 파일, `scripts/docker/prod-cleanup.sh`, `scripts/ssl/prod-cert.sh`
- `prod-up.sh`의 정리 호출, `validate-prod.py`의 Discord 주소 확인, 배포 문서의 인증서 절과 모니터링 절

### Out of scope
- Java 변경, 개발 서버 구성
- Nginx 헤더, Docker 네트워크 대역(#1316)
- 개발 서버의 alert-relay와 AI 분석
- 서버 전체가 멈춘 것을 아는 외부 감시, RDS 지표, CPU 크레딧의 정확한 값(9절)

## 3. 개발 서버와 운영의 대조

2026-12-26 원본 develop `df5ea4c6` 기준이다.

| 항목 | 개발 서버 | 운영(변경 전) | 판정 | 이번 처리 |
| --- | --- | --- | --- | --- |
| API 로그 → Loki | promtail이 Docker 소켓으로 컨테이너 로그를 읽음 | 소켓을 뺀 뒤 앱이 쓰지 않는 파일 경로만 읽음 | 없음 | 컨테이너 로그 파일을 읽는다(4절) |
| 판정 서버 로그 → Loki | 위와 같음 | 없음 | 없음 | 같이 모은다 |
| Loki 보존 | 7일 | 30일 | 다름 | 30일 유지, 수집 속도 상한 추가 |
| Prometheus 수집 | API와 node-exporter 5초 | 같은 파일 | 있음 | 15초, loki와 promtail 추가 |
| Prometheus 보존 | 기본값 15일, 크기 상한 없음 | 같음 | 있음 | 30일, 2GB 중 먼저 닿는 쪽 |
| 알림 규칙 | 10개 | 없음 | 없음 | 운영 규칙 20개(5절) |
| 알림 수신 | Grafana → alert-relay → Discord | 없음 | 없음 | Grafana → Discord. `DISCORD_WEBHOOK_URL` 필수 |
| Grafana 대시보드 | 개발 로그용 1개 | 같은 파일(개발 로그만 조회해 빈 화면) | 다름 | 올리지 않음. Explore와 알림 화면을 쓴다 |
| 컨테이너 로그 회전 | API, Redis, Nginx만 | API(50MB×5), Redis, Nginx만 | 일부 | 나머지 전부 10MB×3 |
| 재시작 정책 | `unless-stopped` | API, Redis, Nginx `always`, 나머지 `unless-stopped` | 있음 | 그대로 |
| healthcheck | API는 이미지 기본, Redis, 판정 서버 | API(90초 유예), Redis, 판정 서버 | 있음 | 그대로. 관측 스택은 배포 스크립트가 준비 상태를 확인한다 |
| 관측 이미지 버전 | `latest` | `latest` | 다름 | 규칙과 함께 검증한 버전으로 고정 |
| 인증서 갱신 | GitHub Actions가 매일 SSH로 실행, 실패하면 Discord | 문서의 명령만 | 없음 | systemd 타이머와 지표 알림(6절) |
| 오래된 이미지 정리 | 배포 끝에 직전 3개만 남김 | 없음 | 없음 | 배포 끝에 직전 성공 1개만 남김(7절) |
| 릴리스 폴더 정리 | 폴더 하나를 덮어써 쌓이지 않음 | 배포마다 쌓임 | 없음 | 이미지와 같은 기준으로 정리 |
| Nginx 헤더, gzip, HTTP/2 | 있음 | 없음 | 없음 | #1316 |
| 업로드 크기, WebSocket 시간, actuator와 Swagger | 100MB, 1시간, actuator는 health만, Swagger 공개 | 100MB, 1시간, 둘 다 비공개 | 있음 | #1316에서 확인 |

## 4. 로그 수집

promtail이 `/var/lib/docker/containers/*/*-json.log`를 읽기 전용으로 읽는다. 파일 이름에는 컨테이너 ID만 있어, `json-file` 드라이버의 `tag: "{{.Name}}"`이 줄마다 남기는 컨테이너 이름(`attrs.tag`)으로 구분한다.

| 대안 | 기각 이유 |
| --- | --- |
| 개발처럼 Docker 소켓 연결 | 소켓을 읽는 권한은 호스트 전체 권한과 같다. 운영은 이미 일부러 뺐다 |
| 앱이 파일로 로그를 쓰게 함 | `/app/logs` 볼륨은 root 소유라 앱 사용자(`spring`)가 쓰지 못한다(이미지로 확인). 판정 서버 로그는 여전히 못 모은다 |

- **모으는 것**: `widyu-api-prod`, `widyu-ai`, `widyu-stage0`. Nginx 접속 로그에는 이용자 IP와 회원 번호가 든 경로가 있어 모으지 않는다. 서버의 `docker logs`(20MB×5)로만 본다. 이후 [LLD-0238](LLD-0238-request-id-tracing.md)에서 IP와 경로를 뺀 접속 줄만 `widyu-nginx-prod`로 모은다.
- **개인정보**: API 로그의 전화번호와 이메일은 가려져 있고(`PiiMaskingUtil`) 회원 번호는 그대로 남는다. Loki와 Grafana는 서버 안쪽 주소에만 열려 있다.
- **보존**: 30일. 이미 문서에 있던 값이다. 위급 알림이 왜 안 갔는지 되짚는 기간으로 본다.
- **디스크**: Loki에는 용량 상한 기능이 없다. 대신 수집 속도를 1MB/s로 묶고(기본값 4MB/s) 디스크 80% 알림을 둔다. 상한을 넘은 로그는 promtail이 다시 보내다가 버리며, 원본은 컨테이너 로그에 남는다. 나머지는 크기가 정해져 있다: 컨테이너 로그 합계 최대 약 620MB, Prometheus 2GB.
- **메모리**: 로컬(Docker Desktop arm64, 2026-12-26)에서 상한을 준 채 API에 초당 36건을 10분 보내며 30초마다 잰 최댓값은 Grafana 334MiB, Loki 107MiB, Prometheus 81MiB, promtail 40MiB, node-exporter 17MiB다. 합계 약 580MiB이고 OOM은 없었다. 운영 서버와 하루 이상의 누적 자료로는 재지 않았다.
- **읽은 위치**: `promtail_data` 볼륨에 둔다. 컨테이너 안에 두면 배포마다 남은 로그를 처음부터 다시 보낸다.

## 5. 알림

Grafana가 1분마다 규칙을 평가해 Discord로 보낸다. 규칙은 `monitoring/grafana/alerting-prod/rules.yml`에 있다.

**긴급**: 울리는 중에 대상이 늘면 1분 안에 다시 알리고, 풀리지 않으면 1시간마다 되풀이한다.

| 알림 | 조건 | 근거 |
| --- | --- | --- |
| API 응답 없음 | 지표 수집 실패 3분, 또는 Prometheus 중단 | 개발은 5분. 배포 중 중단은 최대 약 2분(LLD-0213)이라 3분으로 줄였다 |
| 서버 오류 응답 증가 | 5분에 5xx 5건 이상이고 전체의 1% 이상 | 부하 측정의 통과 기준이 5xx 0건. 한 건씩은 로그로 보고 되풀이될 때 알린다 |
| 위급 푸시 발송 실패 | `[FCM_FAILED]` 중 `Emergency=true` 1건 | 보호자에게 위급이 닿지 않았다는 뜻이다. 어르신별로 따로 울린다 |
| 위급 사건 열기 실패 | 심박, 넘어짐의 사건 열기 실패 로그 1건 | 위급 판정 뒤 알림이 시작되지 못한 경우다. 어르신별 |
| DB 장애 중 위급 알림 유실 | 예비 경로(LLD-0086)의 버림이나 건너뜀 1건. 중복 억제(`throttled`)는 제외 | DB가 없을 때의 마지막 경로다 |
| 심박 판정 서버 호출 실패 | 2분 창의 실패가 5분 지속 | 개발 규칙과 같다(LLD-0222) |
| 실시간 자료 거절 | 5분에 1건 | 대기열이 넘치면 심박과 센서가 저장되지 않는다(LLD-0091) |
| DB 커넥션 부족 | 3초 대기 초과 1건, 또는 대기가 1분 지속 | 초과한 요청은 실패한다(LLD-0106) |
| 메모리 부족으로 프로세스 종료 | 커널의 OOM 종료 1건 | 4GB 서버. 부하 검증 기준이 OOM 0건 |
| 디스크 부족 | 사용률 80% 초과 5분, 또는 디스크 지표 없음 | 50GB에서 약 10GB가 남는 시점 |

**주의**: 풀리지 않으면 4시간마다 되풀이한다.

| 알림 | 조건 | 근거 |
| --- | --- | --- |
| 응답 지연 | 0.5초 넘는 응답이 5% 초과로 10분. 5분 요청 100건 미만이면 판단하지 않음 | 통과 기준 p95 500ms와 같은 뜻이다. 개발은 평균 1초를 쓴다 |
| 예약 작업이나 실시간 처리 오류 | `[SCHEDULER]`, `[WS_EXCEPTION]` 1건 | HTTP 응답에 나타나지 않는 오류다 |
| 일반 푸시 발송 실패 증가 | 같은 이유로 10분에 10건 | 앱을 지운 사람의 실패는 평소에도 난다. 몰리면 키나 프로젝트 문제다 |
| API 힙 부족 | GC 뒤에도 85% 초과 5분 | GC 전 사용률은 정상에서도 오르내린다 |
| 서버 메모리 부족 | 여유 500MB 미만 15분 | 구축 계획의 사양 올리는 기준 |
| 서버 CPU 과부하 | 평균 80% 초과 10분 | 부하 측정 통과 기준 |
| CPU 추가 요금 가능성 | 24시간 평균 20% 초과 1시간 | t4g.medium의 vCPU당 기본 제공량. 크레딧의 정확한 값은 CloudWatch에만 있다 |
| 인증서 만료 임박 | 14일 미만, 또는 만료일 지표 없음 1시간 | 90일 인증서는 30일 전부터 갱신하므로 16일 동안 실패한 상태다 |
| 인증서 갱신 실패 | 마지막 성공이 49시간 전 | 하루 한 번이라 두 번 연속 실패다 |
| 관측 수집 중단 | loki, promtail, node-exporter 응답 없음 10분 | 이것이 멈추면 다른 알림이 오지 않는다 |

- **넣지 않은 개발 규칙**: 요청 끊김과 4xx 급증은 평소 요청 수를 알아야 임계값을 정할 수 있다. 분류되지 않은 ERROR 한 건마다 알리는 규칙은 AI 분석이 붙는 개발용이다.
- **관측 스택이 죽은 경우**: Prometheus가 멈추면 「API 응답 없음」과 「관측 수집 중단」만 울린다. 나머지 규칙은 이전 상태를 유지해(`KeepLast`) 한꺼번에 울리지 않는다.
- **응답 시간 지표**: `MANAGEMENT_METRICS_DISTRIBUTION_SLO_HTTP_SERVER_REQUESTS=500ms`로 0.5초 안에 끝난 요청 수만 추가로 낸다. 전체 히스토그램보다 시계열이 적다.
- **Discord 주소는 필수다.** Grafana는 주소가 비면 기동하지 못한다. 주소가 틀리면 알림이 조용히 사라진다. 그래서 배포 사전 검사가 컨테이너를 바꾸기 전에 빈 값과 틀린 형식을 막는다. 알림 없이 운영을 여는 것은 허용하지 않는다.
- Discord로는 회원 번호까지만 보낸다. 이름, 전화번호, 로그 원문은 보내지 않는다.

## 6. 인증서

`scripts/ssl/prod-cert.sh` 하나가 첫 발급, 타이머 설치, 갱신을 한다. 첫 배포 전에는 서버에 릴리스 폴더가 없으므로 파일 하나로 끝나게 했고, 인증서가 이미 있으면 `install`만 실행한다. standalone으로 발급한 인증서도 갱신할 때 webroot 방식으로 바뀐다. 설치하면 `/usr/local/sbin/widyu-prod-cert`로 복사한다.

갱신은 매일 04:20~04:50(한국 시간)에 돈다.

1. `certbot renew --webroot`. 만료가 가까울 때만 실제로 갱신한다.
2. Nginx가 443으로 내보내는 인증서와 파일을 비교해 다를 때만 다시 읽힌다. 다시 읽을 때마다 WebSocket을 쥔 옛 작업 프로세스가 남기 때문에 매일 하지 않는다. 다시 읽힌 뒤에도 옛 인증서가 나가면 실패로 끝내고 다음 날 다시 한다.
3. 443에 접속해 인증서를 검증하고 만료일과 성공 시각을 `/var/lib/widyu-metrics/widyu_tls.prom`에 쓴다. node-exporter가 이 파일을 읽는다.

어느 단계든 실패하면 파일을 바꾸지 않는다. 성공 시각이 멈춰 49시간 뒤 알림이 온다. 타이머를 설치하지 않으면 지표가 없어 「인증서 만료 임박」이 온다.

## 7. 이미지와 릴리스 정리

`prod-up.sh`가 모든 확인을 통과한 뒤 `prod-cleanup.sh`를 부른다.

1. 릴리스 이름을 `releases/.successful`에 적는다. 실패한 배포는 적히지 않는다.
2. 최근 기록에서 커밋이 서로 다른 둘을 남긴다. 그래서 A 성공, B 실패, C 성공이면 되돌아갈 수 있는 A가 남는다. 이미지 생성 시각으로 고르면 실패한 B가 남는다.
3. 나머지 릴리스 폴더를 지운다. 컨테이너가 설정 파일을 마운트하고 있는 폴더와 한 시간 안에 만들어진 폴더는 남긴다.
4. API 저장소에서 커밋 SHA 태그가 붙은 나머지 이미지를 강제 옵션 없이 지운다. 컨테이너가 쓰는 이미지는 Docker가 거절한다.

판정 서버 이미지(`widuai/widu-ai`)는 비공개 저장소라 서버에 `docker load`로 올려 뒀고, 지우면 다시 받지 못한다. 그래서 API 저장소 밖의 이미지는 조회하지도 않고 `docker image prune`도 쓰지 않는다. 옛 판정 서버 이미지는 사람이 지운다.

직전 성공 기록이 없거나 컨테이너 상태를 읽지 못하면 아무것도 지우지 않는다. 볼륨 명령은 쓰지 않는다. 정리에 실패해도 배포는 성공이다.

## 8. 인수조건 (Acceptance Criteria)

- [x] 1. 운영 Compose로 띄운 API의 로그가 Loki에서 `{service="widyu-api-prod"}`로 조회된다. Docker 소켓은 연결하지 않는다.
- [x] 2. 규칙 20개가 오류 없이 평가된다.
- [x] 3. 조건을 만들면 수신처까지 알림이 간다. API 중단, 5xx, 위급 푸시 실패, 사건 열기 실패, 예비 경로 유실, DB 커넥션 부족, 예약 작업 오류, 일반 푸시 실패, 인증서 갱신 실패, 디스크 지표 없음을 로컬 수신기로 확인했다.
- [x] 4. `DISCORD_WEBHOOK_URL`이 비거나 형식이 틀리면 컨테이너를 바꾸기 전에 실패하고 값은 출력하지 않는다.
- [x] 5. 첫 발급(standalone) 뒤 webroot 갱신, Nginx 다시 읽기, 지표 기록이 된다. 갱신에 실패하면 지표가 그대로다. 로컬 ACME 서버(Pebble)로 확인했다.
- [x] 6. 타이머 유닛이 Amazon Linux 2023의 `systemd-analyze verify`를 통과한다.
- [x] 7. 정리가 지금 것, 직전 성공, 마운트 중인 폴더, 판정 서버 이미지를 남기고 볼륨 명령과 prune을 쓰지 않는다.
- [x] 8. 모든 운영 컨테이너에 로그 크기 상한이 있다.
- [x] 9. #1316과 합친 구성으로 `prod-up.sh`를 로컬에서 두 번 실행해 첫 배포와 재배포가 성공한다. 이미지 내려받기와 `flock`은 대역이고 DB는 로컬 MySQL 8.0이다.
- [ ] 10. 실제 운영 서버에서 디스크 지표(`mountpoint="/"`), Discord 수신, 타이머 실행을 확인한다. **미실행.** 로컬 Docker Desktop에는 `/` 디스크 지표가 없다.

## 9. 미결정 사항 (Open Questions)

- [x] 1. 서버 전체가 멈추면 같은 서버의 Grafana도 멈춰 알림이 오지 않는다. GitHub Actions 예약 실행으로 서버 밖에서 확인한다([LLD-0237](LLD-0237-external-uptime-check.md)).
- [ ] 2. 로그 보존 30일이 맞는가. 실제 하루 용량은 운영에서 재야 한다.
- [ ] 3. RDS의 저장 공간, CPU, 연결 수는 CloudWatch 알림으로 따로 걸어야 한다.
- [ ] 4. promtail 공식 이미지의 `latest`는 2026-03-25에 만든 3.6.8이고 그 뒤 새 판이 없다. 다른 수집기로 옮길 시점을 정해야 한다. 개발 서버도 같다.
- [ ] 5. 힙 덤프 옵션(`HeapDumpPath=/app/logs`)은 볼륨이 root 소유라 실제로 파일을 쓰지 못한다. 쓰게 하면 디스크와 개인정보 보관 문제가 생기므로 이번에 바꾸지 않았다.

## 10. 참고

- [Docker json-file 로그 드라이버](https://docs.docker.com/engine/logging/drivers/json-file/), [Grafana 알림 파일 설정](https://grafana.com/docs/grafana/latest/alerting/set-up/provision-alerting-resources/file-provisioning/)
- [LLD-0084](LLD-0084-discord-alert-ai-analysis.md), [LLD-0213](LLD-0213-dev-anomaly-alerts.md), [LLD-0222](LLD-0222-heart-ai-failure-alert.md)(개발 서버 알림), [LLD-0227](LLD-0227-prod-env-from-bitwarden.md)(배포 사전 검사)
