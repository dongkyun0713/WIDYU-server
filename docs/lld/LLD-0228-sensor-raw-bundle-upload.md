# LLD-0228: 센서 원문을 MySQL에 잠시 두었다가 5분 단위로 묶어 압축해 S3에 올린다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1300, 기본 꺼짐) |
| Issue | #1300 |
| 관련 ADR | [ADR-0030](../adr/ADR-0030-raw-sensor-batch-storage.md) 결정 1, 3, 6 개정(v3), [ADR-0043](../adr/ADR-0043-retention-purge-and-withdrawal-deletion.md), [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md) |
| 작성자 | Claude |
| 작성일 | 2026-12-24 (초안, 압축 추가, 구현 반영) |

## 1. 목적 / 배경

센서 묶음 1건마다 S3 객체 1개를 써서 저장 요청 요금이 워치 수에 비례한다. 워치 1명이 24시간 보내면 하루 46,080건(IMU 5초마다 17,280건, 심박 3초마다 28,800건)이고, 100명이면 월 약 622달러다. 저장 요청 수를 20분의 1 이하로 줄인다.

수신 때는 원문을 MySQL 임시 보관 표에 인덱스 행과 함께 커밋하고 `STORED`를 응답한다. 전용 스레드가 5분마다 회원, 스트림, 회차별로 원문을 이어 붙이고 gzip으로 압축해 객체 하나로 올린다. 저장 요청은 워치 1명의 1시간 기준 1,920건에서 24건으로 준다(80분의 1).

## 2. 범위

### In scope
- 변경 모듈: widyu-domain(`SensorBatch` 칸 2개, 새 엔티티 `SensorObject`, `SensorBatchRaw`), widyu-api
- IMU와 심박 묶음의 수신 저장, 묶음 올리기, 원문을 읽는 세 곳, 보존 기간 삭제, 탈퇴 삭제, 수동 철회 삭제 절차 문서
- S3 호출 지표, Flyway `V25`, 켜고 끄는 설정 하나

### Out of scope
- 이미 저장된 묶음당 1개 객체를 옮기는 일. 그대로 읽고 지운다
- API와 앱 변경. 요청, 응답, ACK 형식이 그대로다
- 버린 구간(`sensor_dropped_range`). 원문을 이미 DB에 두고 S3를 쓰지 않는다
- 앱의 묶음 주기 변경, 여러 서버에서의 중복 실행 방지(ADR-0023 단일 인스턴스 전제. 겹쳐 돌아도 자료가 깨지지 않는 근거는 5.2절)

## 3. 확인한 사실 (`origin/develop` `a86b9036`)

| 항목 | 현재 동작 | 근거 |
| --- | --- | --- |
| 수신 순서 | 검증 → 시계 매핑 등록(자기 트랜잭션) → 회차 귀속 → `findByBatchId` 중복 확인 → S3 PUT → 인덱스 INSERT. 서비스에 트랜잭션이 없다. UK 충돌이면 다시 조회해 해시가 같을 때만 `DUPLICATE` | `SensorBatchService.ingestImu` |
| 심박 | 위와 같고, S3 PUT과 인덱스 INSERT 사이에 샘플 저장과 AI 판정이 있다. 샘플이 인덱스보다 먼저다(ADR-0031 결정 4) | `HeartRateBatchIngest.ingest` |
| 회차 내보내기 | 닫힌 회차의 묶음을 시각순으로 하나씩 GET한다 | `RunExportAssembler.toSensorRecord` |
| 관리자 구간 내보내기 | 묶음 256개씩 스레드 32개로 하나씩 GET한다 | `SensorWindowExportService.writeExpanded` |
| 넘어짐 판정 | 방금 받은 묶음은 메모리에서 충격만 찾는다. 원문은 충격 15~60초 뒤에 `[첫 충격 − 300초, 최대 충격 + 15초]`의 워치 묶음 전부를 한 스레드로 하나씩 GET한다. 5초 묶음이면 약 63번이다 | `FallAssessmentService.readWindow` |
| 보존 기간 삭제 | `sensor_batch` 1,000행의 `s3_key`를 `DeleteObjects`로 지운 뒤 성공한 행만 지운다 | `RetentionPurgeService.deleteObjectsThenRows` |
| 탈퇴 삭제 | **접두사 삭제가 아니다.** `sensor_batch.s3_key` 목록을 삭제 작업 큐에 넣는다. 행이 없는 객체는 남는다(LLD-0187 5.5절이 수용한 한계) | `WithdrawnMemberPurgeRepository.sensorObjectKeys` |
| 수동 철회 삭제 | 세 번째 삭제 경로다. 운영자가 **회차 단위, 스트림 단위**로 `s3_key`를 골라 지운다 | `docs/operations/study-withdrawal-procedure.md` |
| 주기 작업 | 분산 잠금이 없다. 공용 `@Scheduled` 스레드 수는 CPU 수이고 위급 알림 발송이 1초마다 같은 곳에서 돈다. 외부 호출이 긴 작업은 전용 단일 스레드를 쓴다(`Stage0Sender`, `FallAssessmentService`) | `SchedulerConfig` |
| 스키마 변경 | dev와 prod 모두 앱 기동 때 Flyway가 적용하고 Hibernate는 `validate`다. local만 `update`다. Flyway도 앱 데이터소스를 쓰므로 `socketTimeout` 60초가 걸린다 | `application-dev.yml`, `application-datasource.yml` |

