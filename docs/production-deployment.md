# 운영 배포

Amazon Linux 2023 ARM64 / t4g.medium에서 API 한 개를 교체한다. 블루그린은 사용하지 않는다. 결정은 [ADR-0023](adr/ADR-0023-production-single-container-deployment.md)에 기록한다.

## 최초 준비

EC2, RDS, S3, 보안 그룹, IAM과 아래 1번의 설치는 [CloudFormation 템플릿](../infra/aws/production.yml)으로 만든다. 입력값과 절차는 [LLD-0231](lld/LLD-0231-prod-infra-cloudformation.md)을 따른다. 템플릿은 실증 자료를 지우지 않도록 7번의 albums/staging/ 만료 규칙을 넣지 않는다.

1. EC2에 Docker Engine, Docker Compose v2.24.4 이상(`!override`, `up --wait`, `--wait-timeout` 지원), Python 3, curl, tar, util-linux(flock)를 설치한다. ec2-user가 Docker를 실행할 수 있도록 준비한다.
2. 운영 DNS를 EC2에 연결한다. 아래 접속·보안 그룹 기준으로 80/443을 공개하고 관리 접속과 배포 접속을 분리한다. RDS는 운영 EC2 보안 그룹에서만 접근하도록 구성한다.
3. Bitwarden Secrets Manager의 운영 프로젝트에 운영 값을 넣는다. 항목 이름은 환경변수 이름, 항목 값은 따옴표를 붙이지 않은 원래 값이다. 배포가 이 값으로 /home/ec2-user/.env 전체를 새로 쓰므로 서버에서 파일을 직접 고치지 않는다. 프로젝트에 없는 항목은 서버 파일에서도 사라지므로 비밀이 아닌 설정값(4번, 5번 항목 포함)도 모두 넣는다. PROD_DOMAIN, DOCKER_IMAGE_NAME, IMAGE_TAG는 워크플로가 넘기므로 넣지 않는다. 공통 docker-compose.yml의 환경변수를 기준으로 RDS_ENDPOINT, RDS_PORT, RDS_USERNAME, RDS_PASSWORD, DB_NAME, REDIS_PASSWORD를 지정한다. JWT 변수는 JWT_ACCESS_TOKEN_SECRET, JWT_REFRESH_TOKEN_SECRET, JWT_TEMPORARY_TOKEN_SECRET과 각 EXPIRATION_TIME 이름을 사용한다. 세 비밀값은 각각 32바이트 이상이고 서로 달라야 한다. **만료 시간은 액세스와 리프레시가 초, 임시 토큰만 밀리초다.** 예를 들어 1시간, 90일, 30분은 3600, 7776000, 1800000이다. WIDYU_ENCRYPTION_AES_KEY는 `openssl rand -base64 32`로 만들며, 잃으면 암호화된 칸을 복호화할 수 없다. 쓰지 않는 선택 항목은 빈 값으로 넣지 말고 항목을 만들지 않는다. FCM outbox 배포 시 기존 `FCM_DELIVERY_MAX_RETRIES`, `FCM_DELIVERY_NORMAL_TTL`, `FCM_DELIVERY_EMERGENCY_TTL` 값이 승인 기본값(5, 86400s, 300s)과 일치하는지 확인한다. 파일을 source하거나 내용을 로그에 출력하지 않는다.
4. DB 연결 수와 WebSocket 스레드 수는 DB_POOL_MAX_SIZE, WS_HEART_THREADS, WS_LOCATION_THREADS, WS_SENSOR_THREADS, WS_OUTBOUND_THREADS로 바꿀 수 있다. 처음에는 넣지 않고 기본값(10, 8, 8, 8, 4)으로 시작한다. 근거와 필수 값 목록은 [LLD-0227](lld/LLD-0227-prod-env-from-bitwarden.md) 12절에 있다. NGINX_HTTP_PORT=80, NGINX_HTTPS_PORT=443, SPRING_PROFILES_ACTIVE=prod, REDIS_HOST=redis, REDIS_PORT=6379를 설정한다. MYSQL_SSL_MODE 기본값은 REQUIRED로, 암호화되지 않은 DB 연결을 거부하지만 인증서는 확인하지 않는다(#1156). 인증서까지 확인하려면 RDS CA를 JVM 신뢰 저장소에 등록하고 MYSQL_SSL_MODE=VERIFY_IDENTITY를 설정한다. Redis가 TLS 종단을 제공하는 구성에서만 REDIS_SSL_ENABLED=true를 설정한다. FFMPEG_PATH와 FFPROBE_PATH는 컨테이너의 /usr/bin/ffmpeg, /usr/bin/ffprobe를 사용한다.
5. Firebase 파일은 Bitwarden에서 받지 않으므로 서버에 직접 둔다. FIREBASE_CREDENTIALS_FILE은 그 파일의 절대 경로로 지정하고 파일이 컨테이너 spring 사용자에게 읽히는지 확인한다. `docker-compose.yml`의 기본 FCM 발송 주소는 `widu-87c96` 프로젝트다(앱 코드 기본값은 `widyu-d384f`). 키가 다른 Firebase 프로젝트 것이면 `FIREBASE_MESSAGING_URL=https://fcm.googleapis.com/v1/projects/<키의 project_id>/messages:send`도 함께 지정한다. 둘의 프로젝트가 다르면 FCM이 403 `PERMISSION_DENIED`로 거부한다. OAuth redirect, S3, 결제, SMS, 관리자 계정은 운영 값을 사용한다. private Docker Hub 이미지는 서버에서도 읽기 전용 자격증명으로 docker login을 준비한다.
6. RDS 스냅샷과 복구 절차를 확보한다. 스키마는 앱이 기동하면서 Flyway로 만든다. 빈 DB에는 `backend/widyu-api/src/main/resources/db/migration`의 `V1__baseline.sql`(2026-11-14 개발 서버 기준 스키마)부터 순서대로 적용되고, 그 뒤 `ddl-auto: validate`가 엔티티와 대조한다. 앱 DB 계정에 테이블 생성, 변경 권한이 있어야 한다. 이력 테이블(`flyway_schema_history`) 없이 이미 테이블이 있는 DB는 prod에서 기동을 멈추므로, 운영 DB는 빈 DB로 시작한다. 스키마 변경은 버전 파일로만 하며 `scripts/mysql/*.sql`을 운영에 손으로 적용하지 않는다(LLD-0154).
7. S3 직접 업로드용 CORS와 ETag 노출, 미완료 multipart 1일 후 중단, albums/staging/ 7일 만료 규칙을 확인한다.

실제 변수 이름은 docker-compose.yml의 secrets 절을 함께 확인한다. .env와 Firebase 파일은 릴리스 압축 파일에 포함하지 않는다.

## 관리 접속과 보안 그룹

개인 관리 접속은 Session Manager를 권장한다. SSH의 '내 IP /32'는 등록 당시 공인 IPv4 한 개만 허용하며 자동 갱신되지 않는다. 집·회사·테더링 전환 등으로 공인 IP가 바뀌면 새 주소로 규칙을 수정해야 한다. 서버의 Elastic IP를 고정해도 내 PC의 공인 IP 변경 문제는 해결되지 않는다. [AWS 보안 그룹 기준](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/security-group-rules-reference.html)

| 대상 | 유형·포트 | 인바운드 소스 | 목적·조건 |
| --- | --- | --- | --- |
| 운영 EC2 | HTTP TCP 80 | 0.0.0.0/0 | HTTPS 리다이렉트·인증서 갱신 |
| 운영 EC2 | HTTPS TCP 443 | 0.0.0.0/0 | API·admin 서비스 |
| 운영 EC2 | SSH TCP 22 | 평상시 개인 관리용 규칙 없음 | Session Manager 사용. 현재 SSH 배포를 유지하면 아래 배포 전용 경로가 별도로 필요 |
| 운영 EC2 | 비상 SSH TCP 22 | 현재 관리자 공인 IP /32 | SSM 장애 등 필요할 때만 추가하고 작업 후 제거 |
| 운영 EC2 | TCP 3000/9090/3100/9100/8080/6379 | 인바운드 규칙 없음 | 모니터링·API·Redis 직접 공개 금지 |
| RDS | MySQL TCP 3306 | 운영 EC2 보안 그룹 ID | API의 DB 접속. RDS_PORT 변경 시 실제 포트 적용 |

표는 IPv4 기준이다. IPv6로 서비스하는 경우에도 관리 포트를 전체 공개하지 않는다. SSH에 0.0.0.0/0 또는 ::/0을 허용하지 않는다.

### Session Manager 최초 설정

1. 운영 EC2의 인스턴스 IAM 역할에 AmazonSSMManagedInstanceCore 정책을 추가한다. 기존 애플리케이션용 권한은 보존한다. 이는 서버용 권한이며 관리자의 접속 권한과는 별개다.
2. EC2의 SSM Agent 설치·실행 상태를 확인하고 최신 버전을 유지한다. 서버에서 해당 리전의 Systems Manager 엔드포인트로 HTTPS 443 아웃바운드 통신이 가능해야 한다. 인터넷 경로나 VPC 인터페이스 엔드포인트를 준비하며 EC2 인바운드 443을 SSM용으로 추가할 필요는 없다.
3. 관리자에게 대상 운영 인스턴스와 필요한 세션 문서에 한정한 세션 시작·종료 권한을 부여하고 MFA를 적용한다. 로컬 CLI 이용 시 AWS CLI와 Session Manager 플러그인을 설치하고 AWS 인증을 준비한다.
4. EC2 콘솔에서 인스턴스 → 연결 → Session Manager로 실제 접속을 확인한 뒤 개인 관리용 상시 SSH 규칙을 제거한다. 관리 노드가 오프라인이면 역할·에이전트·DNS·443 아웃바운드 경로를 먼저 확인한다.

사전 조건은 [AWS Session Manager 설정](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-prerequisites.html)을 따른다. 기본 세션 사용자는 ec2-user가 아닌 ssm-user일 수 있다. 이 문서의 배포·파일 준비 명령은 권한을 확인한 뒤 `sudo -iu ec2-user`로 전환해 실행한다.

### GitHub Actions 배포 접속

22번은 평소 닫혀 있고, [deploy-prod.yml](../.github/workflows/deploy-prod.yml)이 배포하는 동안만 그 실행의 러너 IP 하나에 연다. 설계는 [LLD-0233](lld/LLD-0233-deploy-ssh-runner-ip.md)에 있다. 실제 AWS와 실제 배포로는 아직 확인하지 않았다.

1. 이미지 게시와 환경 값 받기가 끝나면 GitHub OIDC로 배포 역할을 받는다. 이 역할은 22번을 허용할 IP 목록(관리형 접두사 목록) 하나만 바꿀 수 있다.
2. 목록에 남은 항목을 지우고 러너의 공인 IPv4를 `/32`로 넣는다. AWS가 적용을 끝낸 뒤 ssh를 시작한다.
3. 배포가 성공, 실패, 취소 중 무엇으로 끝나도 목록을 비운다. 비우지 못하면 실행이 실패로 표시된다.

처음 켤 때는 다음 순서로 한다.

1. IAM 콘솔의 자격 증명 공급자에 `token.actions.githubusercontent.com`이 이미 있는지 본다. 있으면 스택 갱신이 실패하므로 먼저 정리한다.
2. CloudFormation에서 `widyu-prod` 스택을 기존 템플릿으로 갱신하면서 `EnableDeploySsh`만 `true`로 바꾼다. 변경 세트에 추가 4개(IP 목록, 22번 규칙, OIDC 공급자, 배포 역할)만 있고 서버, DB, 버킷의 교체가 없는지 확인한 뒤 실행한다.
3. GitHub의 production Environment에 변수(Variables)를 넣는다. 모두 비밀값이 아니며, 저장소가 공개라 실행 로그에 보일 수 있다.

   | 변수 | 값 |
   | --- | --- |
   | `PROD_DEPLOY_ROLE_ARN` | 스택 출력 `DeployRoleArn` |
   | `PROD_DEPLOY_SSH_PREFIX_LIST_ID` | 스택 출력 `DeploySshPrefixListId` |
   | `PROD_AWS_REGION` | 스택의 리전 `ap-northeast-2` |

4. 서버 호스트 키를 등록한다. Session Manager로 서버에 들어가 아래를 실행하고, 출력 전체를 production Environment의 비밀값 `PROD_SSH_KNOWN_HOSTS`에 넣는다. `HOST`는 `PROD_EC2_HOST`에 넣은 값과 글자까지 같아야 한다. 인터넷 너머에서 `ssh-keyscan`으로 받은 키는 서버가 맞는지 확인할 수 없으므로 쓰지 않는다.

   ```bash
   HOST=PROD_EC2_HOST와_같은_값
   awk -v host="$HOST" '{print host, $1, $2}' /etc/ssh/ssh_host_*_key.pub
   ```

5. production Environment의 배포 허용 브랜치를 확인한다. 배포 역할은 이 Environment에서 온 실행을 모두 받아들인다.
6. 첫 배포가 끝나면 VPC 콘솔의 관리형 접두사 목록에서 `widyu-prod-deploy-ssh`가 비어 있는지 확인한다.

끌 때는 진행 중인 배포가 없는지 확인하고 `EnableDeploySsh`를 `false`로 갱신한다. 목록, 22번 규칙, OIDC 공급자, 역할이 함께 없어진다. 이후 배포는 SSH 접속 열기 단계에서 실패한다. 다시 켜면 목록 ID가 바뀌므로 변수도 다시 넣는다.

남는 위험은 다음과 같다.

- 배포하는 동안 러너 IP 하나에 22번이 열린다. GitHub 러너 IP는 다른 저장소의 작업과 공유될 수 있어, 이때 서버를 지키는 인증은 SSH 키뿐이다.
- 러너가 중간에 죽거나 닫기가 실패하면 IP가 남는다. 다음 배포가 시작할 때 지우지만 그때까지는 열려 있다. SSH 접속 닫기 단계가 실패했거나 끝나지 않았으면 위 6번 화면에서 항목을 직접 지운다. 취소된 실행은 Discord 알림이 가지 않으므로 실행 화면에서 확인한다.
- 비상용 관리자 IP를 이 목록에 넣지 않는다. 다음 배포가 지운다. 위 표의 비상 SSH 규칙을 따로 쓴다.

## 인증서 최초 발급

Nginx를 기동하기 전에 운영 도메인 인증서를 발급한다. 아래 DOMAIN과 EMAIL을 실제 값으로 설정한다. EC2의 80 포트가 비어 있고 DNS가 연결돼 있어야 한다.

```bash
docker volume create widyu-prod_certbot_certs
docker run --rm -p 80:80 \
  -v widyu-prod_certbot_certs:/etc/letsencrypt \
  certbot/certbot:latest certonly --standalone \
  --non-interactive --agree-tos --email "$EMAIL" -d "$DOMAIN"
```

배포 후 갱신은 동일 볼륨과 webroot를 사용한다. 서버 타이머로 매일 실행하고 실패 알림을 연결한다.

```bash
docker run --rm \
  -v widyu-prod_certbot_certs:/etc/letsencrypt \
  -v widyu-prod_certbot_webroot:/var/www/certbot \
  certbot/certbot:latest renew --webroot -w /var/www/certbot --quiet
docker exec widyu-nginx-prod nginx -t &&
docker exec widyu-nginx-prod nginx -s reload
```

## GitHub 설정과 실행

production Environment에 배포 허용 브랜치 정책을 지정한다. 수동 실행 대상으로 승인된 ref만 허용한다. 아래 변수는 현재 SSH 방식 기준이며, 먼저 위 배포 접속 경로를 준비해야 한다. SSM 전환 시 필요한 IAM/OIDC 설정과 변수는 워크플로 변경에 맞춰 갱신한다.

| 종류 | 이름 |
| --- | --- |
| Variable | PROD_DOMAIN |
| Variable | PROD_BWS_PROJECT_ID (Bitwarden 운영 프로젝트의 UUID) |
| Secrets | PROD_EC2_HOST, PROD_EC2_SSH_PRIVATE_KEY, PROD_SSH_KNOWN_HOSTS |
| Secrets | PROD_DOCKER_IMAGE_NAME, DOCKER_USERNAME, DOCKER_HUB_TOKEN |
| Secrets | PROD_BWS_ACCESS_TOKEN (Bitwarden 기계 계정 토큰) |

PROD_BWS_ACCESS_TOKEN은 저장소 비밀값이 아니라 production Environment의 비밀값으로 등록한다. 이 토큰이 새면 운영 값 전체가 새므로 기계 계정에는 운영 프로젝트 읽기 권한만 준다. 토큰은 서버에 두지 않는다. 새로 발급하면 GitHub 값을 바꾼 뒤 이전 토큰을 폐기한다.

SSH 호스트 키는 별도 신뢰 경로로 확인해 등록한다. 사용자와 경로는 ec2-user, /home/ec2-user/widyu/releases로 고정한다.

Actions의 Deploy production에서 배포 ref를 선택해 실행한다. 릴리스 Java 전체 정적 검사 → 테스트 → admin 빌드 → ARM 이미지 게시 → Bitwarden에서 환경 값 받기 → 릴리스와 새 환경 파일 업로드 → 환경 값, 인증서, Nginx 설정 사전 검증 → 서버 환경 파일 교체 → (STAGE0_IMAGE가 있으면) ver3 판정 서버 기동 → API 교체/health 대기 → Nginx 교체/HTTPS health 확인 → 모니터링 기동/준비 확인 순서다. 모니터링 준비 실패는 배포를 실패로 표시하지만, 이 시점에는 API와 Nginx가 이미 정상화되어 수동 복원을 막지 않는다. workflow는 기본 브랜치에 반영돼야 수동 실행 목록에 표시된다.

정적 검사는 `bash scripts/docker/validate-release.sh`로 두 backend 모듈의 추적 중인 main Java 소스 전체를 검사한다. 깨끗한 체크아웃에서도 실행되며 기존 코드의 규칙 위반도 배포를 차단한다.

새 환경 파일이 사전 검증을 통과하면 서버의 .env를 바꾸고 직전 파일을 .env.previous로 한 벌 남긴다. 배포 로그의 `Production environment file was replaced.`는 바뀌었다는 뜻이고 `is unchanged.`는 값이 같아 그대로 뒀다는 뜻이다. 값을 받지 못하거나 사전 검증에 실패하면 기존 .env는 그대로 두고 배포가 실패한다. 받은 값은 로그에서 `***`로 가려지며, `prod`처럼 비밀이 아닌 값과 같은 글자도 함께 가려진다. 설계는 [LLD-0227](lld/LLD-0227-prod-env-from-bitwarden.md)에 있다.

배포 중 진행 중인 영상 처리와 결제를 확인하고 점검 시간을 확보한다. 업로드된 릴리스는 SHA-run ID-attempt 경로에 보관한다. 실패 시 자동 롤백하지 않으며 성공 문구를 출력하지 않는다.

## 운영 모니터링

Prometheus·Grafana·Loki와 기존 수집기 Node Exporter·Promtail을 기본 기동한다. 릴리스에 monitoring 설정을 포함하고 Prometheus/Grafana/Loki 데이터 볼륨은 배포 간 유지한다. 메모리 상한은 Grafana 512MB, Loki와 Prometheus 각각 384MB다. 상한에 닿으면 해당 컨테이너만 재시작된다. 운영 환경 파일에 기본값 admin이 아닌 강한 GRAFANA_ADMIN_PASSWORD를 설정한다. 기존 Grafana 볼륨이 있으면 환경변수 변경만으로 기존 계정 비밀번호가 변경되지는 않으므로 Grafana에서 별도로 변경한다. Nginx는 stdout/stderr로 기록하고 Docker의 20 MiB×5 로그 회전을 적용한다. Loki는 compactor로 30일 보존 후 삭제한다. 이 보존 기간은 단일 t4g.medium의 초기 용량 가정이며, 실제 디스크 사용량을 측정해 조정한다. Prometheus에 디스크 사용량은 수집되지만 이 저장소에는 알림 수신처가 없으므로 디스크 임계치 통지는 별도 Alertmanager/수신처 구성 전까지 구현되지 않는다.

API의 health·prometheus만 내부에 노출한다. Nginx는 health 외 actuator를 차단하며 3000/9090/3100/9100은 호스트 loopback에만 바인딩한다. Grafana는 내 PC에서 SSM 포트 포워딩을 실행한 뒤 http://localhost:3000에서 접근한다. 아래 인스턴스 ID와 리전을 실제 값으로 바꾸고 세션을 유지한다. 로컬 3000번이 사용 중이면 localPortNumber만 변경한다.

```bash
aws ssm start-session \
  --target i-실제인스턴스ID \
  --region 실제리전 \
  --document-name AWS-StartPortForwardingSession \
  --parameters '{"portNumber":["3000"],"localPortNumber":["3000"]}'
```

이 방식은 EC2의 22번·3000번 인바운드 허용 없이 사용한다. 포트 포워딩 세션의 통신 내용은 Session Manager 세션 로그에 기록되지 않으므로 접속 이력과 서비스 로그를 구분한다. [AWS 세션·포트 포워딩 안내](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-sessions-start.html)

배포는 API 메트릭과 [Prometheus 준비 상태](https://prometheus.io/docs/prometheus/latest/management_api/), [Loki 준비 상태](https://grafana.com/docs/loki/latest/reference/loki-http-api/), Grafana /api/health가 응답해야 성공한다. 이는 수집 완료 검증을 대체하지 않는다. 실서버에서 Prometheus의 widyu-api/node-exporter 타깃이 UP인지, Grafana Explore에서 Prometheus 조회와 새 Loki 로그 조회가 되는지 확인한다. API와 같은 EC2를 사용하므로 메모리·디스크 증가량도 함께 확인한다.

## Nginx와 Docker 네트워크

운영 컨테이너는 고정된 대역 `10.203.0.0/24`를 쓴다. API는 이 대역에서 온 요청만 Nginx가 보낸 것으로 믿고 이용자 IP를 읽는다. Compose가 같은 값을 `AUTH_PROXY_TRUSTEDCIDRS`로 넣으므로 환경 파일이나 Bitwarden에 이 항목을 두지 않는다. 있어도 쓰지 않는다. 운영 VPC 대역은 이 값과 겹치지 않아야 한다. 겹치면 컨테이너가 RDS에 접속하지 못한다.

보안 헤더는 Nginx가 붙인다. HSTS는 하루(`max-age=86400`)로 시작한다. 인증서 자동 갱신이 실제로 한 번 성공한 뒤 `nginx/prod/templates/default.conf.template`에서 1년(`31536000`)으로 올린다. 이유는 [LLD-0235](lld/LLD-0235-prod-nginx-and-network.md)에 있다.

## 새 심박 판정 서버(ver3) 켜고 끄기

운영의 심박 판정은 ver2(`widyu-ai`)가 한다. ver3(`widyu-stage0`)는 판정에 쓰지 않고 자료만 받아 쌓는다. 동작은 [LLD-0227](lld/LLD-0227-prod-env-from-bitwarden.md) 13절에 있다.

켜기:

1. Bitwarden 운영 프로젝트에 `STAGE0_IMAGE`(판 태그까지 적은 이미지)와 `AI_STAGE0_URL=http://widyu-stage0:5000`을 함께 넣는다. 주소만 넣으면 사전 검사가 배포를 거절한다. `COMPOSE_PROFILES`는 넣지 않는다.
2. 배포한다. ver3가 뜨지 않아도 API 배포는 성공으로 끝나므로, 배포 로그에 `widyu-stage0 did not become healthy`가 없는지와 서버의 `docker ps`에서 `widyu-stage0`가 healthy인지 확인한다.

끄기:

1. Bitwarden에서 `STAGE0_IMAGE`와 `AI_STAGE0_URL`을 함께 지우고 배포한다. API가 전송을 멈춘다.
2. 배포는 이미 떠 있는 ver3 컨테이너를 내리지 않는다. 서버에서 아래를 실행한다. 30초는 판정 상태를 저장하고 끝날 시간이다.

```bash
docker stop -t 30 widyu-stage0 && docker rm widyu-stage0
```

판정 상태는 `widyu-prod_stage0_data` 볼륨에 남아 다시 켜면 이어진다. 주소를 지운 동안에는 탈퇴 회원의 자료 삭제 요청도 ver3로 가지 않으므로([LLD-0225](lld/LLD-0225-withdrawn-member-ai-forget.md)), 끈 채로 둘 때는 볼륨에 남은 탈퇴 회원 자료를 따로 처리한다. 전송만 급히 멈추려면 `AI_STAGE0_URL`만 지우고 배포한다.

## 장애 확인과 수동 복원

docker logs widyu-api-prod와 docker logs widyu-nginx-prod로 원인을 확인하되 로그의 개인정보와 토큰을 외부에 공유하지 않는다. 이전 릴리스 디렉터리에서 아래를 실행한다. 환경변수는 실제 이전 이미지와 도메인 값으로 지정한다.

```bash
export PROD_ENV_FILE=/home/ec2-user/.env
export DOCKER_IMAGE_NAME=조직/운영이미지
export IMAGE_TAG=이전_40자리_커밋_SHA
export PROD_DOMAIN=운영도메인
bash scripts/docker/prod-up.sh
```

위 명령은 현재 .env를 그대로 쓴다. 실패한 배포가 환경 파일도 바꿨고(로그의 `was replaced.`) 직전 값으로 돌아가야 하면, 마지막 줄 대신 아래를 실행한다. 직전 파일의 사본을 다시 검증한 뒤 .env와 바꾸고, 바꾸기 전 .env는 .env.previous에 남긴다.

```bash
cp -p /home/ec2-user/.env.previous /home/ec2-user/.env.next-restore
PROD_ENV_CANDIDATE=/home/ec2-user/.env.next-restore bash scripts/docker/prod-up.sh
```

다음 배포는 Bitwarden 값으로 .env를 다시 쓴다. 복원한 뒤 Bitwarden의 잘못된 값도 고친다. 직전 파일은 한 벌뿐이므로 원인을 고치지 않은 채 값을 바꿔 가며 다시 배포하지 않는다.

이전 API와 admin 산출물·Nginx 설정이 함께 복원된다. DB가 이전 앱과 호환되는지 먼저 확인한다. down -v 또는 clean.sh로 복원하지 않는다. 일반 prod-down.sh/logs.sh 대신 동일 project-name widyu-prod와 --env-file, 두 Compose 파일을 명시해야 정확한 프로젝트를 대상으로 한다.

## 인수조건

- 개인 IP가 바뀐 네트워크에서도 SSM 관리 접속과 Grafana 포트 포워딩을 확인한다. 상시 개인 SSH 규칙은 두지 않는다.
- 선택한 Actions 배포 접속 경로를 실제로 확인한다. 현재 SSH 워크플로에는 SSM 전환이 미구현이며 내 IP /32만으로는 자동 배포할 수 없다.
- prod는 datasource/FCM/S3 설정을 포함하고 스키마를 자동 변경하지 않는다.
- ARM64 이미지를 SHA로 식별하며 API와 admin은 같은 커밋에서 빌드한다.
- 빌드·테스트·필수 설정·인증서 실패 시 배포를 실패로 종료한다.
- 환경 값 받기나 사전 검증에 실패하면 서버의 기존 .env가 바뀌지 않는다(LLD-0227).
- API 교체 시 Redis 및 모니터링 데이터 볼륨을 유지하고 Prometheus·Grafana·Loki와 수집기를 기본 기동한다.
- 릴리스 정적 검사는 깨끗한 체크아웃의 Java 위반도 탐지하며 모니터링 준비 상태 실패 시 배포를 실패로 종료한다.
- Nginx는 운영 도메인·인증서를 사용하고 health 외 actuator 및 Swagger를 공개하지 않는다.
- health 제한 시간 초과는 workflow 실패이며 이전 릴리스로 수동 복원할 수 있다.
- 실서버에서 로그인, 앨범 업로드/영상 처리, WebSocket 재연결, admin, 승인된 결제 검증과 메모리·CPU 크레딧을 확인한다.

LLD: 환경 파일 생성과 교체는 [LLD-0227](lld/LLD-0227-prod-env-from-bitwarden.md)을 따른다. 나머지는 N/A — 도메인 모델·API 계약 변경 없는 배포 설정 작업이다. 릴리스 정적 검사 통과를 위한 Java 정리는 기존 분기와 DTO 생성 경로를 동등한 구현으로 바꾼 리팩터링이며, API·DB 스키마 계약을 변경하지 않는다. 실제 운영 배포 및 DB 변경은 이 코드 작업에 포함하지 않는다.
