# LLD-0227: 운영 배포가 비밀값을 Bitwarden에서 받아 서버 환경 파일을 만든다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.
> LLD 하나 = PR 하나가 원칙. "하나의 PR에 넣기엔 diff가 너무 많다(파일 15개 이상)"면 LLD를 분리한다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1301, 사전 검사 보강 #1308, ver3 서버 기동 #1309) |
| Issue | #1301, #1308, #1309 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포). 배포 순서와 수동 복원 원칙은 그대로다 |
| 작성자 | Claude |
| 작성일 | 2026-12-23 |

## 1. 목적 / 배경

운영 배포는 사람이 서버에 직접 올려 둔 `/home/ec2-user/.env`를 읽는다. 값의 원본이 서버 한 곳에만 있어서 서버를 다시 만들거나 값을 바꿀 때 최신 값을 확인할 곳이 없다.

원본을 Bitwarden Secrets Manager의 운영 프로젝트에 두고, 배포할 때 그 값으로 서버의 `.env`를 새로 쓴다. 앱은 지금처럼 `.env`를 읽으므로 실행 중인 서버는 Bitwarden에 의존하지 않는다. 운영 서버는 아직 없다.

## 2. 범위

### In scope
- `.github/workflows/deploy-prod.yml`: 값을 받는 단계와 서버로 올리는 명령
- `scripts/docker/fetch-prod-env.py`(신규): GitHub 러너에서 값을 받아 환경 파일을 만든다
- `scripts/docker/prod-up.sh`: 새 환경 파일을 검증한 뒤 기존 파일과 바꾼다
- `scripts/docker/test_prod_env.py`(신규), `docs/production-deployment.md`

### Out of scope
- 개발 배포(`deploy-dev.yml`). 운영에서 확인한 뒤 따로 한다.
- 배포 접속 경로(SSH, SSM) 변경. `validate-prod.py`의 검사 항목은 #1308에서 더했다(12절)
- Firebase 서비스 계정 파일(9절 2번)
- 자동 롤백. ADR-0023대로 수동으로 복원한다.

## 3. 입력

| 입력 | 위치 | 뜻 |
| --- | --- | --- |
| `PROD_BWS_ACCESS_TOKEN` | GitHub production 환경 비밀값 | 운영 프로젝트만 읽을 수 있는 기계 계정 토큰 |
| `PROD_BWS_PROJECT_ID` | GitHub production 환경 변수 | 운영 프로젝트의 UUID. 비밀이 아니다 |
| Bitwarden 항목 | 운영 프로젝트 | 항목 이름이 환경변수 이름, 항목 값이 환경변수 값 |
| `PROD_ENV_CANDIDATE` | `prod-up.sh`의 환경변수(선택) | 검증 뒤 `PROD_ENV_FILE`과 바꿀 새 파일. 비우면 `prod-up.sh`는 기존 파일을 그대로 쓴다 |

## 4. 값을 받는 방법

`bws` CLI 2.1.0의 `bws secret list <프로젝트 UUID> --output json`을 쓴다. 공식 문서와 공식 저장소의 `bws-v2.1.0` 태그 소스를 2026-12-23에 확인했다.

| 비교 | `bws` CLI (채택) | `bitwarden/sm-action` v3.0.1 (기각) |
| --- | --- | --- |
| 프로젝트 전체 받기 | `secret list`에 프로젝트 UUID를 준다 | 없다. 항목마다 `UUID > 이름`을 워크플로에 적는다. 항목이 약 38개라 추가할 때마다 워크플로를 고쳐야 한다 |
| 값이 놓이는 곳 | 표준 출력. 받는 프로세스만 읽는다 | 기본값은 이후 모든 단계의 환경변수이고, `set_env: false`여도 단계 출력에 남는다 |
| 고정 방법 | 내려받은 압축 파일의 SHA-256 | 커밋 SHA |
| 감수하는 점 | 내려받기와 체크섬 확인을 워크플로에 직접 쓴다. 로그 가림도 직접 등록한다 | 가림을 액션이 해 준다 |