## 4. 데이터 모델

`V25__sensor_raw_bundle.sql`. 운영 DB는 아직 없다.

```sql
ALTER TABLE sensor_batch
  ADD COLUMN sensor_object_id bigint DEFAULT NULL,
  ADD COLUMN object_offset int DEFAULT NULL;
ALTER TABLE sensor_batch ADD KEY idx_sensor_batch_object (sensor_object_id);

-- 여러 묶음의 원문을 담은 S3 객체 하나. 이 행이 그 객체의 유일한 목록이다.
CREATE TABLE sensor_object (
  sensor_object_id bigint NOT NULL AUTO_INCREMENT,
  created_at datetime(6) NOT NULL,
  updated_at datetime(6) NOT NULL,
  member_id bigint NOT NULL,
  object_key varchar(255) NOT NULL,
  uploaded_at_ms bigint DEFAULT NULL,   -- NULL이면 아직 올리는 중
  PRIMARY KEY (sensor_object_id),
  KEY idx_sensor_object_member (member_id),
  KEY idx_sensor_object_uploaded (uploaded_at_ms)
);

-- 아직 S3에 없는 원문. 올리고 나면 행이 사라진다.
CREATE TABLE sensor_batch_raw (
  sensor_batch_id bigint NOT NULL,
  payload mediumblob NOT NULL,
  PRIMARY KEY (sensor_batch_id)
);
```

묶음 하나의 원문 위치는 세 상태 중 하나다.

| 상태 | `s3_key` | `sensor_batch_raw` 행 | `sensor_object_id`, `object_offset` |
| --- | --- | --- | --- |
| 옛 객체(묶음당 1개) | 값 있음 | 없음 | NULL |
| 임시 보관 | `''` | 있음 | NULL 또는 배정됨 |
| 묶음 객체 | `''` | 없음 | 값 있음 |

객체 형식은 키 끝으로 구분한다. 옛 객체와 설정을 껐을 때의 객체(`.json`)는 원문 그대로이고, 묶음 객체(`.bin.gz`)는 원문을 이어 붙여 gzip으로 압축한 것이다. **`object_offset`과 `byte_size`는 압축을 푼 바이트 기준이다.** `Content-Encoding`은 붙이지 않는다. SDK나 중간 계층이 저절로 풀면 받은 바이트가 달라진다. `uploadBytes`와 `downloadBytes`는 받은 배열을 그대로 보내고 돌려준다.

- 길이 칸은 만들지 않는다. `byte_size`가 이미 원문 길이다.
- **`s3_key`를 NULL 허용으로 바꾸지 않고 빈 문자열을 쓴다.** NULL 허용 변경은 표를 다시 만든다. 200만 행으로 재니 70초가 걸려 Flyway 연결의 60초 제한을 넘고, 배포 중 기동이 실패할 수 있다. 칸 추가는 0.4초, 인덱스 추가는 2.9초였다(로컬 Mac, 11절). 개발 서버의 시간은 미확인이다.
- `sensor_object_id`에 FK를 두지 않는다. 삭제 조건(5.4절)이 참조가 남은 객체를 막는다.

## 5. 처리 흐름

### 5.1 수신

`sensor.raw-bundle.enabled=true`일 때 바뀌는 것은 「S3 PUT 뒤 인덱스 INSERT」 한 곳이다.

1. 검증, 시계 매핑, 회차 귀속, 중복 확인은 그대로다.
2. 새 빈 `SensorRawStore.save(...)`가 한 트랜잭션에서 `sensor_batch`와 `sensor_batch_raw`를 넣는다. S3를 부르지 않는다.
3. 커밋 뒤 `STORED`를 응답한다. 넘어짐 충격 찾기, 활동 상태, ver3 버퍼는 지금처럼 커밋 뒤에 돈다.
4. UK 충돌이면 두 행이 함께 롤백되고, 지금처럼 트랜잭션 밖에서 다시 조회해 `DUPLICATE`나 거부로 답한다. 진 요청이 S3에 고아 객체를 남기던 일(ADR-0030 대안 3)은 없어진다.

심박은 샘플 저장과 판정이 끝난 뒤 이 저장을 한다. 샘플이 인덱스보다 먼저라는 순서는 그대로다. 샘플 저장 뒤에 죽으면 `STORED`가 나가지 않았으므로 앱이 다시 보내고, 샘플은 UK로 건너뛴다.

끄면 지금처럼 묶음마다 PUT하고 `s3_key`를 채운다.

### 5.2 묶음 올리기

새 빈 `SensorRawBundler`가 전용 단일 스레드에서 5분 간격(`scheduleWithFixedDelay`)으로 돈다. 설정이 꺼져 있어도 돌아 남은 임시 보관분을 비운다. 예외를 밖으로 내지 않는다.

주기마다 다음을 한다.

