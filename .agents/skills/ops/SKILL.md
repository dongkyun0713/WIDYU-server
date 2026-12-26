---
name: ops
description: WIDYU 운영 서버의 상태, 지표, 로그, DB를 읽기 전용으로 확인한다. 「운영 서버 괜찮아?」, 「5xx가 왜 났나」, 「메모리가 부족한가」, 「인증서 갱신이 됐나」, 「어떤 알림이 울렸나」 같은 요청에 사용한다.
---

# ops

운영 서버(`https://widyu.store`)를 `scripts/ops/`의 스크립트로 조회해 질문에 답한다. 서버를 바꾸지 않는다.

## 접속 전제

- 22번 포트는 닫혀 있다. SSM 터널을 거치는 SSH로만 들어간다. 접속 설정은 저장소 밖의 `~/widyu-prod-env/ssh_config`에 있고 AWS 인증이 필요하다.
- 다른 접속 명령을 쓰려면 `WIDYU_PROD_SSH`에 넣는다. 기본값은 `ssh -F $HOME/widyu-prod-env/ssh_config widyu-prod`다.
- 접속에 실패하면 터널과 AWS 인증 상태를 사용자에게 알린다. 22번을 열거나 다른 경로로 우회하지 않는다.

## 스크립트

| 명령 | 보여 주는 것 |
| --- | --- |
| `bash scripts/ops/prod-status.sh [분]` | 컨테이너 상태와 재시작 횟수, 메모리와 스왑, 디스크, health, 인증서, 최근 N분(기본 10분) API ERROR 수 |
| `bash scripts/ops/prod-prom.sh '<PromQL>' [--range 1h]` | 지금 값. `--range`를 주면 그 기간의 변화 |
| `bash scripts/ops/prod-logs.sh '<LogQL>' [--since 1h] [--limit 100]` | API(`widyu-api-prod`)와 판정 서버(`widyu-ai`, `widyu-stage0`) 로그. 30일 보관 |
| `bash scripts/ops/prod-db-ro.sh '<SQL>'` | 조회 전용 계정의 결과. SELECT, SHOW, EXPLAIN, DESCRIBE 한 문장. SELECT는 30초에 끊긴다 |

로그 레이블은 `service`, `level`(`ERROR`, `WARN`, `INFO`), `environment`다. `container` 레이블은 없다. DB 조회 계정은 동시에 3개까지만 접속하므로 여러 조회를 한꺼번에 돌리지 않는다.

기간 단위는 `s`, `m`, `h`, `d`다. 조회문은 작은따옴표로 감싼다. 출력 시각은 따로 적힌 것을 빼면 한국 시간이다.

## 절차

1. `prod-status.sh`로 전체 상태를 먼저 본다. 「확인 실패」는 정상이 아니라 확인하지 못했다는 뜻이다.
2. 아래 예시에서 시작해 시간대와 조건을 좁힌다.
3. 확인한 값과 시각, 추정, 확인하지 못한 것을 구분해 보고한다. 조치가 필요하면 제안만 한다.

## 질문별 조회

### 5xx가 왜 났나

```bash
bash scripts/ops/prod-prom.sh 'sum by (uri, status) (increase(http_server_requests_seconds_count{job="widyu-api",status=~"5.."}[1h])) > 0'
bash scripts/ops/prod-logs.sh '{service="widyu-api-prod", level="ERROR"}' --since 1h --limit 50
bash scripts/ops/prod-logs.sh '{service="widyu-api-prod"} |= "<위에서 찾은 traceId>"' --since 1h
```

`increase`는 처음 생긴 시계열의 첫 건을 세지 못한다. 지표가 비어도 로그를 본다. API까지 오지 않은 502, 504는 Nginx 로그에만 있고 Loki에는 없다. 서버의 `docker logs widyu-nginx-prod`로 보되, 이용자 IP가 있으므로 상태 코드와 시각만 뽑는다.

### 메모리가 부족한가

