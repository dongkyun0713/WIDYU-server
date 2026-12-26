# LLD-0231: 운영 서버의 AWS 자원을 CloudFormation 템플릿 한 장으로 만든다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1307) |
| Issue | #1307 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영 배포 워크플로와 [운영 배포 문서](../production-deployment.md)는 Docker가 설치된 Amazon Linux 2023 서버, RDS, S3 버킷이 이미 있다고 가정한다. 이 자원을 만드는 절차는 저장소에 없다. 콘솔에서 하나씩 만들면 설정을 검토하기 어렵고 같은 구성을 다시 만들 수 없다.

[`infra/aws/production.yml`](../../infra/aws/production.yml) 한 장으로 자원을 정의한다. 2026-12-26에 이 템플릿으로 운영 스택 `widyu-prod`를 만들었다. 과정은 6.1절, 아직 확인하지 못한 것은 10절에 있다.

## 2. 범위

### In scope
- `infra/aws/production.yml`(신규): 서버, DB, 버킷, 보안 그룹, IAM, 예산 알림
- 서버의 첫 부팅 스크립트: 스왑, Docker, Compose, 배포 경로

### Out of scope
- `deploy-prod.yml`의 접속 방식 변경. 여기서는 필요한 AWS 자원만 꺼진 상태로 준비한다
- 앱의 S3 접근 방식 변경(4절)과 사진 서명 주소(#1312, LLD-0232)
- DNS와 인증서. 운영 도메인이 미정이고, 인증서는 서버의 certbot이 받는다
- CloudWatch 경보, 백업 복원 시험

## 3. 자원과 입력값

### 자원 19개 (기본 15개, 배포 접속용 4개는 꺼짐)

| 묶음 | 자원 | 설정 |
| --- | --- | --- |
| 서버 | EC2, 네트워크 인터페이스, 고정 IP와 연결, 보안 그룹, IAM 역할과 인스턴스 프로파일 | `t4g.medium`, 암호화된 gp3 50GB, 80과 443만 공개. 역할에는 Session Manager 권한만 있다 |
| DB | RDS, 파라미터 그룹, 서브넷 그룹, 보안 그룹과 3306 규칙 | MySQL 8.4.13, `db.t4g.small`, 암호화된 gp3 20GB(자동 확장), 단일 AZ, 백업 7일, 비공개, 삭제 방지. 서버 보안 그룹에서 오는 3306만 받는다 |
| S3 | 버킷, 앱용 IAM 사용자 | 공개 차단 4개 모두 켬. 버전 관리 켬(#1321). 사용자 권한은 이 버킷의 객체 읽기, 쓰기, 삭제, 분할 업로드 중단과 목록 조회뿐이다 |
| 예산 | 월 예산 1개 | 실제 요금이 80%, 100%를 넘으면 메일을 보낸다. AWS 계정 전체 요금이 기준이다 |
| 배포 접속(`EnableDeploySsh=true`) | IP 목록, 22번 규칙, GitHub OIDC 공급자, 배포 역할 | 5절 |

파라미터 그룹은 `utf8mb4`, `utf8mb4_unicode_ci`, `Asia/Seoul`, `require_secure_transport=1`이다. 앱은 `MYSQL_SSL_MODE` 기본값 `REQUIRED`로 접속하므로 맞는다. MySQL 8.4의 `require_secure_transport` 기본값은 0이라 직접 켠다.

버킷에는 객체를 만료시키는 규칙이 없다. 있는 규칙은 끝나지 않은 분할 업로드의 조각을 1일 뒤 치우는 것뿐이고, 완성된 객체는 건드리지 않는다.

### 입력값

| 이름 | 기본값 | 넣는 값 |
| --- | --- | --- |
| `VpcId` | 없음 | 서울 리전의 기본 VPC |
| `ServerSubnetId` | 없음 | 기본 서브넷 하나 |
| `DbSubnetIds` | 없음 | 가용 영역이 다른 기본 서브넷 2개 이상 |
| `DbAvailabilityZone` | 없음 | DB를 둘 가용 영역. 서버 서브넷과 같은 영역을 고른다. 지정하지 않으면 RDS가 서브넷 그룹 안에서 임의로 골라 서버와 다른 영역이 될 수 있고, 만든 뒤에는 바꾸기 어렵다 |
| `ServerImageId` | 없음 | Amazon Linux 2023 표준 arm64 AMI ID(6절 1번) |
| `ServerKeyName` | 없음 | 미리 만든 EC2 키 페어 |
| `DbMasterPassword` | 없음 | 영문, 숫자, `_.~!#%^*+=-`로 16자 이상 41자 이하 |
| `BudgetEmail` | 없음 | 알림을 받을 이메일 |
| `ServerInstanceType` | `t4g.medium` | 부하 검증 뒤 올릴 때 `t4g.large`, `t4g.xlarge` |
| `DbInstanceClass` | `db.t4g.small` | 올릴 때 `db.t4g.medium` |
| `DbMaxStorageGb` | 500 | DB 자동 확장 상한. 요금은 늘어난 만큼만 낸다 |
| `DbMasterUsername` | `widyuadmin` | 관리자 계정 이름 |
| `BudgetMonthlyUsd` | 150 | 월 예산(달러) |
| `EnableDeploySsh` | `false` | 배포 접속 방식을 확정한 뒤 `true` |

`ServerSubnetId`, `ServerImageId`, `ServerKeyName`, `DbMasterUsername`은 만든 뒤 바꾸지 않는다. 바꾸면 CloudFormation이 자원을 새로 만들려고 한다. 스택을 갱신할 때는 이 표의 기본값이 아니라 스택에 들어 있는 기존 값을 그대로 쓴다.

입력값과 출력값의 설명은 영문으로 쓴다. 한글로 쓴 설명이 CloudFormation 콘솔에서 `??`로 깨져 보였다.

## 4. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| 네트워크 | 기본 VPC를 입력값으로 받는다. 자원이 늘지 않는다 | 새 VPC: 인터넷 게이트웨이, 서브넷 2개, 라우팅까지 약 9개가 늘고, DB를 남기려면 VPC도 남겨야 한다. 서버 한 대와 DB 한 대는 보안 그룹으로 나눠진다 |
| DB 비밀번호 | 화면에 가려지는 입력값(`NoEcho`). 사용자가 Bitwarden에서 만들어 넣는다 | RDS가 Secrets Manager로 관리: 비밀값 하나에 월 0.40달러다. 비밀값의 원본이 Bitwarden과 둘로 나뉘고, 자동 교체가 켜져 있어 `.env`의 고정 값과 어긋난다 |
| 앱의 S3 접근 | 버킷 한정 IAM 사용자만 만든다. 액세스 키는 사용자가 콘솔에서 발급한다 | 서버 역할: 장기 키가 없어지지만 앱을 고쳐야 한다. `S3Config`가 `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`로 `StaticCredentialsProvider`를 만들고 `validate-prod.py`도 두 값을 필수로 본다. 컨테이너가 역할 자격 증명을 받으려면 메타데이터 홉 제한도 1에서 2로 올려야 한다. 후속으로 둔다 |
| 스택을 지울 때 DB | 그대로 남긴다(`Retain`) | 스냅샷만 남기기(`Snapshot`): 자동 백업이 이어지지 않고 복원해야 다시 쓸 수 있다. 삭제 방지가 켜져 있으면 삭제가 실패한다 |
| AMI | ID를 직접 받는다 | 최신 AMI를 가리키는 SSM 매개변수: 새 AMI가 나온 뒤 스택을 갱신하면 ID가 바뀌고, `ImageId` 변경은 서버 교체다 |
| 고정 IP | 네트워크 인터페이스에 먼저 붙이고 서버를 켠다 | 서버에 직접 연결: 부팅 도중 IP가 바뀌어 첫 부팅 스크립트의 내려받기가 끊길 수 있다 |
| Compose | GitHub 릴리스 v5.8.1을 SHA-256으로 확인해 설치한다 | `dnf`: Amazon Linux 2023 저장소에 Compose 플러그인이 없다(컨테이너에서 확인) |
| RDS 마이너 버전 | 자동 업그레이드를 끈다. 검증한 8.4.13을 유지한다 | 켜기: 템플릿의 버전과 실제가 어긋난다. 끄는 대신 보안 패치를 직접 적용해야 한다(9절) |

## 5. 배포할 때만 22번 열기 (기본 꺼짐)

보안 그룹 규칙을 넣고 빼는 권한(`ec2:AuthorizeSecurityGroupIngress`)에는 포트를 제한하는 조건 키가 없다. 이 권한을 주면 배포 역할이 모든 포트를 열 수 있다.

그래서 22번 규칙은 템플릿이 고정으로 만들고, 허용할 IP는 관리형 접두사 목록(prefix list)에서 읽게 한다. 배포 역할은 이 목록 하나의 항목만 바꿀 수 있다. 목록이 비어 있으면 아무도 22번에 접속하지 못한다.

- 역할은 `repo:GB-able/WIDYU-server:environment:production`에서 온 요청만 받는다. 이 저장소는 GitHub의 기존 주체 형식을 쓴다(저장소 OIDC 설정에서 `use_immutable_subject: false`, 2026-12-26 확인). 저장소 이름을 바꾸거나 옮기면 형식이 바뀌므로 신뢰 조건을 고쳐야 한다.
- 워크플로는 `describe-managed-prefix-lists`로 현재 버전을 읽고, `modify-managed-prefix-list`로 러너 IP `/32`를 넣었다가 끝나면 뺀다. 실패해도 빼는 단계가 돌아야 한다.
- 남는 위험: 역할은 목록에 넓은 대역도 넣을 수 있다. 이때 열리는 것은 22번뿐이고 SSH 키가 있어야 접속된다.
- 계정에 같은 GitHub OIDC 공급자가 이미 있으면 갱신이 실패한다. 켜기 전에 IAM의 자격 증명 공급자 목록을 확인한다.

## 6. 만드는 절차

콘솔 리전을 서울(ap-northeast-2)로 맞춘다. 비밀값이 나오거나 들어가는 단계는 사용자가 직접 한다.

1. EC2 콘솔의 AMI 카탈로그에서 Amazon Linux 2023 표준 이미지의 64비트(Arm) AMI ID를 복사한다. 소유자가 Amazon인지 확인하고 minimal 이미지는 고르지 않는다. AMI ID는 화면에서 눈으로 옮기지 말고, 옮긴 ID로 이미지 상세 화면이 열리는지 확인한다.
2. EC2 키 페어를 만들고 개인 키를 보관한다. 키 페어를 스택 생성 화면을 연 뒤에 만들면 목록에 안 보이니 한 단계 갔다 돌아온다.
3. CloudFormation에서 새 스택을 만들고 템플릿을 올린다. 스택 이름은 버킷 이름의 앞부분이 되므로 `widyu-prod`처럼 소문자와 하이픈만 쓴다.
4. 입력값을 넣는다. 스택 실패 옵션은 「성공적으로 프로비저닝된 리소스 보존」을 고른다. 실패해도 만들어진 DB를 두고 고친 자원만 다시 시도할 수 있다.
5. IAM 자원 생성을 허용하고 만든다. 끝나면 스택의 종료 방지를 켠다.
6. 출력값을 옮긴다. `RdsEndpoint`는 `RDS_ENDPOINT`, `S3BucketName`은 `S3_BUCKET_NAME`, `S3BaseUrl`은 `S3_BASE_URL`, `ServerPublicIp`는 DNS와 GitHub `PROD_EC2_HOST`에 넣는다. `DB_NAME`은 `widyu`, `RDS_PORT`는 3306, `AWS_REGION`은 `ap-northeast-2`다.
7. IAM 콘솔에서 `AppS3UserName` 사용자의 액세스 키를 발급해 Bitwarden의 `AWS_ACCESS_KEY`, `AWS_SECRET_KEY`에 넣는다.
8. Session Manager로 서버에 들어가 앱용 DB 계정을 만들고 `RDS_USERNAME`, `RDS_PASSWORD`에 넣는다. Flyway가 테이블을 만들므로 이 DB의 전체 권한을 준다.

```sql
CREATE USER 'widyu_app'@'%' IDENTIFIED BY '<Bitwarden에서 만든 값>';
GRANT ALL PRIVILEGES ON widyu.* TO 'widyu_app'@'%';
```

첫 부팅 스크립트가 15분 안에 성공을 알리지 않으면 스택 생성이 실패한다. 원인은 서버의 `/var/log/cloud-init-output.log`에 남는다. 스크립트는 처음 한 번만 돈다. 템플릿의 스크립트를 고쳐도 이미 있는 서버에는 적용되지 않고 서버만 재시작된다.

### 6.1 실제 생성 결과 (2026-12-26)

- 콘솔이 템플릿을 받아들였고 자원 15개가 생성됐다. 배포 접속용 4개는 꺼 둔 상태다.
- 서버의 첫 부팅 스크립트가 성공 신호를 보냈다.
- 스택의 종료 방지를 켰다.
- `DbAvailabilityZone`은 서버와 같은 영역으로 넣었다. DB 관리자 계정 이름은 기본값 대신 다른 값을 썼다.
- 첫 제출은 사람이 AMI ID를 잘못 옮겨 입력값 검증에서 거절됐다. 이때 만들어진 자원은 0개였다. 실패한 스택의 업데이트로 값만 고쳐 이어 갔다. 1번의 확인 절차는 이 일 뒤에 넣었다.

이후 입력값과 출력값의 설명을 영문으로 바꿨다. `Resources` 절은 스택을 만든 템플릿과 같다. 고친 템플릿을 실제 스택에 다시 적용하거나 변경 세트로 확인하지는 않았다.

## 7. 지우는 절차와 남는 것

스택을 지우기 전에 `AppS3User`의 액세스 키를 콘솔에서 지운다. 템플릿이 만들지 않은 키가 있으면 사용자 삭제가 실패한다.

| 스택을 지워도 남는 것 | 이유 | 요금 |
| --- | --- | --- |
| RDS와 자동 백업 | 자료 보존 | 계속 나온다 |
| DB의 보안 그룹, 서브넷 그룹, 파라미터 그룹 | DB가 쓰고 있어 지울 수 없다. 3306 규칙은 없어져 접속은 막힌다 | 없음 |
| S3 버킷과 객체 | 자료 보존 | 계속 나온다 |
| 서버의 50GB 디스크 | Redis, 판정 서버 자료(`stage0_data`), 인증서, 로그가 들어 있다 | 계속 나온다 |

서버와 고정 IP는 없어진다. 고정 IP는 다시 받을 수 없으므로 DNS를 바꿔야 한다. 남은 자원까지 지우려면 자료를 옮긴 뒤 RDS 삭제 방지를 끄고 콘솔에서 하나씩 지운다. 같은 템플릿으로 다시 만들면 빈 DB와 새 버킷이 생기며 남은 자원에 자동으로 연결되지 않는다.

스택 생성이 실패해 되돌릴 때도 `Retain` 자원은 남을 수 있다. 실패한 뒤에는 RDS와 S3 목록을 확인한다.

## 8. 예상 월 비용 (730시간, 부가세 10% 별도)

| 항목 | 단가 | 월 |
| --- | --- | --- |
| EC2 `t4g.medium` | 0.0416달러/시간 | 30.4달러 |
| RDS `db.t4g.small` | 0.051달러/시간 | 37.2달러 |
| 서버 디스크 gp3 50GB | 0.0912달러/GB | 4.6달러 |
| 공인 IPv4 1개 | 0.005달러/시간 | 3.7달러 |
| RDS 저장 공간 20GB | 약 0.13달러/GB(**미확인, 가정**) | 약 2.6달러 |
| **고정 합계** | | **약 79달러** |

단가는 2026-12-23~24에 조회한 서울 리전 값이고 이번에 다시 조회하지 않았다. S3 요청과 보관, 인터넷 전송, DB 증가분은 사용량에 따라 더해진다. t4g는 평균 CPU가 기준선을 넘으면 추가 요금(vCPU 시간당 0.04달러)이 붙는다. IAM, 보안 그룹, 접두사 목록, 메일만 보내는 예산은 고정 요금이 없다.

## 9. 실패와 운영 시 주의

- **RDS 보안 패치는 자동으로 적용되지 않는다.** RDS 콘솔의 대기 중인 유지 관리 작업을 확인해 적용한다. 버전을 올리면 템플릿의 `EngineVersion`도 같이 고친다. 8.4.13의 RDS 표준 지원 종료일은 2027-11-17이다.
- DB 저장 공간은 늘어나면 줄일 수 없다. 자동 확장 뒤 템플릿의 `AllocatedStorage`(20)를 고치지 않는다.
- 버킷 버전 관리를 켠다(#1321, 처음 만든 스택에는 없었고 실제 스택 적용은 미확인). 앱이 지우거나 덮어쓴 객체는 옛 버전으로 남아 되찾을 수 있다. 실증 기간에는 자료를 지우지 않으므로 옛 버전 만료 규칙은 넣지 않는다. 그 대신 탈퇴 회원의 자료도 삭제 뒤에 옛 버전으로 남고, 보관 요금은 모든 버전에 붙는다. 앱의 삭제는 삭제 표시만 남기므로, 보존 기간 삭제(`RetentionPurgeService`)를 dry-run에서 실제 삭제로 바꾸기 전에 옛 버전까지 지우도록 고쳐야 한다. 지금 코드는 원문이 남은 채 목록 행을 지운다. 연구 철회 때 원문을 지우는 방법은 [철회 절차](../operations/study-withdrawal-procedure.md) 4절에 있다.
- 스택을 갱신할 때는 변경 세트에서 `Server`, `Database`, `Bucket`의 교체(Replacement)가 `True`가 아닌지 먼저 본다.

## 10. 인수조건 (Acceptance Criteria)

- [x] 1. `cfn-lint` 1.64.0이 서울 리전 기준으로 오류와 경고 없이 끝난다. `NoEcho` 대신 동적 참조를 권하는 W1011은 4절의 선택이라 DB 자원에서만 껐다.
- [x] 2. DB와 버킷, DB가 쓰는 그룹 3개의 `DeletionPolicy`와 `UpdateReplacePolicy`가 `Retain`이다. 버킷에 `Expiration`이 없다. 액세스 키 자원이 없고 출력에 비밀번호가 없다.
- [x] 3. 첫 부팅 스크립트를 `amazonlinux:2023` arm64 컨테이너에서 실행하면 Docker 25.0.18과 Compose v5.8.1이 설치되고, `ec2-user`가 `docker compose up --wait`를 실행할 수 있고, 배포 경로의 소유자가 `ec2-user`다. `systemctl`, `swapon`, `cfn-signal`은 대역으로 바꿨다.
- [x] 4. Compose 체크섬이 다르면 스크립트가 멈추고 실패 신호(`-e 1`)를 보낸다.
- [x] 5. `scripts/docker`의 배포 스크립트 테스트 25건이 Compose v5.8.1에서 통과한다.
- [x] 6. 실제 스택이 만들어진다. 2026-12-26에 자원 15개가 생성됐고 첫 부팅 스크립트가 성공 신호를 보냈다(6.1절).
- [ ] 7. 서버에서 스왑 2GB와 Docker, Session Manager 접속, DB의 TLS 접속, 앱 사용자의 S3 접근을 확인한다. **미확인.** 성공 신호는 스크립트가 끝까지 돌았다는 뜻이고, 서버 안에서 직접 본 것은 아니다.
- [ ] 8. `EnableDeploySsh=true`에서 GitHub Actions가 22번을 열고 닫는다. **미실행. 워크플로 구현이 필요하다.**

1번은 다음으로 다시 확인한다.

```bash
python3 -m venv /tmp/cfn && /tmp/cfn/bin/pip install cfn-lint==1.64.0
/tmp/cfn/bin/cfn-lint -r ap-northeast-2 -t infra/aws/production.yml
```

## 11. 미결정 사항 (Open Questions)

- [x] 1. **앨범과 프로필 사진을 운영에서 어떻게 보여 줄지.** 결정(사용자, 2026-12-26): 서버가 서명 주소로 내려준다. 버킷은 전부 비공개로 둔다. 구현은 #1312, 설계는 LLD-0232다. 두 앱은 `profile/`, `albums/`를 서명 없는 공개 주소로 열어 왔으므로([LLD-0194](LLD-0194-s3-private-prefixes-signed-read-url.md)), #1312가 운영에 배포되기 전에는 두 경로의 사진과 영상이 403이다. 버린 대안: 개발 서버처럼 두 경로만 공개 읽기로 연다.
- [ ] 2. **배포 접속 방식.** 제안: 5절의 방식. 확정하면 `EnableDeploySsh`를 켜고 워크플로를 고친다.
- [ ] 3. **`albums/staging/` 정리.** 운영 배포 문서와 LLD-0021은 이 경로의 7일 만료를 요구한다. 실증 기간에 자료를 지우지 않는다는 방침에 따라 넣지 않았다. 완료하지 않은 업로드의 임시 파일이 쌓인다. 제안: 실증이 끝난 뒤 넣는다.
- [ ] 4. **DB 자동 확장 상한 500GB와 월 예산 150달러.** 둘 다 입력값이다. 상한은 실증 기간과 워치 수에 맞춰 정한다. 예산은 고정 79달러에 워치 10명의 S3 요청 최대 추정 62달러를 더해 올림한 값이다.
- [ ] 5. **옛 버전 삭제 시점.** 실증이 끝난 뒤 탈퇴 회원의 자료를 포함한 옛 버전을 언제 지울지 정한다.

## 12. 참고

- [RDS for MySQL 버전](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/MySQL.Concepts.VersionMgmt.html), [TLS 강제](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/mysql-ssl-connections.require-ssl.html), [저장 공간 자동 확장](https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/USER_PIOPS.Autoscaling.html)
- [AWS::EC2::Instance](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-ec2-instance.html), [AWS::RDS::DBInstance](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-rds-dbinstance.html), [AWS::IAM::OIDCProvider](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-iam-oidcprovider.html), [DeletionPolicy](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-attribute-deletionpolicy.html), [스택 실패 옵션](https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/stack-failure-options.html)
- [Amazon Linux 2023 AMI](https://docs.aws.amazon.com/linux/al2023/ug/ec2.html), [표준 AMI의 패키지](https://docs.aws.amazon.com/linux/al2023/ug/amzn2-al2023-ami.html)
- [관리형 접두사 목록](https://docs.aws.amazon.com/vpc/latest/userguide/managed-prefix-lists.html), [EC2 권한과 조건 키](https://docs.aws.amazon.com/service-authorization/latest/reference/list_amazonec2.html), [GitHub OIDC](https://docs.github.com/en/actions/reference/security/oidc)
- [Secrets Manager 요금](https://aws.amazon.com/secrets-manager/pricing/), [Budgets 요금](https://aws.amazon.com/aws-cost-management/aws-budgets/pricing/), [EC2 요금](https://aws.amazon.com/ec2/pricing/on-demand/)