1. `uploaded_at_ms`가 NULL인 객체(앞 주기에 끝내지 못한 것)를 먼저 3~4단계로 끝낸다.
2. **배정(트랜잭션 1).** 배정되지 않은 임시 보관 행을 `sensor_batch_id` 순으로 20,000개까지 읽어(원문은 읽지 않는다) 회원, 스트림, 회차(`run_id`)로 나눈다. 묶음 1,000개나 압축 전 4MB에서 객체를 끊는다. 객체마다 한 트랜잭션으로 회원 행을 잠그고(탈퇴 삭제가 객체 키를 읽은 뒤 새 객체가 생기지 않게 줄 세운다) `sensor_object` 행을 넣고 `sensor_batch`에 객체 번호와 시작 위치를 적는다. 키는 `sensor/{memberId}/{stream}/{uuid}.bin.gz`이다.
3. **올리기(트랜잭션 없음).** 배정된 묶음의 원문을 읽어 `payload_sha256`과 대조하고, 적어 둔 시작 위치에 놓고, JDK `GZIPOutputStream`으로 압축해 `uploadBytes`로 PUT한다. 배정 뒤 지워진 묶음의 자리는 0으로 남아 나머지 위치가 어긋나지 않는다. DB 커넥션을 쥐지 않는다.
4. **마무리(트랜잭션 2).** `uploaded_at_ms`를 적고 임시 보관 행을 PK로 지운다. 객체 행이 이미 사라졌으면(그 사이 탈퇴 삭제) 같은 트랜잭션에서 그 키를 삭제 작업 큐에 넣는다. PUT이 실패로 끝났을 때도 객체 행이 없으면 같은 키를 큐에 넣는다. 응답만 놓치고 객체는 저장됐을 수 있다.
5. 읽은 행이 20,000개였으면 2단계부터 되풀이한다.

**왜 PUT 전에 배정을 커밋하는가.** 객체 키에 내용 해시만 넣으면 재시도가 같은 객체를 쓴다는 보장이 없다. PUT 뒤 죽고 다시 돌 때는 새 묶음이 더 들어와 내용과 해시가 달라지고, 앞 객체는 어느 행에도 적히지 않은 채 원문을 담고 남는다. 배정을 먼저 커밋하면 구성이 고정되어 같은 키에 같은 원문을 다시 쓰고, 모든 객체가 올리기 전부터 삭제 목록에 있다.

**압축 결과는 같은 입력이면 같다.** Java의 gzip 머리글에는 시각이 들어가지 않는다. JDK가 바뀌어 압축 바이트가 달라져도 풀면 같은 원문이고 위치도 압축 전 기준이라, 재시도가 앞 객체를 덮어써도 읽기 결과는 같다.

**왜 회차와 스트림으로 나누는가.** 수동 철회 삭제가 회차와 스트림 단위다. 섞으면 객체 일부만 지울 수 없다. 회원만으로 묶으면 요청이 절반(160분의 1)으로 더 줄지만, 워치 100명에서도 차이는 월 약 4달러다.

**중간에 죽었을 때**

| 죽은 시점 | 남는 상태 | 복구 |
| --- | --- | --- |
| 수신 커밋 전 | 아무것도 없음. `STORED`가 나가지 않았다 | 앱 재전송 |
| 수신 커밋 뒤, 응답 전 | 임시 보관 | 앱 재전송은 `DUPLICATE`, 다음 주기가 올린다 |
| 배정 커밋 뒤, PUT 전 | 객체 행 있음, 올린 시각 NULL, 원문은 DB | 다음 주기가 같은 키로 PUT |
| PUT 뒤, 마무리 전 | 위와 같고 S3에 객체가 있음 | 같은 키에 같은 원문을 다시 PUT |
| 마무리 커밋 뒤 | 묶음 객체 | 없음 |

**실패 처리.** PUT 실패는 WARN(회원 ID, 객체 번호, 오류 종류만)을 남기고 다음 객체로 간다. 원문은 DB에 남는다. 세 번 이어 실패하면 S3 장애로 보고 그 주기를 끝낸다(5초 제한 × 수백 개를 기다리지 않는다). 횟수 제한 없이 다음 주기에 다시 한다. 임시 보관 원문이 해시와 다르면 ERROR를 남기고 올리지도 지우지도 않는다. 이 실패는 세 번에 세지 않는다. 세면 깨진 객체 셋이 앞에서 모든 올리기를 막는다.

배정된 묶음이 올리기 전에 모두 지워졌으면 객체 행을 지우고 키를 삭제 작업 큐에 넣는다.

두 프로세스가 겹쳐 돌면 `UPDATE ... WHERE sensor_object_id IS NULL`의 반영 건수가 고른 건수와 달라 한쪽 배정이 롤백된다. 올리기가 겹치면 같은 키에 같은 원문을 두 번 쓴다.

### 5.3 읽기

새 빈 `SensorRawReader.read(List<SensorBatch>, Executor)`가 입력과 같은 순서로 원문을 돌려준다. 세 읽는 곳이 모두 이것을 쓴다.

1. `s3_key`가 있으면 그 객체 전체를 읽는다(옛 자료).
2. 나머지는 `sensor_batch_raw`를 PK 목록으로 한 번에 읽는다.
3. 거기 없으면 `sensor_object_id`, `object_offset`을 **DB에서 다시 읽는다.** 앞서 조회한 엔티티는 배정 전 값일 수 있다. 마무리 트랜잭션이 「행 삭제」를 배정 커밋 뒤에 하므로, 임시 보관에 없으면 배정 값은 반드시 보인다.
4. 객체마다 한 번만 GET해 키가 `.gz`로 끝나면 압축을 풀고 `[object_offset, object_offset + byte_size)`를 잘라내고 `payload_sha256`과 대조한다. 압축이 깨졌거나 해시가 다르면 예외다. 일부만 돌려주지 않는다.

범위 읽기(Range)는 쓰지 않는다. 세 곳 모두 이어진 시간의 묶음을 함께 읽으므로 객체 전체(압축 전 IMU 약 410KB, 심박 약 50KB)를 한 번 받는 편이 요청 수가 적다. 압축 객체는 중간부터 읽을 수도 없다.

