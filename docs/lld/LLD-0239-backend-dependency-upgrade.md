# LLD-0239: 알려진 취약점을 없애도록 백엔드 라이브러리를 올린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1335) |
| Issue | #1335 |
| 관련 LLD | [LLD-0236](LLD-0236-secret-and-dependency-scan.md)(검사 방법), [LLD-0076](LLD-0076-heart-emergency-transient-retry.md)(심박 저장 재시도), [LLD-0154](LLD-0154-flyway-baseline-schema.md)(Flyway), [LLD-0234](LLD-0234-prod-observability.md)(운영 알림) |
| 작성자 | Claude |
| 작성일 | 2026-12-27 |

## 1. 목적 / 배경

API 이미지에서 CRITICAL 17건, HIGH 76건이 나온다. Tomcat, Spring, Netty, BouncyCastle에 몰려 있고 대부분 Spring Boot 3.3.5와 함께 들어온 버전이다. Dependabot의 묶음 PR #1331은 컴파일이 실패하고, Spring Boot 3.5를 짝이 아닌 Spring Cloud 2023.0.x와 함께 올린다.

## 2. 범위

### In scope
- 백엔드 Gradle 의존성, API 이미지의 OS 패키지, 갱신으로 깨지는 코드

### Out of scope
- Spring Boot 4로 올리기(6절), 취약점과 무관한 버전 갱신, 응답이나 API 계약 변경

## 3. 버전

