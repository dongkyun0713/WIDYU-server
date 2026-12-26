# LLD-0238: 요청 하나를 Nginx 로그, 앱 로그, 응답에서 같은 ID로 찾기

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1322) |
| Issue | #1322 |
| 관련 ADR | [ADR-0024](../adr/ADR-0024-development-observability-stack.md)(관측 스택) |
| 작성자 | Claude |
| 작성일 | 2026-12-27 |

## 1. 목적 / 배경

「이 요청이 왜 실패했나」를 찾을 때 Nginx 접속 로그와 앱 로그를 시각으로 맞춰야 했다. 앱은 요청마다 `traceId`를 만들지만 Nginx는 그 값을 모른다. ID 하나와 LogQL 한 줄로 두 로그를 함께 찾게 한다.

## 2. 변경 전 상태

원본 develop `16d1f592` 기준이다. 운영과 개발이 다르면 따로 적었다.

| 구간 | 변경 전 | 이번 처리 |
| --- | --- | --- |
| Nginx가 ID를 만듦 | 없음 | `$request_id`(16진수 32자) |
| Nginx가 앱에 넘김 | 없음. 이용자가 보낸 `X-Trace-Id`가 그대로 통과 | 이용자 값을 버리고 `$request_id`로 덮어씀 |
| 앱이 받은 ID를 씀 | 이어짐. 형식이 맞으면 쓰고 아니면 UUID를 만듦 | 그대로 |
| 응답 헤더 | `X-Trace-Id`를 줌. 단, Spring Security가 거절한 응답에는 없음 | 필터를 Security 앞으로 옮김 |
| Nginx 접속 로그 | 없음 | 줄 끝에 `rid=` |
| 운영 Loki의 Nginx 로그 | 없음(LLD-0234에서 제외) | 이용자 IP와 경로를 뺀 줄만 넣음(4절) |
| `@Async` 작업 | 끊김. `traceId=none` | 맡긴 요청의 ID를 씀 |
| WebSocket 메시지 | 끊김. 작업 실행기는 MDC를 복사하지만 수신 스레드에 값이 없음 | 연결의 핸드셰이크 요청 ID를 씀 |

### Out of scope
- 예약 작업(`@Scheduled`)과 FCM 발송 대기열. 여러 요청의 일을 모아 처리하므로 `traceId=none`이 맞다.
- 판정 서버(`widyu-ai`, `widyu-stage0`)로 보내는 호출에 ID를 싣는 것
- 개발 서버의 Nginx 로그를 Loki에 넣는 것. 개발 형식에는 쿼리 문자열이 있다.

## 3. ID를 정하는 규칙

1. Nginx가 `proxy_set_header X-Trace-Id $request_id`로 덮어쓴다. `location`에 `proxy_set_header`가 하나라도 있으면 `server`의 값이 사라지므로 `/ws/`처럼 따로 선언한 곳마다 넣는다. `scripts/docker/test_prod_config.py`가 빠진 곳을 찾는다.
2. `TraceIdFilter`는 영문자나 숫자로 시작하고 영문, 숫자, `.`, `_`, `-`만 쓴 64자 이하만 받는다. 줄바꿈과 공백은 거절되므로 로그 줄을 위조할 수 없다. 값이 없거나 틀리면 UUID를 만든다.
3. 앱은 보낸 쪽 주소를 확인하지 않는다. 운영의 8080은 서버 안쪽 주소에만 열려 있고 개발은 열려 있지 않아, 바깥 요청은 반드시 Nginx를 거친다.
4. 응답 헤더는 앱만 붙인다. Nginx가 직접 만든 오류(413, 앱이 죽었을 때의 502 등)에는 헤더가 없다. 이때는 시각과 상태로 Nginx 줄을 찾는다.

**필터 순서**: `@Order(HIGHEST_PRECEDENCE)`다. 전에는 Security(-100) 뒤에 돌아, 만료된 토큰으로 받은 401에 ID가 없었다.

**WebSocket**: STOMP 메시지는 HTTP 요청이 아니라 필터를 거치지 않는다. 핸드셰이크 때 세션 속성에 ID를 넣고, 메시지를 받을 때마다 MDC에 넣는다. 한 연결의 메시지는 모두 같은 ID를 가지므로 메시지 하나는 시각이나 `seq`로 더 좁혀야 한다. Nginx 줄은 연결이 끝날 때 한 번 찍힌다.

**개발 알림에 미치는 영향**: alert-relay는 같은 `traceId`의 요청이 5xx로 이미 알려졌으면 다른 ERROR 줄을 빼고 보낸다. `@Async` 작업의 ERROR도 이제 이 규칙을 따른다.

## 4. 운영 Loki에 넣는 Nginx 줄