| 읽는 곳 | 바뀌는 점 |
| --- | --- |
| 넘어짐 판정 | 창 전체를 한 번에 읽는다. GET 약 63번이 0~2번이 된다. 최근 5분은 대부분 DB에 있다 |
| 관리자 구간 내보내기 | 지금의 256개 조각마다 한 번. 옛 객체는 지금의 스레드 32개를 그대로 쓴다 |
| 회차 내보내기 | 묶음 256개씩 끊어 읽는다. 회차를 닫은 직후에도 임시 보관분을 읽으므로 빠지지 않는다 |

### 5.4 삭제

**보존 기간 삭제.** `RetentionTarget`에 한 줄을 더한다. 순서는 `SENSOR_BATCH` 바로 뒤다.

- `SENSOR_BATCH`: 옛 키가 있는 행만 S3에서 먼저 지운다. 빈 키는 S3 호출에서 빼고 행만 지운다. 임시 보관에 남은 원문은 딸린 삭제 문장으로 먼저 지운다.
- `SENSOR_OBJECT`: `created_at` 30일, 참가자 제외 조건은 `sensor_batch`와 같다. 추가 조건은 「가리키는 `sensor_batch` 행이 없음」이다. 기존 `objectKeyColumn` 경로가 S3를 먼저 지우고 성공한 행만 지운다.
- 참조 확인은 `(SELECT MIN(sensor_batch_id) ... WHERE sensor_object_id = ...) IS NULL`로 쓴다. `NOT EXISTS`는 MySQL 8.0이 인덱스 전체를 훑는 계획을 골랐다(약 195만 행). 이 식은 객체마다 인덱스를 한 번 찾는다(11절).
- 빈 키는 `DeleteObjects`에도 삭제 작업 큐에도 넣지 않는다.
- 한 객체의 일부 묶음만 기간이 지난 경우 묶음 행이 먼저 사라지고 객체는 마지막 묶음까지 지워진 뒤 지워진다. 객체는 묶음보다 최대 5분 늦게 만들어져, 03:30 정리의 경계에 걸린 객체는 하루 늦게 지워진다.
- `dry-run`에서는 묶음 행이 남아 있어 `sensor_object` 대상이 0건으로 세진다.

**탈퇴 삭제.** 키 목록에 `sensor_object.object_key`를 더하고, 단계에 `SENSOR_BATCH_RAW`(`sensor_batch` 앞)와 `SENSOR_OBJECT`(뒤)를 넣는다. 회원 행을 지워도 되는지 보는 `MemberRepository.countOwnedContentFlag`에도 `sensor_object`를 더한다.

**수동 철회 삭제.** `study-withdrawal-procedure.md`에 대상 회차의 `sensor_object_id`와 `object_key` 캡처, `sensor_batch_raw`와 `sensor_object` 삭제와 검증을 더한다. 대상 회차에 임시 보관 행이 없고 객체의 `uploaded_at_ms`가 모두 찬 뒤 시작한다.

### 5.5 설정과 지표

| 설정 | 기본값 | 뜻 |
| --- | --- | --- |
| `sensor.raw-bundle.enabled` (`SENSOR_RAW_BUNDLE_ENABLED`) | `false` | 켜면 새 묶음을 임시 보관으로 저장한다. 읽기, 삭제, 올리기는 설정과 상관없이 늘 동작한다 |

주기(5분), 객체 상한(1,000개, 4MB), 읽는 수(20,000)는 상수다.

| 지표 | 종류 | 뜻 |
| --- | --- | --- |
| `s3.request{op=put\|get, result=ok\|error}` | Timer | `uploadBytes`, `downloadBytes`의 호출 수와 시간. 지금 이 둘은 센서만 쓴다. SDK 내부 재시도는 한 번으로 세진다 |
| `sensor.raw.store{mode=object\|staged}` | Timer | 수신에서 원문과 인덱스를 저장하는 구간. 심박 판정 시간은 넣지 않는다 |
| `sensor.raw.bundle.bytes{stage=raw\|stored}` | Counter | 올린 객체의 압축 전과 후 바이트. 둘의 비가 실제 자료의 압축률이다 |
| `sensor.raw.staged.rows` | Gauge | 임시 보관 행 수(주기 끝에 갱신) |
| `sensor.raw.staged.oldest.age` | Gauge(초) | 가장 오래된 임시 보관 행의 나이. 정상은 약 5분 이하 |
| `sensor.raw.bundle.idle` | Gauge(초) | 마지막으로 주기를 끝낸 뒤 지난 시간. 스레드가 멈추면 앞의 두 값이 굳으므로 필요하다 |

Grafana 경보는 「가장 오래된 행 30분 초과 또는 주기 끝 뒤 30분 초과」 한 개를 더한다.

### 5.6 격리

수신은 지금의 센서와 심박 실행기에서 그대로 돌고 S3를 기다리지 않는다. 올리기는 스레드 하나, DB 커넥션 최대 하나를 쓰고 PUT 중에는 커넥션을 쥐지 않는다. 공용 `@Scheduled`를 쓰지 않는 이유는 개발 서버의 스케줄러 스레드가 CPU 수대로 1개라, 객체 수백 개를 올리는 동안 위급 알림 발송이 멈추기 때문이다.

## 6. 예외 / 에러 처리