```bash
bash scripts/ops/prod-prom.sh 'node_memory_MemAvailable_bytes / 1048576' --range 6h
bash scripts/ops/prod-prom.sh '100 * max(jvm_memory_usage_after_gc{job="widyu-api"})' --range 6h
bash scripts/ops/prod-prom.sh 'increase(node_vmstat_oom_kill[24h])'
```

여유 메모리 500MB 미만이 15분, GC 뒤 힙 85% 초과가 5분 이어지면 알림이 울린다. 컨테이너별 사용량과 재시작 횟수는 `prod-status.sh`에 있다.

### 인증서 갱신이 됐나

```bash
bash scripts/ops/prod-status.sh
bash scripts/ops/prod-prom.sh '(widyu_tls_cert_not_after_seconds - time()) / 86400'
bash scripts/ops/prod-prom.sh '(time() - widyu_tls_renew_last_success_seconds) / 3600'
```

차례로 남은 일수와 마지막 성공 뒤 지난 시간이다. 타이머는 매일 돌지만 인증서는 만료 30일 전부터 바뀐다. 만료일이 그대로여도 마지막 성공이 49시간 안이면 정상이다.

### 어떤 알림이 울렸나

보낸 알림의 내용은 Discord 운영 채널에 남는다. 서버에서는 Grafana 로그로 어떤 규칙이 언제 알림을 보냈는지 확인한다.

```bash
ssh -F ~/widyu-prod-env/ssh_config widyu-prod "docker logs --since 24h widyu-grafana-prod 2>&1 | grep -E 'Sending alerts to local notifier|Notify for alerts failed' | cut -c1-220"
```

`WIDYU_PROD_SSH`를 바꿔 쓰는 환경이면 앞의 `ssh … widyu-prod`를 그 명령으로 바꾼다. 시각은 UTC다. 울리는 동안 같은 규칙이 되풀이해 나오고 풀릴 때도 나온다. `Notify for alerts failed`는 Discord 전송이 실패했다는 뜻이다. `rule_uid`의 제목과 조건은 `monitoring/grafana/alerting-prod/rules.yml`에 있다. 지금도 조건에 걸리는지는 그 규칙의 `expr`을 `prod-prom.sh`나 `prod-logs.sh`로 조회해 확인한다.

### DB 값을 확인할 때

```bash
bash scripts/ops/prod-db-ro.sh 'SHOW TABLES'
bash scripts/ops/prod-db-ro.sh 'DESCRIBE member'
```

결과에 제목 줄이 없으므로 열 이름을 직접 적는다. `SELECT *`를 쓰지 않고 건수와 필요한 열만 읽는다. 큰 테이블은 `EXPLAIN`을 먼저 본다.

## 하지 말 것

- 서버의 파일을 만들거나 고치기.
- 컨테이너 재시작, 정지, 삭제와 배포 스크립트 실행.
- `/home/ec2-user/.env`, `.widyu-db-ro.cnf`, Firebase 파일, 컨테이너 환경변수(`docker inspect` 전체 출력, `docker exec … env`) 열람.
- 비밀번호, 토큰, 키 출력. 로그의 토큰 가림은 40자 이상만 잡으므로 짧은 비밀값은 그대로 나올 수 있다.
- 이름, 전화번호, 위치, 심박과 서버 IP를 이슈, PR, 문서에 옮기기. 저장소는 공개다.

## 변경이 필요할 때

사용자 승인을 받은 뒤 아래 경로로만 바꾼다.

| 바꿀 것 | 경로 |
| --- | --- |
| 환경 값 | Bitwarden 운영 프로젝트의 값을 바꾸고 Actions의 Deploy production을 실행한다. 서버의 `.env`는 배포가 덮어쓴다 |
| 코드, Nginx, 모니터링 설정 | PR을 머지하고 Deploy production을 실행한다 |
| AWS 자원 | `infra/aws/production.yml`을 고치고 CloudFormation 변경 세트에서 서버, DB, 버킷의 교체가 없는지 확인한 뒤 실행한다 |

절차는 [운영 배포 문서](../../../docs/production-deployment.md)와 [LLD-0231](../../../docs/lld/LLD-0231-prod-infra-cloudformation.md)에 있다.