확인한 `bws` 동작과 대응:

- **`--output env`는 쓰지 않는다.** 값을 `KEY="값"`으로 감싸기만 하고 값 안의 `"`, `\`, `$`를 처리하지 않는다(`render.rs`). 이름이 환경변수 규칙에 맞지 않는 항목은 주석으로 바꾸고 0으로 끝난다. JSON을 받아 5절 규칙으로 직접 쓴다.
- **종료 코드**: 공식 문서에는 설명이 없다. 소스에서는 오류가 `main`의 `Err`로 나가 1이 된다. 토큰이 없을 때와 형식이 틀렸을 때 1인 것을 실행해서 확인했다. 실제 토큰으로 서버가 거절하는 경우는 실행하지 못했다.
- **실패인데 0으로 끝나는 경우가 있다.** 토큰에 조직이 없으면 로그만 남기고 0으로 끝나고, 볼 수 있는 항목이 없으면 `[]`를 내고 0으로 끝난다. 그래서 종료 코드와 별도로 빈 응답을 실패로 처리한다.
- **로그인 상태 파일**: 기본으로 `~/.config/bws/state`에 암호화해 저장한다. 실행 뒤 지우는 임시 홈 디렉터리를 준다.

체크섬은 릴리스의 `bws-sha256-checksums-2.1.0.txt`와 GitHub가 표시하는 파일 다이제스트가 같은 것을 확인했다. 러너의 glibc 버전에 매이지 않도록 musl 빌드를 쓴다.

## 5. 환경 파일 표기

모든 값을 큰따옴표로 감싸고 `\`, `"`, `$`, 줄바꿈(LF), 복귀(CR) 앞에 역슬래시를 붙인다.

Compose는 따옴표가 없는 값에서 ` #` 뒤를 주석으로 버리고 앞뒤 공백을 지우며, 따옴표가 없거나 큰따옴표인 값의 `$`를 변수로 푼다. 작은따옴표는 `$`를 그대로 두지만 역슬래시로 끝나는 값에서 닫는 따옴표를 잃어 파일 전체를 읽지 못한다(실험으로 확인). 큰따옴표 표기는 특수문자를 섞은 값 228개를 Compose 2.36.0과 최소 지원 버전 2.24.4에 넣어 모두 원래 값으로 돌아오는 것을 확인했다.

## 6. 처리 순서

GitHub 러너:

1. 테스트, 이미지 빌드와 게시가 끝난 뒤 `bws`를 내려받아 체크섬을 확인한다. 토큰은 이 단계에만 준다.
2. `fetch-prod-env.py`가 값을 받고 이름 형식, 이름 중복, 빈 응답을 검사한다.
3. 값을 GitHub 로그 가림(`::add-mask::`)에 줄 단위로 등록하고 `$RUNNER_TEMP/prod.env`를 권한 600으로 만든다.
4. 릴리스를 올리고, 환경 파일을 `/home/ec2-user/.env.next-<run ID>-<attempt>`로 올린다. 이름이 실행마다 다르므로 앞선 배포가 검증 중인 파일을 덮어쓰지 않는다. 러너의 파일은 이 단계가 끝날 때 지운다.

서버(`prod-up.sh`, 배포 잠금 안에서):

5. 새 파일로 `docker compose config`와 `validate-prod.py`를 통과하고, 이미지 내려받기, 인증서 확인, `nginx -t`까지 마친다.
6. 기존 `.env`를 `.env.previous`로 복사한 뒤 새 파일의 이름을 `.env`로 바꾼다. 같은 디렉터리의 이름 바꾸기라 중간 상태가 없다. 두 파일 모두 권한 600이다. 내용이 같으면 `.env.previous`를 건드리지 않는다.
7. 바뀐 `.env`로 컨테이너를 띄운다.

값은 명령 인자로 넘기지 않는다. 서버에는 토큰을 보내지 않는다.

## 7. 실패 동작