새 에러 코드는 없다.

| 상황 | 응답과 상태 |
| --- | --- |
| 켠 상태에서 DB 저장 실패 | 두 행 모두 롤백. 지금의 인덱스 INSERT 실패와 같게 앱이 다시 보낸다 |
| 켠 상태에서 S3 장애 | 수신은 계속 `STORED`. 원문이 DB에 쌓인다. 워치 100명이면 하루 약 13GB다. 경보로 알린다 |
| 끈 상태에서 S3 장애 | 지금과 같은 `FILE_UPLOAD_FAILED` |
| 읽을 때 해시 불일치, S3 실패 | 예외. 내보내기는 요청 전체 실패, 넘어짐 판정은 `FAILED`로 세는 지금 동작 |

## 7. 인수조건 (Acceptance Criteria)

- [x] 1. 켠 상태에서 IMU와 심박 묶음을 보내면 `STORED`이고, 응답 시점에 `sensor_batch`와 `sensor_batch_raw` 행이 커밋돼 있으며 S3 PUT이 0번이다.
- [x] 2. `STORED` 뒤 애플리케이션 컨텍스트를 닫고 같은 DB로 새로 띄워도 원문이 보낸 바이트와 같게 읽히고, 이어 올리기가 끝난다(실제 MySQL).
- [x] 3. 공백, 필드 순서, 한글, 모르는 필드가 든 원문이 세 상태 모두에서 보낸 바이트와 같고 `payload_sha256`, `byte_size`와 일치한다.
- [x] 4. 같은 `batch_id`와 같은 원문은 임시 보관 중에도, 올린 뒤에도 `DUPLICATE`이고 행이 늘지 않는다. 원문이 다르면 거부한다. 동시 요청도 같다(실제 MySQL).
- [x] 5. 워치 1명의 1시간분(IMU 720건, 심박 1,200건)을 5분씩 넣고 주기를 돌리면 PUT이 24번이다.
- [x] 6. 한 객체에 다른 회원, 다른 스트림, 다른 회차의 묶음이 섞이지 않는다.
- [x] 7. 배정 뒤, PUT 뒤에 각각 실패시키면 다음 주기가 같은 키에 같은 바이트를 올리고 모든 묶음이 읽힌다. 그 사이 새 묶음이 들어와도 같다.
- [x] 8. S3가 계속 실패해도 수신은 `STORED`이고 원문이 남는다. 이어 세 번 실패하면 그 주기가 끝난다. 복구 뒤 모두 올라간다.
- [x] 9. 회차 내보내기, 구간 내보내기, 넘어짐 판정 요청의 결과가 옛 객체, 임시 보관, 묶음 객체, 셋이 섞인 입력에서 같다.
- [x] 10. 묶음 목록을 읽은 뒤 원문을 읽기 전에 올리기가 끝나도 원문이 읽힌다.
- [x] 11. 보존 기간 삭제 뒤 기간이 지난 묶음의 행, 임시 보관, 객체가 없다. 기간이 남은 묶음이 든 객체와 실증 참가자의 객체는 남는다. S3 삭제가 실패한 객체의 행은 남는다.
- [x] 12. 탈퇴 삭제 뒤 그 회원의 `sensor_batch`, `sensor_batch_raw`, `sensor_object` 행이 없고 옛 키와 묶음 객체 키가 모두 삭제 작업 큐에 있다. 올리는 도중 객체 행이 지워졌으면 그 키도 큐에 들어간다.
- [x] 13. 끄면 새 묶음은 묶음당 1개 객체로 저장되고, 남은 임시 보관분은 다음 주기에 올라간다.
- [x] 14. 빈 MySQL에 V1~V25를 적용하면 Hibernate 검증을 통과한다.
- [x] 15. 5.5절 지표가 기록되고, 로그에 원문과 센서 값이 없다.
- [x] 16. `./gradlew :backend:widyu-api:test`가 통과한다.
- [x] 17. 압축한 묶음 객체에서 읽은 원문이 공백과 필드 순서가 다른 본문, 한글, 모르는 필드에서 보낸 바이트와 같다.
- [x] 18. 같은 배정을 두 번 올려도 읽기 결과가 같다.
- [x] 19. 압축이 깨진 객체를 읽으면 예외이고, 다른 객체에 든 묶음의 결과에 섞이지 않는다.

## 8. DB 부담과 비용

워치 1명의 하루는 46,080건, 원문 약 132MB다(IMU 6.8KB는 2026-12-23 실기기 확인값, 심박 500바이트는 가정). 아래는 일회용 MySQL 8.0.44에서 잰 묶음 1건당 값(11절)에 하루 건수를 곱한 것이다.

| 하루 | 10명, 지금 | 10명, 변경 | 100명, 지금 | 100명, 변경 |
| --- | --- | --- | --- | --- |
| 수신 트랜잭션(평균) | 5.3/초 | 같음 | 53/초 | 같음 |
| redo | 1.2GB | 3.6GB | 12GB | 36GB |
| binlog(`FULL`, 기본값) | 0.6GB | 3.6GB | 5.9GB | 36GB |
| binlog(`MINIMAL`) | 0.6GB | 1.9GB | 5.9GB | 19GB |
| 데이터 파일 쓰기 | 3.0GB | 12.5GB(평균 0.15MB/초) | 30GB | 125GB(평균 1.5MB/초) |
| 임시 보관 원문(5분치) | 0 | 4.6MB | 0 | 46MB |