| 항목 | 전 | 후 | 정한 근거 |
| --- | --- | --- | --- |
| Spring Boot | 3.3.5 | 3.5.16 | 공개된 마지막 3.x |
| Spring Cloud | 2023.0.1 | 2025.0.3 | [공식 표](https://spring.io/projects/spring-cloud)에서 3.5.x의 짝은 2025.0.x |
| springdoc | 2.6.0 | 2.10.3 | [공식 표](https://springdoc.org/v2/faq.html)에서 3.5.x의 짝은 2.8.x~2.10.x |
| Tomcat | 10.1.31 | 10.1.63 | Boot가 고정한 10.1.55에 CRITICAL이 남는다(고친 판 10.1.62) |
| Netty | 4.1.114 | 4.1.142 | Boot가 고정한 4.1.135에 CRITICAL이 남는다(고친 판 4.1.137) |
| Jackson | 2.17.2(따로 지정) | 2.21.10 | Boot가 고정한 2.21.4에 HIGH가 남는다. 같은 2.21 안에서만 올리고, 따로 지정하던 BOM은 없애 Boot의 버전 속성으로 관리한다 |
| BouncyCastle | 1.77 | 1.87 | Spring Cloud가 끌어오는 1.80.2에 CRITICAL이 남는다(고친 판 1.85) |
| Flyway | 10.10.0 | 11.20.3 | Boot가 고정한 11.7.2는 MySQL 8.1까지만 시험해 8.4에서 기동할 때마다 경고한다 |
| jjwt | 0.11.5 | 0.13.0 | 0.11은 더 고쳐지지 않는다 |
| ffmpeg 래퍼 | 0.7.0 | 0.9.2 | 0.7.0이 취약한 commons-io와 guava를 끌어온다 |
| firebase-admin | 9.2.0 | 제거 | 코드가 쓰는 것은 Google 액세스 토큰 발급뿐이라 `google-auth-library-oauth2-http` 1.61.0으로 바꾼다. gRPC, Protobuf, Firestore가 이미지에서 빠진다 |
| Prometheus 레지스트리 | `micrometer-registry-prometheus-simpleclient` | `micrometer-registry-prometheus` | 4절 |
| Alpine 패키지 | 기본 이미지 그대로 | 이미지를 만들 때 `apk upgrade` | 기본 이미지가 보안 수정을 늦게 반영한다 |

올리지 않은 것:

| 항목 | 이유 |
| --- | --- |
| AWS SDK 2.21.29 | 검사에서 나온 취약점이 없다(함께 오는 Netty는 위에서 올린다). 2.30부터 업로드 체크섬 기본값이 바뀌어 원문 저장과 서명 주소를 따로 확인해야 한다 |
| 문자 발송 SDK(nurigo) 4.2.7 | 취약점이 없고 새 판도 하위 의존성이 같다 |
| Gradle 8.14.3 | 이미지에 들어가지 않는다 |

## 4. 동작이 달라지는 지점과 처리

| 바뀐 것 | 그대로 두면 | 처리 |
| --- | --- | --- |
| Hibernate 6.6: 생성 id가 있는데 행이 없는 엔티티를 저장하면 INSERT 대신 `OptimisticLockException` | 심박 위급 저장이 락 충돌 뒤 재시도할 때 실패해 위급 기록이 남지 않는다. 첫 시도가 판정 기록에 id를 채워 두기 때문이다 | 시도마다 id 없는 사본을 저장한다. 엔티티를 재시도에 다시 쓰는 곳은 이 한 곳이다 |
| Spring Boot 3.5: simpleclient용 Prometheus 자동 구성이 없다 | 기동은 되지만 `/actuator/prometheus`가 404다. 운영 배포 스크립트가 실패하고 지표 알림이 끊긴다 | 새 레지스트리로 바꾼다. 주소가 만들어지는지 테스트로 고정한다 |
| Spring Boot 3.4: HTTP 클라이언트 자동 선택에서 OkHttp가 빠졌다 | 소셜 로그인과 심박 AI 호출이 JDK HttpClient로 바뀐다. 본문을 받다 시간이 초과되면 `SocketTimeoutException`이 아니라 `IOException: closed`가 나와 AI 지표의 timeout이 error로 세어진다 | 지금처럼 OkHttp로 고정한다. 이 팩토리는 Spring Framework 7에서 없어진다 |
| Spring 6.2: STOMP가 웹 서버보다 늦게 멈춘다 | 배포할 때 WebSocket 연결이 1001(서버 종료)이 아니라 1006(비정상 끊김)으로 닫힌다 | STOMP 연결이 웹 서버보다 먼저 닫히도록 단계 값을 이전대로 되돌린다 |
| jjwt 0.12: `parserBuilder` 제거 | 컴파일 실패 | `parser`로 바꾼다. 서명 알고리즘은 지금처럼 비밀값 길이(32, 48, 64바이트 이상)로 정해진다 |
| ffmpeg 0.9: 입력 설정이 별도 빌더 | 컴파일 실패 | `setInput` 뒤에 `done`을 부른다. 실행되는 명령줄은 같다 |
| springdoc 2.8: 문서 기본 규격이 OpenAPI 3.1 | API 문서의 형식이 바뀐다 | 3.0으로 고정한다 |
| Micrometer의 진행 중 요청 지표 이름(`*_active_seconds_active_count` → `*_active_seconds_count`)과 Spring Security 필터 지표의 라벨 이름 | - | 알림 규칙과 대시보드가 쓰지 않아 그대로 둔다 |

영향이 없는 것을 확인한 항목: `ddl-auto`는 dev와 prod가 `validate`, local만 `update`다. enum은 모두 `@JdbcTypeCode(VARCHAR)`라 Hibernate의 enum 기본 매핑 변경을 받지 않는다. 새 DB에 만든 스키마(컬럼, 인덱스)와 마이그레이션 체크섬이 갱신 전과 같다. `heapdump` 기본 차단, 프로필 이름 제한, `taskExecutor` 빈 이름 변경은 쓰는 곳이 없다. 정상 종료(graceful)는 3.4부터 기본값이며 운영은 이미 켜져 있었다. 개발 서버와 로컬에는 새로 적용된다.

## 5. 결과

LLD-0236과 같은 방법(이미지를 만들어 Trivy 0.77.0으로 검사)으로 2026-12-27에 쟀다.

| | CRITICAL | HIGH |
| --- | --- | --- |
| 전 | 17 | 76 |
| 후 | 5 | 4 |

남은 9건은 Spring 6.2, Spring Boot 3.5, Spring Cloud 2025.0의 공개 수정판이 없거나(유료 지원에만 있다) jjwt가 아직 고치지 않은 것이다. 이 서버의 코드에서 닿는지 확인했다.

| 등급 | 번호 | 조건 | 이 서버 |
| --- | --- | --- | --- |
| CRITICAL 2 | CVE-2026-59414 (spring-boot-autoconfigure, actuator-autoconfigure) | Security 규칙에 `EndpointRequest`, `PathRequest`를 쓴다 | 쓰지 않는다 |
| CRITICAL | CVE-2026-47884 (spring-webmvc) | `XsltView`로 화면을 그린다 | 화면을 그리지 않는다(JSON만) |
| CRITICAL | CVE-2026-47890 (spring-webmvc) | 화면 조각을 SSE로 보낸다 | SSE를 쓰지 않는다 |
| CRITICAL | CVE-2026-59313 (spring-webmvc) | 함수형 라우터로 SSE를 보낸다 | 쓰지 않는다 |
| HIGH | CVE-2026-59282 (spring-beans) | 요청 값을 묶는 객체에 스스로 늘어나는 List 구현이 있다 | 요청 객체는 record이고 표준 List만 쓴다 |
| HIGH | CVE-2026-47889 (spring-web) | WebFlux를 Jetty 12로 띄운다 | MVC와 Tomcat이다 |
| HIGH | CVE-2026-59284 (spring-cloud-context) | 쓰기 가능한 `/actuator/env`를 연다 | 열지 않는다(404) |
| HIGH | CVE-2026-142242 (jjwt) | 압축된 JWE를 복호화한다 | 서명 토큰만 받는다. JWE는 복호화 전에 거절된다 |

**새 코드가 위 기능을 쓰면 이 판단은 깨진다.**

## 6. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| Spring Boot | 3.5.16 | 4.x: 남은 CRITICAL까지 없어지지만 Spring Framework 7, Security 7, Hibernate 7, Jackson 3을 한꺼번에 바꾼다. 응답 JSON과 스키마 검증이 함께 흔들릴 수 있어 따로 한다. 남은 CRITICAL은 닿지 않는 코드다 |
| 남은 취약점 | 검사 결과에 그대로 둔다 | `.trivyignore`로 숨기기: 새 코드가 그 기능을 쓰기 시작해도 드러나지 않는다 |
| Boot가 고정한 버전 | Tomcat, Netty, Jackson, Flyway만 덮어쓴다 | Boot 값 그대로: CRITICAL이 더 남는다 |

## 7. 인수조건 (Acceptance Criteria)

- [x] 1. 컴파일되고 전체 테스트가 통과한다.
- [x] 2. 공개 수정판을 적용할 수 있는 CRITICAL이 0건이다. 적용할 수 없는 것은 번호마다 조건과 이 서버에서 닿지 않는 근거를 적는다(5절). 처음 목표는 「CRITICAL 0건」이었고 **이루지 못했다(5건 남음)**. 이 작업의 지시가 호환되지 않거나 위험이 큰 갱신은 이유와 남은 취약점을 적고 남기도록 허용해 조건을 이렇게 나눴다. 남기는 판단은 PR 리뷰에서 확정한다(9절 1번).
- [x] 3. 갱신 전 라이브러리로 만든 액세스, 리프레시, 임시, 소셜 임시 토큰을 검증한다(`IssuedJwtCompatibilityTest`). 새 토큰도 갱신 전 코드가 검증한다.
- [x] 4. 갱신 전 이미지가 만든 MySQL 8.4 DB에서 체크섬 검증과 Hibernate validate가 통과하고, Flyway 경고가 없다. 다시 옛 이미지로 되돌려도 기동한다.
- [x] 5. 같은 DB에 같은 요청 459건을 보내면 상태 코드와 응답 JSON이 갱신 전과 같다. 실행할 때마다 바뀌는 값(시각, 접근 기록, 검증 오류가 여러 개일 때의 순서)은 뺐다.
- [x] 6. 운영 알림 규칙 중 API 지표를 쓰는 식 7개가 실제 Prometheus에서 갱신 전과 같이 계산된다. 5xx를 만들면 울린다.
- [x] 7. 영상 압축, 썸네일, 자르기의 명령줄이 갱신 전과 같다.
- [x] 8. 실제 STOMP 연결에서 인증, 구독 거절, 오류 응답, 서버를 내릴 때의 종료 코드(1001)가 갱신 전과 같다.
- [ ] 9. 개발 서버에서 푸시, 소셜 로그인, 문자, 결제, 원문 저장이 된다. **미실행.** 외부 서비스라 머지 뒤 확인한다.

## 8. 영향 범위 / 마이그레이션

DB와 환경변수는 바뀌지 않는다. 되돌리려면 이전 이미지를 다시 배포한다.

## 9. 미결정 사항 (Open Questions)

- [ ] 1. 닿지 않는 CRITICAL 5건을 남긴 채 머지할지와 Spring Boot 4로 올리는 시점. 3.x는 공개 지원이 끝나 앞으로 나오는 취약점도 고쳐지지 않는다.
- [ ] 2. Dependabot은 Spring Cloud 2025.0 → 2025.1을 부 버전 상승으로 보고 제안할 수 있다. 2025.1은 Spring Boot 4의 짝이라 받으면 안 된다. 무시 규칙을 둘지 정해야 한다.

## 10. 참고

- [Spring Boot 3.4 릴리스 노트](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.4-Release-Notes), [3.5 릴리스 노트](https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-3.5-Release-Notes)
- [Hibernate 6.6 마이그레이션 가이드](https://github.com/hibernate/hibernate-orm/blob/6.6/migration-guide.adoc)
- [jjwt 변경 기록](https://github.com/jwtk/jjwt/blob/master/CHANGELOG.md)