| 상황 | 결과 |
| --- | --- |
| 내려받기나 체크섬 실패, `bws` 실패, 120초 초과, 빈 응답, JSON 아님 | 러너에서 실패로 끝난다. 서버에 접속하지 않는다 |
| 이름 형식 오류, 이름 중복, NUL이 든 값 | 위와 같다. 이름 칸에 값을 잘못 넣었을 수 있어 항목의 ID만 출력한다 |
| 올리기 실패 | 기존 `.env`는 그대로다. 올리다 만 파일을 지우려고 시도한다 |
| 필수 항목 누락, 검증 실패, 이미지 내려받기, 인증서, `nginx -t` 실패 | 기존 `.env`는 바이트 단위로 그대로다. 새 파일을 지우고 0이 아닌 코드로 끝난다 |
| 파일을 바꾼 뒤 기동이나 상태 확인 실패 | 배포는 실패로 끝나고 `.env`는 새 값이다. `.env.previous`로 수동 복원한다 |

Compose의 구문 오류 문구에는 환경 파일의 내용이 섞여 나온다. `prod-up.sh`는 이 문구를 버리고 빠진 필수 항목의 이름만 출력한다.

## 8. 인수조건 (Acceptance Criteria)

`scripts/docker/test_prod_env.py`가 가짜 `bws`를 쓰고, `docker compose config`와 `validate-prod.py`는 실제로 실행해 확인한다.

- [x] 1. 받은 값으로 만든 파일이 검증을 통과하면 `.env`가 바뀌고 직전 내용이 `.env.previous`에 남는다. 권한은 모두 600이다.
- [x] 2. `.env`가 없는 첫 배포에서도 파일이 만들어진다.
- [x] 3. 받기 실패에서는 파일이 만들어지지 않고 1로 끝난다. 새 파일이 없으면 `prod-up.sh`는 기존 `.env`를 그대로 두고 실패한다.
- [x] 4. 필수 항목 누락(Compose가 막는 항목과 `validate-prod.py`가 막는 항목 각각)에서 기존 `.env`가 바이트 단위로 같고 실패로 끝난다. 빠진 이름이 출력된다.
- [x] 5. 검증 실패와 사전 확인 실패(이미지, `nginx -t`)에서도 4번과 같다. 컨테이너를 띄우는 명령은 실행되지 않는다.
- [x] 6. `$`, `#`, 공백, 따옴표, 역슬래시, 여러 줄 값이 Compose를 거쳐 원래 값으로 읽힌다.
- [x] 7. 값은 GitHub Actions의 가림 등록 외에 출력되지 않는다. 깨진 환경 파일의 내용도 출력되지 않는다.
- [x] 8. 토큰이 `bws`의 명령 인자에 없고, `bws`가 쓴 홈 디렉터리는 실행 뒤 남지 않는다.
- [x] 9. 직전 파일의 사본을 `PROD_ENV_CANDIDATE`로 넘기면 직전 값으로 돌아간다. 같은 값으로 다시 배포해도 `.env.previous`는 그대로다.
- [ ] 10. 실제 Bitwarden 프로젝트와 운영 서버로 배포해 1번과 로그 가림을 확인한다. **미실행. 운영 서버 구축 뒤에 한다.**
- [x] 11. 12절의 필수 값이 빠지거나 형식, 만료 범위가 틀리면 값을 출력하지 않고 4번과 같이 실패한다. 조정값은 환경 파일에 있을 때만 컨테이너에 전달된다. (`test_prod_config.py`, `test_prod_env.py`)
- [x] 12. `STAGE0_IMAGE`가 있으면 ver3 서버를 API보다 먼저 띄우고, 없거나 비어 있으면 건너뛴다. 기동이 실패해도 API 배포는 성공으로 끝난다. `AI_STAGE0_URL`만 있으면 4번과 같이 실패한다.
- [ ] 13. 운영 서버에서 ver3 컨테이너가 실제로 뜨고, 다시 배포해도 `/data`의 상태가 남는지 확인한다. **미실행. 운영 서버 구축 뒤에 한다.**

## 9. 미결정 사항 (Open Questions)

1번부터 3번은 **제안이며 사용자 확인이 필요하다.** 4번은 답을 받았다. 구현은 「답 전 동작」대로 했다.