- **임시 보관은 쌓이지 않는다.** 주기를 되풀이해도 표 파일이 약 15MB에서 멈췄다(1,600건씩). ADR-0030 대안 1과 다른 점이다. 원문을 30일 두면 100명에서 약 400GB다.
- **커밋 수가 늘지 않는다.** 원문이 인덱스 행과 같은 커밋에 실린다. 저장 시간은 로컬에서 p50 0.74ms에서 0.85ms로 늘었다. 대신 S3 PUT 한 번을 기다리지 않는다.
- **부담은 binlog에 있다.** 기본값 `FULL`은 지운 행과 고친 행 전체를 다시 적어, 올리기만으로 묶음당 3.8KB가 더 생긴다. `MINIMAL`은 44바이트다.
- **개발 서버의 binlog 보관은 기본 30일이다.** 설정하지 않고 켜면 워치 10명에서 약 110GB까지 쌓인다. 켜기 전에 `docker-compose.dev.yml`의 MySQL에 `--binlog-row-image=MINIMAL`과 `--binlog-expire-logs-seconds=259200`(3일)을 넣는다. 운영 RDS는 파라미터 그룹에서 `binlog_row_image=MINIMAL`로 만든다.
- **스냅숏에는 최대 5분치 원문만 들어간다.** 시점 복구용 로그에는 모든 원문이 보관 기간만큼 남는다. 보관 7일이면 100명에서 늘어나는 양은 `MINIMAL` 약 93GB, `FULL` 약 214GB다.

| 월 비용(24시간 착용) | 10명 | 100명 |
| --- | --- | --- |
| S3 저장 요청, 지금 | 62달러 | 622달러 |
| S3 저장 요청, 변경 | 0.8달러 | 7.8달러 |
| RDS 백업 증가(7일, `MINIMAL`), 상한 | 0.9달러 | 9달러 |

단가는 AWS 공개 요금표(2026-12-24 조회, 서울): PUT 1,000건 0.0045달러, RDS 백업 GB당 월 0.095달러다. 시점 복구 로그가 백업 용량으로 청구된다는 것은 추정이고, 무료 몫은 빼지 않았다.

## 9. 전환, 되돌리기, 한계

**켜기 전에 할 일.** 기본값이 꺼짐이라 머지와 배포는 아래를 기다리지 않는다.

1. 10절 미결정 1~3번을 정한다.
2. 설정을 끈 채 배포해 `s3_request_seconds_count{op="put"}`, `sensor_raw_store_seconds{mode="object"}`, 센서 ACK, CPU의 전 기준값을 하루 이상 모은다.
3. MySQL binlog를 바꾼다. 지금 값은 `SELECT @@binlog_row_image, @@binlog_expire_logs_seconds;`로 본다.
   - 개발 서버: `docker-compose.dev.yml`의 MySQL `command`에 `--binlog-row-image=MINIMAL`, `--binlog-expire-logs-seconds=259200`을 더한다. MySQL 컨테이너가 다시 만들어지므로 서비스가 잠시 끊긴다. 바꾸기 전에 디스크 여유(`df -h`)를 본다.
   - 운영 RDS: 파라미터 그룹에서 `binlog_row_image=MINIMAL`로 만들고, 자동 백업 보관 기간을 정한다.
4. `/home/ec2-user/.env`에 `SENSOR_RAW_BUNDLE_ENABLED=true`를 넣고 API를 다시 띄운다.
5. 10분 뒤 `sensor_raw_staged_oldest_age_seconds`가 약 300초 이하로 오르내리는지, `sensor_raw_bundle_bytes_total`이 느는지, CPU가 전보다 크게 늘지 않았는지 본다. CPU가 문제면 끈다.

**되돌리기.** 설정을 끄면 새 묶음부터 지금 방식이다. **한 번이라도 켠 뒤에는 PR 1(12절)보다 앞선 코드로 되돌리지 않는다.** 그 코드는 빈 `s3_key`를 읽지 못하고 묶음 객체를 지울 줄 모른다. PR 1에 압축을 푸는 읽기가 들어 있어 PR 1 배포본까지는 되돌려도 읽기와 삭제가 된다. 다만 올리기 작업이 없어 임시 보관분이 DB에 그대로 남는다.

**한계**
- `STORED` 뒤 S3에 올라가기까지(보통 5분, S3 장애면 그동안) 원문은 MySQL 한 곳에만 있다. 앱이나 DB 프로세스가 죽어도 남지만(`innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`), DB 디스크를 잃으면 백업 시점 뒤의 원문이 사라진다. 인덱스 행은 지금도 같은 조건이다.
- 원문이 DB 로그와 백업에도 남는다. 30일 뒤 삭제와 탈퇴 30일 뒤 삭제 시점에는 로그 보관이 30일보다 짧으면 이미 없다. 수동 철회 삭제는 그보다 빠를 수 있어 절차서에 적는다.
- 탈퇴 삭제가 객체 행을 지운 뒤 PUT이 끝나고, 마무리 전에 프로세스가 죽으면 객체가 남는다. 탈퇴 30일 뒤까지 올리지 못한 원문이 있어야 생기는 일이라 받아들인다.
- 수신 경로가 가벼워져 #1299의 대기열 넘침이 줄지는 재 봐야 안다. CPU 합계는 로컬에서 늘지 않았지만(11.1절) 1 vCPU 개발 서버에서는 재지 않았다.

## 10. 대안과 미결정 사항