LLD-0234는 이용자 IP와 회원 번호가 든 경로 때문에 Nginx 로그를 모으지 않기로 했다. 그 이유를 지키려고 promtail이 둘을 뺀 뒤 보낸다.

```text
원본(docker logs)  203.0.113.7 "GET /api/v1/members/123 HTTP/2.0" 401 79 rt=0.025 urt=0.025 rid=403a...
Loki               [NGINX] GET 401 79 rt=0.025 urt=0.025 rid=403a...
```

- 접속 로그 형식과 맞지 않는 줄은 버린다. Nginx 오류 로그에는 IP와 토큰이 든 쿼리 문자열이 함께 있어서다. `nginx/prod/nginx.conf`의 `safe` 형식을 바꾸고 promtail을 고치지 않으면 Nginx 줄이 Loki에서 사라질 뿐, 원본이 새어 나가지는 않는다.
- promtail은 컨테이너 이름을 로그의 `tag`로 안다. Nginx에는 이 옵션이 없어 추가했다.
- ID는 레이블로 만들지 않는다. 값마다 스트림이 생겨 Loki 색인이 감당하지 못한다. 본문 검색으로 찾는다.

| 대안 | 기각 이유 |
| --- | --- |
| Nginx 줄을 그대로 수집 | IP와 회원별 접속 이력이 30일 쌓인다 |
| 수집하지 않고 `docker logs`만 사용 | 서버에 접속해야 하고 LogQL 한 줄로 찾을 수 없다 |
| 경로의 숫자만 가림 | 결제 키처럼 숫자가 아닌 식별자가 든 경로가 있다 |

## 5. 조회

```logql
{service=~"widyu-(api|nginx)-prod"} |= "<ID>"
```

- ID는 응답 헤더 `X-Trace-Id`나 오류 JSON의 `traceId`다.
- Nginx 줄만 있고 앱 줄이 없을 수 있다. 앱은 성공한 요청과 토큰 오류 401을 로그로 남기지 않는다. `urt=-`면 앱까지 가지 않은 요청이다.
- 실패한 요청에서 거꾸로 찾을 때는 `{service="widyu-nginx-prod"} |~ "^\\[NGINX\\] [A-Z]+ 5"`로 ID를 얻는다.
- 경로와 IP가 필요하면 서버에서 `docker logs widyu-nginx-prod 2>&1 | grep <ID>`로 본다.
- 개발 서버의 앱 줄은 `{service="widyu-api-dev"} |= "<ID>"`로 찾는다. Nginx 줄은 서버의 Nginx 로그에서 `rid=<ID>`로 찾는다.

## 6. 인수조건 (Acceptance Criteria)

- [x] 1. 운영 Nginx 설정을 거친 요청의 접속 로그 `rid`, 앱 로그 `traceId`, 응답 헤더, 오류 JSON의 값이 같다.
- [x] 2. 이용자가 보낸 `X-Trace-Id`는 응답과 로그 어디에도 나오지 않는다.
- [x] 3. 값이 없거나, 형식이 틀리거나, 64자를 넘으면 앱이 UUID를 만든다.
- [x] 4. Spring Security가 거절한 401에도 `X-Trace-Id`가 있다.
- [x] 5. `@Async` 작업은 맡긴 요청의 ID로 실행하고 다음 작업에 남기지 않는다.
- [x] 6. WebSocket 메시지는 그 연결의 핸드셰이크 ID로 처리하고, 다른 연결과 섞이지 않는다.
- [x] 7. 5절의 LogQL 한 줄로 Nginx 줄과 앱 줄이 함께 나온다. Loki의 Nginx 줄에는 IP와 경로가 없고, 레이블에 ID가 없다.
- [x] 8. 운영과 개발 Nginx 설정이 `nginx -t`를 통과한다.
- [ ] 9. 실제 운영 서버와 개발 서버에서 1번과 7번을 확인한다. **미실행.**

1, 2, 7번은 로컬에서 운영 프로필의 앱, 운영 Nginx, promtail, Loki 설정을 함께 띄워 확인했다. 나머지는 자동 테스트다.

## 7. 영향 범위 / 마이그레이션

- 응답 헤더 이름은 그대로고 값의 모양이 UUID에서 16진수 32자로 바뀐다. 앱 저장소(위듀, 위듀케어, 센터) 코드는 이 헤더와 `traceId`를 읽거나 보내지 않는다(2026-12-27 확인).
- LLD-0027은 요청 헤더의 ID를 받는다고 했다. Nginx를 거치면 이용자 값은 이제 버려진다. 앱 쪽에서 추적하려면 응답 헤더를 읽어야 한다.
- DB 변경은 없다.

## 8. 미결정 사항 (Open Questions)

- [ ] 1. 판정 서버 호출에도 ID를 실을지. 판정 서버가 로그에 남기도록 함께 바꿔야 한다.