- [ ] 1. 비밀이 아닌 설정값도 같은 프로젝트에 넣는가. **답 전 동작: 넣는다. `.env` 전체를 Bitwarden 값으로 새로 쓴다.** Bitwarden에 없는 항목은 서버의 `.env`에서 사라지므로 첫 배포 전에 모두 옮겨야 한다.
- [ ] 2. Firebase 서비스 계정 파일도 Bitwarden에서 받는가. **답 전 동작: 받지 않는다. 지금처럼 서버에 직접 두고 경로(`FIREBASE_CREDENTIALS_FILE`)만 받는다.**
- [ ] 3. 개발 배포도 바꾸는가. **답 전 동작: 바꾸지 않는다.**
- [x] 4. Bitwarden 조직이 미국 리전(`vault.bitwarden.com`)인가. **답(2026-12-24 사용자): 미국 리전이다.** 받는 단계는 주소를 따로 지정하지 않고 `bws` 기본값(미국)으로 접속한다. 유럽 리전으로 옮기게 되면 받는 단계의 `env`에 `BWS_SERVER_URL: https://vault.bitwarden.eu`를 더한다.

## 10. 한계

- 직전 파일은 한 벌이다. 잘못된 값으로 두 번 배포하면 정상이던 파일은 남지 않는다.
- 3글자 이하인 줄은 로그 가림에 등록하지 않는다. `6`이나 `80`을 가리면 로그 전체의 같은 숫자가 지워진다. 스크립트가 값을 출력하지 않으므로 가림은 두 번째 방어다.
- 비밀이 아닌 값도 가려진다. `prod` 같은 값이 있으면 배포 로그의 같은 글자가 `***`로 보인다.
- 필수 항목의 기준은 Compose와 `validate-prod.py`다. 여기에 없는 항목이 빠지면 배포가 통과한다.
- 검사는 값의 유무와 형식만 본다. 키가 실제로 맞는지, `FIREBASE_CREDENTIALS_FILE`이 가리키는 파일이 서버에 있는지는 확인하지 않는다.
- Compose에 값 없이 적힌 선택 항목(`SENSOR_*`, `RETENTION_*`, `AI_*`)을 빈 값으로 넣으면 빈 문자열이 기본값을 덮는다. 검사가 막지 않으므로 쓰지 않는 항목은 Bitwarden에 넣지 않는다.

## 11. 참고