| 대안 | 판단 |
| --- | --- |
| Redis에 임시 보관 | 버림. AOF가 1초 단위라 응답한 묶음을 잃을 수 있고, 운영 메모리 256MB를 인증, 위치와 나눠 쓴다 |
| 서버 디스크 파일 | 버림. 인덱스 행과 한 트랜잭션으로 묶이지 않고, 서버가 여러 대가 되면 다른 서버가 읽지 못한다 |
| 내용 해시 키, 배정 없이 PUT | 버림. 재시도 때 구성이 달라져 목록에 없는 객체가 남는다(5.2절) |
| 응답을 1~2초 미루고 여러 회원을 한 객체로 PUT | 버림. DB 원문이 필요 없지만 한 객체에 여러 회원이 섞여 탈퇴, 철회 삭제를 할 수 없고 센서 스레드가 그동안 묶인다 |
| 압축하지 않고 올리기 | 버림. 요청 수를 줄인 뒤에는 보관 요금이 더 크다(100명, 30일이면 압축 전 약 400GB, 월 약 10달러). 읽을 때 해시를 대조하므로 받은 바이트가 그대로 복원된다 |
| 원문을 MySQL에 계속 저장 | 버림(ADR-0030 대안 1 유지). 100명에서 30일치 약 400GB다 |
| 임시 표를 번갈아 쓰고 `TRUNCATE` | 버림. 삭제 기록을 줄이지만 `MINIMAL`로 묶음당 44바이트라 표 두 개를 둘 이유가 없다 |

미결정 사항(Open Questions):

- [ ] 1. 원문이 최대 5분(S3 장애 때는 더 길게) MySQL 한 곳에만 있는 것을 받아들이는가.
- [ ] 2. 개발 MySQL의 binlog 설정 변경과 재시작 시점. 개발 서버 디스크 크기는 미확인이다.
- [ ] 3. 켜는 시점. 워치 10명까지는 월 62달러 이하라 급하지 않다.
- [ ] 4. 이 작업과 별개로 보존 기간 삭제의 하룻밤 상한(30만 행)은 워치 7명이 24시간 보내는 양(약 32만 행)부터 모자란다. 실제 삭제를 켜기 전에 올려야 한다.

## 11. 측정 근거

2026-12-24, Mac의 Docker `mysql:8.0`(8.0.44, 버퍼 풀 1GB, 그 밖은 기본값)에 V1~V24와 4절 스키마를 적용했다. 앱 코드가 아니라 SQL 프로시저로 넣었다. IMU 3건(6,800바이트), 심박 5건(500바이트) 비율로 회원 10명, 1,600건을 한 주기로 세 번씩 반복했다. 값은 `Innodb_os_log_written`, `Innodb_data_written`, `SHOW BINARY LOGS`의 차이를 건수로 나눈 것이고, 시간을 적는 측정용 표의 쓰기가 양쪽에 똑같이 들어 있다.

| 묶음 1건당(바이트) | 인덱스 행만(지금) | 임시 보관 수신 | 올리기의 DB 처리 |
| --- | --- | --- | --- |
| redo | 2,646 | 5,540 | 2,271 |
| binlog `FULL` | 1,288 | 4,129 | 3,790 |
| binlog `MINIMAL` | 1,285 | 4,126 | 44 |
| 데이터 파일 쓰기 | 6,510 | 17,690 | 9,520 |

- 1,600건의 배정과 마무리 SQL은 0.21~0.27초였다(PUT 제외).
- 수신 4개를 동시에 돌리며 올리기를 15번 되풀이했을 때 6,000건이 모두 저장되고 모두 배정됐다. 행 잠금 대기는 최대 5ms였고 교착은 없었다.
- `sensor_batch` 약 200만 행(행과 인덱스 합쳐 932바이트)에서 칸 추가 0.37초, 인덱스 추가 2.91초, `s3_key` NULL 허용 변경 69.97초.

### 11.1 앱으로 잰 전후 비교

2026-12-24, 같은 Mac에서 구현한 앱(Flyway 스키마, 힙 512MB, 실제 S3 SDK)에 k6로 워치 100명의 묶음(IMU 5초, 심박 3초)을 11분 보냈다. S3는 지연 30ms의 루프백 대역이고 실제 버킷에는 쓰지 않았다. 부하 시작 60초 뒤부터 약 607초를 재 묶음당 값으로 나눴다. 회차마다 DB와 앱을 새로 띄웠다.

| 항목 | 끔 1회차 | 끔 2회차 | 켬 1회차 | 켬 2회차 | 켬, `MINIMAL` |
| --- | --- | --- | --- | --- | --- |
| 저장 구간 평균(ms) | 39.4 | 40.2 | 4.2 | 4.3 | 4.1 |
| 센서 ACK p95(ms) | 86 | 86 | 55 | 55 | 47 |
| API CPU(ms/건) | 10.59 | 10.96 | 9.43 | 9.93 | 9.42 |
| MySQL CPU(ms/건) | 3.67 | 3.48 | 4.03 | 3.86 | 3.76 |
| 두 CPU의 합(ms/건) | 14.26 | 14.44 | 13.46 | 13.79 | 13.18 |
| binlog(바이트/건, 심박 표본 등 포함) | 2,787 | 2,807 | 9,563 | 9,551 | 5,594 |
| S3 PUT(건) | 34,592 | 34,643 | 400 | 400 | 400 |
| 저장된 묶음과 복원된 묶음 | 34,592 / 34,592 | 34,643 / 34,643 | 34,627 / 34,627 | 34,616 / 34,616 | 34,634 / 34,634 |

