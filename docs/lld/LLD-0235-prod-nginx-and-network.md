# LLD-0235: 운영 Nginx의 보안 헤더와 압축, 고정된 Docker 네트워크 대역

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1316) |
| Issue | #1316 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영 Nginx 템플릿에는 개발 서버에 있는 보안 헤더, gzip, HTTP/2가 없다. 또 API가 이용자 IP를 구분하려면 Nginx가 속한 Docker 네트워크 대역을 알아야 하는데, 대역이 서버마다 달라 첫 배포 전에 값을 넣을 수 없다.

## 2. 범위

### In scope
- `nginx/prod/`, `docker-compose.prod.yml`의 네트워크와 `AUTH_PROXY_TRUSTEDCIDRS`, 배포 문서

### Out of scope
- 개발 서버 Nginx, Java 변경
- 로그 수집, 알림, 인증서 갱신(#1315)

## 3. 개발 서버와의 대조

| 항목 | 개발 서버 | 운영(변경 전) | 이번 처리 |
| --- | --- | --- | --- |
| HTTP/2 | 있음 | 없음 | 넣음. WebSocket은 지금처럼 HTTP/1.1로 연결된다 |
| gzip | 있음 | 없음 | 같은 조건(1,000바이트 이상, JSON, JS, CSS)으로 넣고 SVG 추가 |
| HSTS | 1년, 하위 도메인 포함 | Nginx 없음. API 응답에는 Spring Security 기본값(1년, 하위 도메인 포함)이 나감 | 하루, 하위 도메인 제외(4절) |
| X-Frame-Options, X-Content-Type-Options, Referrer-Policy | 있음. API 응답에는 Spring 값과 두 번 나감 | API 응답에만 있음 | 넣고 Spring 값은 숨겨 한 번만 나감 |
| X-XSS-Protection | `1; mode=block` | API 응답에 `0` | 넣지 않음. 브라우저가 지원을 없앴다 |
| TLS 암호와 세션 | 지정 | 기본값 | 개발 목록에서 DHE를 뺀 값. DHE 매개변수 파일이 없어 쓰이지 않는다 |
| OCSP stapling | 있음 | 없음 | 넣지 않음. 발급한 인증서에 OCSP 주소가 없으면 동작하지 않는다 |
| 업로드 크기 | 100MB | 100MB | 같음 |
| WebSocket 시간 | 읽기, 쓰기 1시간 | 읽기 1시간, 쓰기 60초 | 쓰기도 1시간 |
| actuator | health만 공개 | health만 공개 | 같음. health의 접속 로그만 끔 |
| Swagger | 공개 | 비공개(앱에서도 꺼짐) | 같음 |
| Grafana 경로 | `/grafana/` 공개 | 없음(SSM 포트 포워딩) | 같음 |
| Nginx 버전 노출 | 있음 | 있음 | 숨김 |
| 접속 로그의 응답 시간 | 있음 | 없음 | 요청 시간과 API 응답 시간 추가 |

## 4. HSTS

HSTS를 받은 브라우저는 그 기간 동안 HTTP로 접속하지 않고, 인증서 오류 화면을 넘기지 못한다. 인증서가 깨지면 서버가 `max-age=0`을 보낼 방법도 없다.

- **기간은 하루로 시작한다.** 자동 갱신이 아직 실제로 돈 적이 없다. 첫 자동 갱신이 성공한 뒤 1년으로 올린다. 앱(위듀, 위듀케어)은 HTTPS 주소만 쓰므로 영향을 받는 것은 브라우저로 여는 관리자 화면이다.
- **`includeSubDomains`는 넣지 않는다.** 운영 주소가 최상위 도메인(`widyu.store`)이라 개발 서버(`dev.widyu.store`)와 다른 하위 도메인까지 HTTPS를 강제한다.
- **`preload`는 넣지 않는다.** 브라우저에 내장되는 목록이라 빼는 데 몇 달이 걸린다.
- **Spring Security의 HSTS는 Nginx에서 숨긴다.** 운영 프로필은 `X-Forwarded-Proto: https`를 읽어 1년과 하위 도메인 포함을 붙인다. 브라우저는 먼저 나온 HSTS 하나만 따르므로 두 개를 내보내면 위 결정이 무효가 된다. Java를 바꾸지 않으려고 `proxy_hide_header`를 쓴다.

## 5. 신뢰하는 프록시 대역

`AUTH_PROXY_TRUSTEDCIDRS`는 이용자 IP를 정할 때만 쓴다(`ClientIpResolver`). 접속한 쪽 주소가 이 대역이면 `X-Forwarded-For`를 오른쪽부터 읽어 대역 밖의 첫 주소를 이용자 IP로 본다. 대역이 아니면 헤더를 무시하고 접속한 쪽 주소를 쓴다. 운영 Nginx는 이용자가 보낸 `X-Forwarded-For`를 버리고 실제 접속 주소로 다시 쓰므로 위조할 수 없다.

값이 비거나 틀리면 모든 요청이 Nginx 주소 하나로 보인다. 그때 생기는 일은 다음과 같다.

| 쓰는 곳 | 한도 | 결과 |
| --- | --- | --- |
| 문자 인증 | IP당 1시간 30건 | 서비스 전체가 1시간 30건을 넘기면 모두 429 |
| 보호자, 어르신, 관리자 로그인 | IP당 15분에 실패 100건 | 서비스 전체의 실패가 100건이면 모두 429. 한 사람이 일부러 막을 수 있다 |
| 가족 코드 입력 | 로그인과 같은 한도 | 위와 같음 |
| 관리자 접속 기록 | 없음 | 모든 기록의 IP가 Nginx 주소로 남는다 |

지금은 빈 값이면 배포 사전 검사가 막지만, 틀린 값은 막지 못한다.

**결정**: `docker-compose.prod.yml`에서 네트워크 대역을 `10.203.0.0/24`로 고정하고, 같은 YAML 앵커로 `AUTH_PROXY_TRUSTEDCIDRS`를 넣는다. 환경 파일의 값은 쓰지 않는다. 두 값이 어긋날 수 없고, 서버를 띄워 확인하는 단계가 없어진다.

| 대안 | 기각 이유 |
| --- | --- |
| 서버를 띄운 뒤 대역을 확인해 Bitwarden에 넣기 | 값이 비면 첫 배포가 막혀 순환한다. 네트워크를 다시 만들면 값이 달라진다 |
| Nginx에 고정 IP를 주고 그 하나만 신뢰 | 배포가 `docker compose run nginx nginx -t`로 사전 확인을 하는데, 실행 중인 Nginx와 IP가 겹쳐 두 번째 배포부터 실패한다 |
| 172.16.0.0/12처럼 넓게 신뢰 | 대역이 맞는지 확인할 필요는 없지만 AWS 기본 VPC(172.31.0.0/16)의 다른 서버까지 신뢰한다 |

`10.203.0.0/24`는 Docker가 자동으로 고르는 대역과 AWS 기본 VPC를 피한 값이다. 이 네트워크에는 우리 컨테이너만 있고 API의 8080은 호스트 안쪽 주소에만 열려 있다.

## 6. 인수조건 (Acceptance Criteria)

- [x] 1. 임시 인증서로 운영 템플릿의 `nginx -t`가 경고 없이 통과한다.
- [x] 2. HTTP/2로 응답하고, 1,000바이트가 넘는 관리자 화면 JS가 gzip으로 나간다. API JSON은 같은 목록에 있지만 따로 재지 않았다.
- [x] 3. 관리자 화면과 API 응답에 HSTS, X-Frame-Options, X-Content-Type-Options가 한 번씩만 나가고 HSTS에 `includeSubDomains`가 없다.
- [x] 4. `/actuator/prometheus`는 404, `/actuator/health`는 200이고 `/swagger-ui/`, `/v3/api-docs`는 API로 가지 않는다.
- [x] 5. 환경 파일에 신뢰 대역을 넣지 않아도 IP가 다른 두 이용자가 따로 집계되고, 이용자가 보낸 `X-Forwarded-For`는 무시된다.
- [x] 6. Nginx가 떠 있는 상태에서 배포의 사전 확인(`docker compose run nginx nginx -t`)이 통과한다.
- [x] 7. 토큰이 있는 WebSocket 연결이 Nginx를 거쳐 101로 열린다.
- [ ] 8. 실제 운영 서버에서 1번부터 7번까지와 RDS 접속을 확인한다. **미실행.**

#1315와 합친 구성으로 `prod-up.sh`를 로컬에서 두 번 실행해 첫 배포와 재배포가 모두 성공했다. 이미지 내려받기와 `flock`은 대역이고 DB는 로컬 MySQL 8.0이다.

## 7. 영향 범위 / 마이그레이션

운영은 아직 배포 전이라 기존 네트워크가 없다. 이미 떠 있는 서버에 적용하면 네트워크를 다시 만들어야 하므로 모든 컨테이너를 한 번 내려야 한다. 개발 서버는 바뀌지 않는다. Bitwarden에 `AUTH_PROXY_TRUSTEDCIDRS`가 있어도 해가 없고 지워도 된다.

## 8. 미결정 사항 (Open Questions)

- [ ] 1. HSTS를 1년으로 올릴 날짜와 하위 도메인 포함 여부. 하위 도메인이 모두 HTTPS인지 확인하고 첫 자동 갱신이 성공한 뒤 정한다.

## 9. 참고

- [LLD-0034](LLD-0034-auth-request-limits.md)(인증 제한과 이용자 IP 판정), [LLD-0147](LLD-0147-family-join-attempt-limit.md)
- [RFC 6797 HSTS](https://www.rfc-editor.org/rfc/rfc6797), [HSTS preload 제출 조건](https://hstspreload.org/)