- [Secrets Manager CLI](https://bitwarden.com/help/secrets-manager-cli/), [GitHub Actions 연동](https://bitwarden.com/help/github-actions-integration/)
- [bitwarden/sdk-sm `bws-v2.1.0`](https://github.com/bitwarden/sdk-sm/releases/tag/bws-v2.1.0): `crates/bws/src/main.rs`, `render.rs`, `state.rs`, `command/secret.rs`
- [bitwarden/sm-action](https://github.com/bitwarden/sm-action)
- [Compose `.env` 문법](https://docs.docker.com/compose/how-tos/environment-variables/variable-interpolation/)

## 12. 사전 검사와 운영 조정값 (#1308)

`validate-prod.py`는 6절 5단계에서 서버 환경 파일을 바꾸기 전에 돈다. 아래 항목은 전에는 검사를 통과했다. 그러면 환경 파일이 바뀌고 기존 API가 내려간 뒤에 새 API가 기동에 실패하거나, 앱은 떠도 해당 기능이 실패한다. 오류 문구에는 이름과 기준만 넣고 값은 넣지 않는다.

### 필수로 더한 값

| 값 | 빠지면 |
| --- | --- |
| `WIDYU_ENCRYPTION_AES_KEY` | 앱이 기동하지 않는다(`AesGcmStringConverter`) |
| `OAUTH_KAKAO_APP_ID` | 앱이 기동하지 않는다(`KakaoProperties`) |
| `OAUTH_KAKAO_ADMIN_KEY` | 카카오 연동 해제가 실패한다 |
| `OAUTH_NAVER_CLIENT_ID`, `OAUTH_NAVER_CLIENT_SECRET` | 네이버 연동 해제가 실패한다 |
| `OAUTH_APPLE_IOS_CLIENT_ID`, `OAUTH_APPLE_ANDROID_CLIENT_ID`, `OAUTH_APPLE_TEAM_ID`, `OAUTH_APPLE_KEY_ID`, `OAUTH_APPLE_PRIVATE_KEY`, `OAUTH_APPLE_REDIRECT_URI` | Apple 로그인이 실패한다 |
| `OAUTH_ANDROID_PACKAGE`, `OAUTH_ANDROID_SCHEME_APPLE` | 안드로이드 Apple 로그인이 앱으로 돌아오지 못한다 |
| `NGINX_HTTP_PORT`, `NGINX_HTTPS_PORT` | Compose가 임의의 호스트 포트를 연다. 배포 확인과 인증서 갱신에 맞춰 80과 443만 허용한다 |

소셜 로그인 값은 Compose가 빈 문자열로 넘기므로 빠져도 앱은 기동한다. `OAUTH_KAKAO_CLIENT_ID`, `OAUTH_KAKAO_REDIRECT_URI`, `OAUTH_NAVER_REDIRECT_URI`는 설정 클래스에만 있고 읽는 코드가 없어 요구하지 않는다. `SWAGGER_URL`, `SWAGGER_VERSION`도 운영에서 Swagger를 끄므로 요구하지 않는다.

### 형식과 범위

| 값 | 기준 | 근거 |
| --- | --- | --- |
| `WIDYU_ENCRYPTION_AES_KEY` | Base64로 풀어 32바이트. 끝의 `=`는 없거나 하나 | `AesGcmStringConverter`의 Java 기본 디코더. Python 디코더는 `=` 개수를 버전마다 다르게 판정해 모양으로 검사한다 |
| JWT 비밀값 3개 | 각각 UTF-8 32바이트 이상, 서로 다름 | `JwtProperties` |
| `OAUTH_KAKAO_APP_ID` | 양의 정수 | `KakaoProperties`의 `Long` |
| `COOLSMS_VERIFICATION_CODE_LENGTH` | 6 | `SmsService` |
| `JWT_ACCESS_TOKEN_EXPIRATION_TIME` | 초, 86,400(1일) 이하 | 정책은 단기 토큰이고 운영 예정 값은 3,600이다. 1시간을 밀리초로 넣은 3,600,000이 걸린다 |
| `JWT_REFRESH_TOKEN_EXPIRATION_TIME` | 초, 31,536,000(365일) 이하 | 운영 예정 값 7,776,000(90일)의 약 4배다. 14일을 밀리초로 넣은 1,209,600,000이 걸린다 |
| `JWT_TEMPORARY_TOKEN_EXPIRATION_TIME` | **밀리초**, 60,000(1분) 이상 | 정책은 30분(1,800,000)이다. 30분을 초로 넣은 1,800이 걸린다 |

만료 기준은 단위를 잘못 넣은 값을 잡는 것이 목적이다. 경계 1일과 365일은 정책에서 온 값이 아니라 예정 값보다 충분히 크고 밀리초로 잘못 넣은 값보다 작게 고른 것이다. 임시 토큰의 단위를 초로 맞추면(#841) 이 검사도 같은 PR에서 고친다.

`docker compose config`는 값의 `$` 하나를 `$$`로 출력한다. 그대로 재면 31바이트 비밀값이 32바이트로 보이므로 되돌린 뒤 검사한다.

### 조정값

`DB_POOL_MAX_SIZE`, `WS_HEART_THREADS`, `WS_LOCATION_THREADS`, `WS_SENSOR_THREADS`, `WS_OUTBOUND_THREADS`를 운영 Compose가 넘긴다. 환경 파일에 없으면 넘기지 않아 `application*.yml` 기본값(10, 8, 8, 8, 4)이 쓰인다. 넣을 때는 양의 정수여야 한다.

2 vCPU, 4GB 서버의 초깃값은 **넣지 않고 기본값으로 시작하는 것을 제안한다.** 개발 서버(1 vCPU, 같은 기본값) 부하 측정에서 먼저 막힌 것은 CPU였고, 통과한 단계에서 센서 스레드 8개 중 평균 0.4개만 바빴다. 스레드나 연결을 늘릴 근거가 없다. 운영 부하 검증에서 CPU가 남는데 풀 대기나 대기열이 쌓이면 그때 올린다. 위치 스레드는 작업마다 DB 연결을 하나 쓰므로 풀보다 작게 둔다.

### 메모리 상한

운영 서버는 4GB이고 상한은 API(1,536MB)에만 있었다. 모니터링 컨테이너가 커져 API 메모리를 빼앗지 않도록 개발 서버의 평시 실측에 여유를 더해 상한을 둔다.

| 컨테이너 | 개발 서버 실측 | 상한 | 처리 |
| --- | --- | --- | --- |
| API | 613MB | 1,536MB | 그대로. JVM 힙 최대 768MB(`-Xmx768m`)와 힙 밖 메모리를 담는다 |
| Grafana | 239MB | 512MB | 추가 |
| Loki | 113MB | 384MB | 추가 |
| Prometheus | 91MB | 384MB | 추가 |
| `widyu-ai` | 56MB | 제안 256MB | 넣지 않음 |
| `widyu-stage0` | 73MB | 제안 256MB | 넣지 않음 |

실측은 부하가 없을 때의 값이다. 모니터링은 상한에 닿아 재시작해도 서비스가 이어지지만, `widyu-ai`가 종료되면 심박 위급 판정이 멈추고 `widyu-stage0`는 저장하지 못한 판정 상태를 잃는다. 두 판정 서버는 운영 부하 검증에서 최대 사용량을 잰 뒤 정한다. 상한은 예약이 아니므로 전체 메모리가 충분하다는 보장은 아니다. 스왑이 있는 서버에서는 상한만큼의 스왑을 더 쓸 수 있다.

## 13. ver3 판정 서버 기동 (#1309)

운영의 심박 판정은 ver2(`widyu-ai`)가 한다. ver3(`widyu-stage0`)는 판정에 쓰지 않고 자료만 받아 쌓는다(2026-12-26 사용자 결정, [LLD-0220](LLD-0220-heart-stage0-raw-forwarding.md)). 전에는 운영 배포에 ver3를 띄우는 명령이 없었다.

| `STAGE0_IMAGE` | `AI_STAGE0_URL` | 배포 동작 |
| --- | --- | --- |
| 있음 | 있음 | ver3를 띄우고 API가 자료를 보낸다 |
| 있음 | 없음 | ver3만 뜬다. API는 보내지 않는다 |
| 없음 | 없음 | ver3를 건너뛴다 |
| 없음 | 있음 | 사전 검사에서 거절한다. 그대로 두면 API가 없는 서버로 전송을 반복한다 |

- **순서**: `redis`, `widyu-ai` 다음, API 교체 전에 띄운다. 새 API가 뜰 때 받을 서버가 준비돼 있고, 기다리는 동안 기존 API는 계속 돈다. API 하나를 교체하는 ADR-0023의 순서는 그대로다.
- **실패**: 120초 안에 정상이 되지 않으면 배포 로그에 `widyu-stage0 did not become healthy`를 남기고 API 배포를 이어 간다. 배포 결과는 성공으로 표시되므로 로그를 확인해야 안다.
- **이미지 유무 판단**: `--profile stage0 config`가 통과하는지로 본다. 이미지가 비면 Compose가 이 설정을 거절한다. 환경 파일을 직접 읽으면 `STAGE0_IMAGE=""`처럼 따옴표로 감싼 빈 값을 있는 것으로 잘못 볼 수 있다. profile을 환경 파일에 넣으면(`COMPOSE_PROFILES`) 이미지가 없을 때 프로젝트 전체가 거절되므로 명령에서만 켠다.
- **상태 보존**: 회원별 판정 상태는 이름 있는 볼륨 `widyu-prod_stage0_data`에 있어 컨테이너를 바꿔도 남는다.