- **MySQL CPU는 약 10% 늘고 API CPU는 약 10% 줄어 합은 약 5% 적었다.** 회차 사이 차이(최대 5%)와 비슷한 크기라 「늘지 않았다」까지만 말할 수 있다. 끈 상태의 S3 호출에 TLS가 없어 실제보다 가볍게 재졌다.
- 저장 구간과 ACK의 차이는 대역의 지연 30ms에 달려 있다. 실제 S3 지연이 다르면 달라진다.
- 켠 회차의 PUT 400건은 두 주기(100명 × 스트림 2개 × 2회)다. 주기가 돌기 전 마지막 묶음은 임시 보관에 남아 있었다.
- **압축(합성 자료):** 원문 96.7MB가 12.2MB(12.6%)가 됐다. IMU 객체는 428KB에서 57KB(13.2%), 심박은 54KB에서 4KB(7.8%)다. k6의 가속도는 좁은 범위의 난수라 실제 워치 자료의 압축률은 미측정이다. `sensor.raw.bundle.bytes`로 켠 뒤에 본다.
- 객체 하나를 압축하는 시간은 IMU p50 13.1ms(p95 18.3ms), 심박 0.3ms다. 워치 100명이면 5분마다 약 1.3초다.
- **강제 종료:** 워치 30명 부하 중 앱을 `SIGKILL`로 죽이고 같은 DB로 다시 띄웠다. `STORED` ACK 1,448건, 남은 행 1,448건, 해시까지 맞게 복원된 원문 1,448건이다.
- 실제 S3, RDS, 1 vCPU 개발 서버에서는 재지 않았다.

## 12. 구현

PR 두 개로 나눈다. 첫 PR에는 켜는 설정이 없어 단독으로 배포해도 저장 방식이 같다.

설계와 달라진 점: 압축을 푸는 읽기는 PR 1에 넣었다(9절 되돌리기). 개발 MySQL의 binlog 설정은 바꾸지 않고 9절 절차로 남겼다. 배정은 객체마다 한 트랜잭션이다.

| 순서 | 커밋 | 바꿀 파일 |
| --- | --- | --- |
| PR 1-1 | S3 호출과 저장 구간 지표 | `S3ServiceImpl`, `SensorBatchService`, `HeartRateBatchIngest` |
| PR 1-2 | 스키마와 엔티티 | `V25`, `SensorBatch`, `SensorObject`, `SensorBatchRaw`, 리포지토리, ERD |
| PR 1-3 | 세 상태를 읽는 `SensorRawReader`와 읽는 곳 전환 | `RunExportAssembler`, `SensorWindowExportService`, `FallAssessmentService` |
| PR 1-4 | 삭제 경로 | `RetentionTarget`, `RetentionPurgeService`, `WithdrawnMemberPurgeStep`, `WithdrawnMemberPurgeRepository`, `MemberRepository`, `study-withdrawal-procedure.md` |
| PR 2-1 | 임시 보관 수신과 설정 | `SensorRawStore`, `SensorBatchService`, `HeartRateBatchIngest`, `application-sensor.yml`, `docker-compose.yml` |
| PR 2-2 | 압축해 올리는 작업과 지표, 경보 | `SensorRawBundler`, `alert-rules.yml`, `docs/architecture/alerting.md` |
| PR 2-3 | 문서 | LLD-0041, 0047, 0050, 0051, 0108, 0136, 0187의 가리키는 문장, `backend/CLAUDE.md` |

테스트

| 테스트 | 인수조건 |
| --- | --- |
| `SensorRawReaderTest`(H2) | 3, 10, 17, 19 |
| `SensorRawBundlerTest`(H2, 메모리 S3 대역. PUT 수와 바이트를 확인하고 지점별로 실패시킨다) | 1, 5, 6, 7, 8, 12, 13, 15, 18 |
| `SensorRawBundleMySqlTest`(일회용 MySQL, 기존 `*MySqlTest`처럼 환경변수로 켠다) | 1, 2, 4 |
| 기존 `RunExportAssemblerTest`, `SensorWindowExportServiceTest`, `FallAssessmentServiceTest`에 세 상태가 섞인 입력 추가 | 9 |
| 기존 `RetentionPurgeServiceTest`, `RetentionPurgeRepositoryTest`, `WithdrawnMemberPurgeServiceTest`에 추가. 빈 키가 S3와 삭제 작업에 들어가지 않는지도 본다 | 11, 12 |
| `FlywayMigrationMySqlTest` | 14 |
| `S3ServiceImplTest` | 15 |

측정 결과는 11.1절에 있다. 개발 서버에서는 설정을 끈 상태와 켠 상태에서 같은 입력을 넣고 `s3.request{op=put}` 건수, `sensor.raw.store` 평균과 p95, 센서 ACK p95, API와 MySQL CPU를 비교한다. 부하 도구는 2026-12 개발 서버 수용 한계 측정의 k6 시나리오(워치 포함, 5분 주기가 두 번 이상 들어가게 15분 유지)를 쓴다. 개발 서버 실행은 사용자 승인 뒤에 한다.

## 13. 참고

- LLD-0041, LLD-0047, LLD-0050, LLD-0051, LLD-0091, LLD-0108, LLD-0136, LLD-0154, LLD-0187, LLD-0221
