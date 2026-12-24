# backend/CLAUDE.md

백엔드 도메인 지도·불변식·주의사항입니다. 공통 규칙·아키텍처 패턴은 루트 [CLAUDE.md](../CLAUDE.md)를 참조하세요.
상세 설계·의사결정은 [docs/lld](../docs/lld)·[docs/adr](../docs/adr)에 있으니 해당 도메인 작업 전 먼저 읽으세요.

## Core Domain Modules

`com.widyu.global`은 공통 인프라 (`config`, `security`, `websocket`, `aspect`, `error`, `filter`, `util`, `properties`, `infrastructure`). 도메인 패키지는 아래:

### `auth` — 인증
- Multi-provider OAuth (Apple/Naver/Kakao) + 로컬 SMS 인증
- 토큰 3종: Access(단기, `Bearer`) / Refresh(Redis TTL) / Temporary(회원가입 1회용, 30분)
- SMS 플로우: 발송 → 코드 검증 → Temporary Token → 회원가입 → JWT. Apple은 전화번호 별도 수집. → ADR-0002, LLD-0004
- **탈퇴 시 소셜 연동 해제는 트랜잭션 밖이다**: 탈퇴 트랜잭션은 `social_unlink_task`만 저장하고 `MemberWithdrawnEvent`를 발행한다. 커밋 뒤 리스너가 호출하고 실패하면 10분마다 최대 5회 재시도하며, 끝나면 oauthId·토큰을 지운다. 같은 이벤트로 Redis 위치 키도 지운다 → LLD-0059
- **보호자 탈퇴 API(`DELETE /api/v1/auth/guardians/withdraw`)는 보호자만 부른다**(`/api/v1/auth/**`가 `permitAll`이라 서비스가 유형을 확인한다). 탈퇴는 `member.withdrawn_at`을 채운다. 관리자 정지(`INACTIVE`)는 채우지 않으므로 탈퇴 회원은 이 칸으로 고른다. **어르신은 `DELETE /api/v1/members/seniors/me`로 바로 탈퇴한다**(유예 없음, `MemberWithdrawService.withdrawSenior`). 앱을 못 써 메일로 요청한 경우만 운영자가 본인 확인 뒤 `DELETE /api/v1/admin/members/seniors/{memberId}`로 같은 처리를 실행하고 감사 로그(`SENIOR_WITHDRAWN_BY_ADMIN`)를 남긴다: 한 트랜잭션에서 가족 보호자 모두에게 D01 알림 접수(가족을 끊고 이름을 가리기 전에 목록과 이름을 잡는다), 가족 연결 끊기(`family_id = null`), 위치 열람 기록과 위치 원본 즉시 삭제(실증 참가자도 예외 없음), 보호자 탈퇴와 같은 계정 정리(`eraseAccount`). 커밋 뒤 `MemberWebSocketSessions`가 그 회원의 STOMP 연결을 닫는다. REST는 `JwtAuthenticationFilter`, 재연결은 핸드셰이크가 비활성 회원으로 막는다. 열린 연결의 SEND는 활성 여부를 보지 않으므로 연결을 닫는 것이 수집 중단의 근거다 → LLD-0186

### `member` — 회원 (가족 도메인)
- `Member` + `MemberType`(SENIOR/GUARDIAN), `MemberRole`(ADMIN/USER/TEMPORARY)
- **가족 모델 (다중 시니어)**:
  - `Family`: 가족 그룹, `familyCode`(6자). 시니어 등록 시 자동 생성
  - `FamilyMembership`: 보호자-가족 연결. `isLeader`(방장)·`isRepresentative`(대표 비상연락처)·`nickname`
  - `SeniorProfile`: 시니어 프로필, `Family` FK, `inviteCode`(7자)
  - **핵심 불변식**: 회원 1명 = 가족 1개 (시니어 `SeniorProfile.family` FK / 보호자 `FamilyMembership` unique). 가족 1개에 시니어·보호자 다수 가능
- `PointHistory`: 적립(EARN)/사용(USE) 내역. → ADR-0003
- **보호자 쓰기 권한**: 부모님 추가, 수정, 삭제와 안심구역 추가, 편집, 삭제는 방장만(`verifyGuardianLeader`, `verifyLeaderAccess`). 약 복용, 걷기, 건강 일정 쓰기는 가족 보호자 모두(`verifyFamilyAccess`). 방장 여부는 캐시 없이 요청마다 `is_leader`를 읽는다 → LLD-0197

### `album` — 앨범
- 사진/영상 CRUD + S3. `AlbumLike`·`AlbumComment`(댓글+답글 2단계)·`AlbumView`·`AlbumUnlock`
- **불변식**: Feed 쿼리는 `status=ACTIVE`만 (PROCESSING 자동 제외). Status enum: ACTIVE/INACTIVE/DELETED/PROCESSING
- 비동기 업로드: 사진 즉시(sync) → 영상 `@Async`(FFmpeg 썸네일→S3→ACTIVE, 실패 시 DELETED). → LLD-0006·0012·0013, ADR-0004·0010·0011
- **저장하는 사진은 촬영 위치(EXIF GPS, XMP GPS)를 지운다**: 앨범 마무리는 staging을 읽어 위치가 있으면 지운 바이트를 PUT, 없으면 copy한다. multipart 사진은 `S3ServiceImpl.uploadFile`이 지운다. 재인코딩하지 않고 길이를 유지하며(`PhotoLocationStripper`), 형식을 모르거나 손상되면 원본 그대로 저장한다. 영상 위치는 아직 남는다 → LLD-0196
- 잠금해제: 50포인트, `AlbumUnlock`, 이후 영구 접근. 잠금 판정은 `AlbumPermissionService.isUnlockedFor` 하나다(보호자가 조회하는 경우와 시니어가 작성한 앨범은 잠기지 않음. 잠기는 것은 시니어가 보호자 작성 앨범을 볼 때). 잠금 전에는 좋아요·댓글 작성이 403 `ALBUM_UNLOCK_4031`이고 상세 `comments`가 빈 배열이다 → LLD-0021
- **카운터(좋아요·댓글·조회 수)는 `AlbumRepository`의 원자 UPDATE로만 바꾼다**. 엔티티 필드를 고쳐 저장하지 않는다. 좋아요·댓글은 카운터 UPDATE(앨범 행 배타 잠금)를 자식 INSERT보다 먼저 해 외래키 공유 잠금 교착을 피한다. `Album`은 `@DynamicUpdate`라 삭제·캡션 수정이 카운터를 덮지 않는다 → LLD-0099·0151

### `fcm` — 푸시 알림
- `@EventListener` 이벤트 아키텍처. `MemberNotificationSetting`(회원×카테고리 unique)
- 보호자 설정은 위듀케어 알림 정책서 2절의 스위치 14개다(`PushSettingGroup`, 선언 순서가 화면 순서, `section`이 묶음). 새 보호자 알림 타입은 이 중 하나에 매핑하고 `GENERAL`은 쓰지 않는다 → LLD-0175
- `FcmCategory`: ALL, ALBUM, TARGET, HEALTH_SCHEDULE, WALK, MEDICINE_SCHEDULE, HEART_MESSAGE, SAFE_ZONE, INCIDENT_SELF_CHECK
- 알림 목록 탭은 저장 카테고리가 아니라 `NotificationCenterFilter`(전체, 안 읽음, 메시지, 목표, 앨범, 위치(보호자만), 기타)다. v1 `/api/v1/fcm`과 v2 `/api/v1/notifications`가 같은 분류를 쓴다. 새 `NotificationType`은 `centerFilter`를 정해야 탭에 보인다. → LLD-0117
- 목록 항목의 `category`는 탭 값(`NotificationCenterFilter.categoryOf`), `icon`은 앱 내장 아이콘 종류(`NotificationIcon.of`)다. v1, v2가 같이 쓴다. 새 `NotificationType`은 생성자에 아이콘을 넣고 `NotificationTypeTest` 배정표에도 더한다. `image`는 사람 사진 아이콘과 푸시 이미지에만 쓴다 → LLD-0195
- **보호자가 끈 그룹의 알림은 접수(`FcmOutboxService.enqueue`) 때 센터 행도 만들지 않는다**. 판정은 발송과 같은 `FcmEligibility.settingAllows`다. 어르신 수신, 필수 그룹(`SAFETY` 보호자 전원, `SAFE_ZONE` 방장), `NONE`·`DATA_ONLY`·설정 그룹 없는 레거시는 판정하지 않는다. 접수 뒤 끄면 푸시만 취소된다 → ADR-0046, LLD-0171

- **어르신 탈퇴 알림 `SENIOR_WITHDRAWN`(D01)**: 「{시니어 이름} 님이 위듀를 탈퇴하셔서 안부 알림이 멈췄어요」를 가족 보호자 모두에게 보낸다. 안부(심박, 위치) 알림이 끊긴 사실이라 끌 수 없고(`PushSettingGroup.NONE`), 알림센터는 기타 칩이다. 어르신 화면이 없어 딥링크가 없다 → LLD-0186

### `pay` — 결제·포인트
- **불변식**: 결제는 포인트를 충전·환수하지 않는다(ADR-0029). 시니어 가입 시 100포인트 지급, 앨범 잠금해제 50포인트 차감. TossPayments 연동
- 결제 트랜잭션 경계·멱등성은 → LLD-0003·0015·0016·0017, ADR-0012
- 앨범 해제는 `READ_COMMITTED`에서 시니어 포인트 행을 먼저 잠그고(`refresh(..., PESSIMISTIC_WRITE)`) 중복을 확인한다. 같은 시니어의 동시 해제가 교착(503) 대신 `ALBUM_UNLOCK_4001`로 끝난다 → LLD-0069 (#1025)

### `goal` — 건강 목표
- `medicine`(복약 스케줄·알람 인증), `walk`(`SeniorProfile.defaultWalkGoal`: 500~10,000보, 정한 적 없으면 null #1003), `healthschedule`, `addressbookmark`, `home`(가족 멤버 조회)
- **걸음 수 연동 날짜 규칙**: 앱은 새 기기, 재설치 때 최근 7일을 한꺼번에 보낸다. 목표 시작일(목표를 처음 정한 날 = 첫 걷기 기록 날짜)보다 앞선 날짜는 기록, 포인트, 알림 없이 200 `achieved=false`로 받는다 → LLD-0182
- **목표 캘린더 월 범위**: 약 복용·걷기 월간과 건강 일정 캘린더는 이번 달(KST) 기준 앞뒤 12개월만 조회한다(400 `GOAL_4000`). 보호자의 약 복용 월간은 미래 달도 400(`GOAL_4001`). 검사는 `GoalMonthValidator` 한 곳이다(#1005)
- **복약 불변식**: 알람 ±30분 이내에만 인증 제출, 같은 날 동일 스케줄 중복 불가, 월별 준수율 통계. 회원당 종료되지 않은 알람은 최대 6개(생성 시 회원 행 잠금 뒤 검사, #932). 같은 시각의 종료되지 않은 알람은 하나만 둔다(생성, 시각을 바꾸는 수정 시 409 `MEDICINE_SCHEDULE_4090`, #982). → LLD-0007·0008·0009
- **오늘 복약 현황은 `TodayMedicationQuery` 한 곳에서 만든다**: 목표 홈(시니어, 보호자)과 홈 카드(시니어, 보호자)가 같이 쓴다. 오늘 유효한 일정의 인증만 남기고, 같은 일정에 인증이 여럿이면 가장 먼저 한 인증을 대표로 고른다. 다음 일정 고르기는 `TodayMedication.nextSchedule`이다. 화면마다 따로 집계하지 않는다(#1059)

### `heart` — 심박수 (독립 도메인)
- 심박 측정값 1건을 1초마다 수신 → AI(`POST /api/hr`) 1회 호출 → 즉시 판정·저장
- `alert=true`인 EMERGENCY 시 `HeartRateEmergency` 기록 + 보호자 FCM
- **AI 응답 중 `alert`·`level`을 판정에 쓰고 `reason`(서맥·빈맥 등 사유)은 받되 판정 기록 행에만 넣는다**. `layer`(L0 고정임계값/L1 개인기준선)·`baseline_source`는 계속 받지 않는다 — 개인화는 `context=REST`에서만 동작 → ADR-0035 결정 2
- REST(`HeartRateController`) + WebSocket(`HeartRateWebSocketController`) 이중 지원
  - 시니어 전송: `/app/heart-rate/send-single`(1건)
  - 보호자 구독 `/topic/heart-rate/{memberId}` / ACK `/user/queue/heart-rate/result`
  - 단건 경로만 지원하며 결과 ACK는 발신 세션에만 전달한다 → ADR-0017, LLD-0023
  - WebSocket 심박·센서 처리는 수신 스레드가 아니라 전용 실행기(`WebSocketExecutorConfig`, `websocket.executor.*`)에서 돌고 ACK는 처리 후 `WebSocketWorkDispatcher.sendToSession`으로 보낸다. 대기열이 가득 차면 실행하지 않고 발신 세션 `/user/queue/errors`에 `TEMPORARILY_BUSY`를 보낸다. 작업 중 예외는 `WebSocketExceptionHandler.handle`로 같은 로그 형식을 남긴다 → LLD-0091
- **위급 사이클**: 위험 감지 후 5분 유지, 그 안에 재감지되면 마지막 감지 기준 연장. "마지막 감지 + 5분" == "최근 5분 내 감지 존재"이므로 상태를 저장하지 않고 조회 윈도우로만 판정. **그래프 조회 범위 산정에만 사용**하며, `/emergency/recent`는 사이클과 무관하게 최근 15분 내 기록 유무만 반환
- **조회 범위 규칙**: 그래프는 응급 화면이므로 events·max·min·firstEmergency가 **진행 중인 사이클 시작 5분 전 ~ 현재**. 사이클 없으면 빈 배열. `emergencyHistory`는 전체 기간(위급 보관 180일)이고 한 줄이 위급상황 한 번이다: 위급 기록을 사이클과 같은 5분 간격 규칙으로 묶어 첫 감지 값을 싣고, count는 위급상황 수, `totalDuration`은 위급상황마다 첫 감지~마지막 감지를 더해 분 단위 올림(#1286). `location`은 위급상황 첫 감지를 저장하고 알림을 낸 뒤 Redis 최신 위치(위급 시각 ±5분)를 카카오 좌표→주소로 바꿔 그 행에만 채운다. 위치 원본은 더 저장하지 않아(ADR-0045) 조회할 때는 찾을 수 없다. 실패하거나 위치가 없으면 null(#1287). 갱신(`/graph/refresh`)은 `since` 지정 시 그 이후 신규 이벤트만, 미지정 시 최근 5개
- **배치 v2(#646)는 sensor 파이프라인을 탄다**: `stream: "hr"`로 같은 endpoint에 오고 원문은 S3, 봉투는 `sensor_batch`, 샘플은 `heart_rate_event`(+`accuracy`·`batch_id`)에 저장된다 → ADR-0031, LLD-0047
- **저장이 판정에 앞선다**: 값이 이상해도 저장하고(정책 1.2.1) AI가 실패하면 `UNKNOWN`으로 저장한 뒤 그 배치의 남은 샘플은 AI를 건너뛴다(단락). `bpm`이 1~299 밖이거나 `accuracy=UNRELIABLE`이면 저장만 하고 AI를 부르지 않는다
- 샘플은 `(member_id, measured_at)` UK로 멱등이라 재전송·단건 중복은 스킵된다. `measured_at`은 Asia/Seoul 환산이고 원 시각은 S3 원문과 인덱스 행에 남는다
- 수신한 단건 심박은 AI 판정 후 즉시 최신값에 반영한다.
- **「지금」의 심박은 최근 30초 안에 잰 값뿐이다**(`HeartRateFreshness`). 홈 카드 착용 여부, `/heart-rate/status`, 그래프 `current`가 같은 기준을 쓰고 그보다 오래되면 `UNKNOWN`·값 null이다. 위급 이력·그래프 이벤트·단건 전송 응답은 이 기준을 적용하지 않는다(#1023)
- **보호자의 `/heart-rate/status`는 지연 재생이다**: 조회자가 `GUARDIAN`이면 지금 − `heart.status.live-delay`(기본 10초) 이전에 잰 가장 늦은 `heart_rate_event`를 그 샘플의 저장 판정으로 준다. 워치가 5초 묶음으로 보내도 1초 조회마다 측정 시각이 1초씩 나아간다. 그런 샘플이 없거나 30초보다 오래됐으면 최신값으로 돌아간다. 어르신 본인 조회는 워치에 판정을 띄우므로 지연하지 않는다. 홈 카드, 그래프는 그대로다 → LLD-0198
- `heart_rate_event`는 보관 기간 정리(`retention`)가 30일 뒤 지운다. `retention.purge.dry-run`이 켜진 동안(기본)은 세기만 하고, 삭제 처리를 마치지 않은 실증 참가자의 행은 뺀다 → LLD-0136 (옛 심박 정리 제거 #650)
- AI: Docker `ryuchanghoon/widyu-ai-ver7:latest` port 5000, multi-arch. → LLD-0010·0019·0020, ADR-0008·0013·0014
- **본인 기준(낮, 밤 평소 값, 변동 폭, 기준이 선 날짜)은 `heart_baseline`에 둔다**. `ai.baseline-sync-enabled`(기본 false)를 켜면 `HeartRateAnomalyDetector`가 AI 요청마다 그 회원의 기준을 `baselines`로 싣고 응답의 `baselines` 중 바뀐 구간만 저장한다. 계산은 AI가 하고 서버는 저장만 한다(계산 주체는 미결정). 형식 오류, DB 실패가 판정을 막지 않고 기준 값은 로그에 남기지 않는다 → LLD-0208
- **ver3(0단계) 판정 서버로 원값을 보낸다(기록만)**: `ai.stage0.url`(`AI_STAGE0_URL`)이 있으면 워치 가속(g, UTC 초), 심박(`NO_CONTACT` 포함), 묶음마다 `wear_state`(없으면 `on_body`)로 정한 착용 한 행(`UNKNOWN`이면 없음), 시니어로 확인된 v2 위치(APPLIED, SKIPPED)의 시각, 속도, 정확도(좌표 없음, 모의 위치 제외)를 저장, 처리 직후 회원별 메모리 버퍼(`Stage0SampleBuffer`)에 넣는다. 넣기는 예외를 던지지 않는다. 전용 단일 스레드(`Stage0Sender`)가 `지금 − wait` 앞 표본만 `POST /api/stage0/ingest`로 보내고 200이면 지운다. 응답 판정은 쓰지 않는다. 주소가 비면 아무것도 하지 않는다. 버퍼는 단일 인스턴스, 재시작 때 유실 전제 → LLD-0220
- **배치 위급 판정은 `decision_record`에 한 줄 남고 그 `decision_id`가 FCM outbox 행을 타고 흘러간다**. 전송이 성공하면 그 판정의 `alert_delivered`·`alert_at_ms`가 채워진다. 단건 경로는 판정 기록을 남기지 않아 `decision_id`가 null이다 → LLD-0053
- **로그에 bpm 값·AI 응답 본문·판정 사유를 남기지 않는다** (#639, 정책 1.6.7·완료기준 C9-6). 사유와 심박 값이 사는 곳은 판정 기록 행뿐이다
- **착용 게이트**(`sensor.heart-ai.wear-gate-enabled`, 기본 false): 켜면 `on_body=false`이거나 `wear_state`가 `UNKNOWN`·`WORN_INVALID`·`PLANNED_NOT_WORN`·`ACTUAL_NOT_WORN`인 배치는 저장만 하고 AI를 부르지 않는다. 회차 배치는 `ABSTAIN`(`reason=WEAR_UNCERTAIN`, `decision_id=dec-ab-<batch_id>`), 단건은 착용 정보가 없어 판정하지 않고 DB 장애 때도 저하 알림 없이 예외를 낸다. 앱 #109 실기기 확인과 단건 트래픽 0(`heart.websocket.processing{path=single}`) 확인 뒤 켠다 → LLD-0126

### `sensor` — 원시 IMU 배치 (연구 수집, v2 형식)
- 워치·폰의 가속도·자이로 배치를 **재표본화 없이** 저장. 배치 1건 = S3 객체 1개(`sensor/{memberId}/{deviceId}/{stream}/{batch_id}-{sha256}.json`) + `sensor_batch` 인덱스 행 1개 → ADR-0030 v2, LLD-0041 v2
- **묶음 저장**(`sensor.raw-bundle.enabled`, 기본 꺼짐): 켜면 수신 때 S3를 부르지 않고 원문을 `sensor_batch_raw`에 인덱스 행과 한 트랜잭션으로 넣은 뒤 `STORED`를 준다(`SensorRawStore`). 전용 스레드 `SensorRawBundler`가 5분마다 회원, 스트림, 회차별로 이어 붙여 gzip으로 올린다. 객체 목록은 `sensor_object`이고 배정을 먼저 커밋한 뒤 올린다. 끄더라도 읽기, 삭제, 남은 원문 올리기는 돈다. 켜기 전 할 일은 LLD-0228 9절 → LLD-0228
- **원문은 `SensorRawReader`로만 읽는다.** `s3_key`가 빈 문자열이면 전용 객체가 없다는 뜻이라 키로 쓰지 않는다. `object_offset`과 `byte_size`는 압축을 푼 바이트 기준이다
- **원문 바이트 보존이 최우선**: 컨트롤러가 `@RequestBody byte[]`로 받아 바이트를 바꾸지 않고 저장한다. 재직렬화·정렬 금지. 묶음 객체는 gzip으로 압축하되 읽을 때 풀어 해시를 대조한다. `payload_sha256`·`byte_size`도 원문 기준. 꺼냈을 때 앱이 보낸 본문과 바이트 단위로 같아야 한다(지시서 B2)
- **멱등 키는 앱이 붙인 불변 `batch_id`(ULID)**. UK는 `batch_id`, S3 키는 `batch_id`와 원문 SHA-256을 함께 사용. 같은 `batch_id`와 같은 해시면 PUT 없이 `DUPLICATE`, 해시가 다르면 거부. 내용이 달라지는 재전송은 새 `batch_id` + `resend` 계보 6필드
- **불변식**: 나노초 시각(`anchor_elapsed_ns`·`t0_elapsed_ns`)은 **JSON 문자열**로 받는다(number면 `SENSOR_PAYLOAD_INVALID`). `dt_ns`는 길이 n−1·`0 < dt ≤ 4294967295`, 값 배열은 n행 3열. 시계 다섯 값은 원본 그대로 두고 `measured_at_start/end_ms`만 서버가 환산
- 가속도·자이로는 **한 배치에 오되 시간축이 독립**. `gyro: null`은 null로 저장(0 배열 금지 — AI가 정지로 읽는다). 생략인지 결측인지는 `collection_mode`로 가린다
- 기압은 같은 IMU 배치의 선택 축 `baro`(`t0_elapsed_ns`, `dt_ns`, `hpa` 소수)다. 원문에만 남고 `sensor_batch` 칸이 없다. 회차 내보내기는 원문 그대로, 기간 내보내기 `imu.csv`는 `sensor=baro` 행이다. 넘어짐 판정 요청에 창 안 기압을 싣는다(LLD-0221) → LLD-0212
- 시각을 단계별로 남긴다: `server_received` → `accepted` → `persisted` = `model_available_at_server`. 하나로 합치지 않고 소급하지 않는다(정책 1.1.5)
- S3 PUT은 처리 스레드에서 동기(`apiCallTimeout` 5s), 인덱스 INSERT는 그 뒤. WebSocket 경로의 처리 스레드는 센서 전용 실행기다(LLD-0091). 서비스에 `@Transactional` 없음. 무결성 예외는 `findByBatchId` 재조회 후 원문 해시까지 같을 때만 `DUPLICATE`
- **원시 센서값을 어떤 로그 레벨에도 남기지 않는다** (정책 1.6.7). memberId·stream·seq·accN·gyroN·result만
- 시계 매핑은 `clock_mapping` 테이블(기기 단위 UK `clock_mapping_id`). 같은 id에 다른 다섯 값·다른 기기면 409(`SENSOR_4090`). 등록은 S3 PUT 앞, 자기 트랜잭션 → LLD-0044
- **수집 설정 하달**: `GET /api/v1/sensor/config`가 설정 전체와 호출자 기준 `collectionMode`를 준다. 모드는 **열린 회차**로 정하고(있으면 그 회차의 `collection_mode`, 없으면 `sensor.config.default-collection-mode`) 회차 열기·닫기가 곧 전환 수단이라 변경 API가 없다. 배치가 실어 보낸 `collection_mode`·`gyro_mode`·`fs_hz_requested`가 지시값과 다르면 `config_mismatch=true`로 표시만 하고 **거부하지 않는다** → LLD-0046
- 본문 상한은 `sensor.max-payload-bytes`(기본 32768, `application-sensor.yml`)
 - `stream`으로 갈린다: `imu_watch`·`imu_phone`은 축 검증, `hr`는 심박 검증(1~60샘플·`ts_ms` 엄격 증가·`bpm 0`은 `UNRELIABLE`만·`location`/`context` 금지) 후 `HeartRateBatchService`로 넘긴다. 심박 인덱스 행은 축·충격·설정 대조가 null이고 `sample_count`를 쓴다
 - REST `POST /api/v1/sensor/batches`, WebSocket `/app/sensor/batches/send`(컨트롤러가 `Message<byte[]>`로 받아 같은 원문 바이트를 넘긴다) → ACK `/user/queue/sensor/result`의 `{batchId, seq, result}`. 검증 실패는 원문에서 `batch_id`·`seq`만 얕게 읽어 `REJECTED`, 못 읽으면 `/user/queue/errors`
 - `stream: "dropped"`(기기가 버린 `seq` 구간, 데이터 종류 `dropped_stream` 필수)와 옛 형식 `"imu_dropped"`(워치 IMU 전용, `imu_watch`로 저장)는 같은 endpoint로 와서 `sensor_batch`·S3가 아니라 `sensor_dropped_range`에 원문과 함께 저장한다. 사유는 목록 밖 값도 저장한다(기본 목록 `queue_overflow`, `enqueue_failed`, `expired`, 형식은 LLD-0166 3.1절). 멱등 키 `(member_id, session_id, from_seq)`, `batch_id`가 없어 응답 `batchId`·`seq`는 null → LLD-0124, LLD-0166
 - **활동 상태**: `imu_watch` 저장 직후 5초 구간마다 손목 가속도 크기의 정수 합계를 `activity_window`에 더하고 `REST`·`LOW`·`ACTIVE`를 다시 정한다(합계라 역순·늦은 묶음에도 결과가 같다). 빈 구간 행을 `ON DUPLICATE KEY UPDATE`로 먼저 만들고 있는 행만 시작 시각 오름차순으로 `FOR UPDATE`한다(`READ_COMMITTED`). 없는 행을 잠금 조회하면 빈자리 잠금 때문에 같은 새 구간 동시 INSERT가 교착했다(#1093). H2 테스트는 이 MySQL 문법을 JPA 저장으로 바꿔 돈다. 실패는 WARN만. `RECOVERY`·`IN_VEHICLE`은 심박에 붙일 때 계산한다. AI `context`로 보내는 것은 `sensor.heart-ai.activity-context-enabled`(기본 false)가 켜질 때만이며, AI가 고정 기준 유지(노션 3-1)를 배포·검증하기 전에는 켜지 않는다 → ADR-0042, LLD-0138

### `decision` — 판정 기록 (연구 수집)

- 낙상과 심박이 `decision_record` 한 표를 쓴다. 정책서 1.4.2 필수 10필드 + 창·알림·인과성 필드를 한 줄에 담는다 → ADR-0033, ADR-0035, LLD-0051·0053
- **실증 회차에 귀속된 배치에서 알림이 나간 건과 판정 못 한 건만 남긴다**. `run_id`가 없으면 연구 판정 행을 만들지 않는다. 위급(`ALERT`) 샘플마다 한 줄, 배치 안에 AI에 넘길 샘플이 하나도 없으면(`ABSTAIN_INSUFFICIENT_INPUT`) 배치당 한 줄. 정상·주의 판정은 행을 만들지 않고 `heart.decision{output=NO_ALERT}` 메트릭으로 건수만 센다. AI 호출 실패는 입력 부족이 아니라 판정기 장애라 기록하지 않는다
- **판정 사유(`reason`)와 그때의 심박 값(`hr_*`)은 이 행에만 둔다**. 로그·응답 DTO에 넣지 않는다(정책 1.5.5·1.5.11)
- **「알림」은 FCM 전송 성공으로 잰다**. 위급 판정의 outbox 행에 `decision_id`를 싣고 완료 지점(`FcmOutboxTransactions.finish`)에서 첫 성공을 `alert_id`·`alert_at_ms`에 적는다. 보호자가 여럿이어도 첫 성공만 남고 실패·만료면 `alert_delivered=false`로 남는다. 「구글이 받았다」는 「가족 단말에 떴다」의 근사다. 실제 폰 도착은 앱이 긴급 알림(data `deliveryId`)을 받는 즉시 `POST /api/v1/fcm/deliveries/{id}/received`로 알리고, 첫 값이 `fcm_outbox.device_received_at`과 `alert_device_received_at_ms`에 남는다. 비어 있으면 도착 미확인이다 → LLD-0181
- **넘어짐 판정은 서버가 찾은 충격으로 부른다**(`sensor.fall-ai.enabled`, 기본 꺼짐): `imu_watch` 저장 직후 1초 칸 최대 크기 1.8g 이상인 초를 찾아 60초 안은 한 사건으로 `fall_impact`에 묶는다(회원 행 잠금). 워치 `trigger`는 저장만 한다. 전용 단일 스레드(`fall-assess`)가 1초마다 가장 센 초 + 15초가 지난 사건을, 충격 뒤 11초까지의 워치 묶음이 저장됐으면 바로 아니면 + 60초에 한 번만 부른다(`PENDING → CALLED` 조건부 UPDATE 뒤 호출, 실패해도 다시 부르지 않음). 창은 `[첫 초 − 300초, 가장 센 초 + 15초]`, 요청에 워치 가속, 기압, 심박, 워치 화면 기록, `trigger{SERVER_ACC}`를 싣고, 기다린 시간은 판정 기록 `fall_peak_ms`로 남는다. 호출은 리다이렉트를 따라가지 않는 `fallAiRestTemplate`이고 200만 판정으로 읽는다 → LLD-0221
- **인과성 처리가 두 경로에서 다르다**. 낙상은 서버가 창을 정하므로 `feature_support_end_ms > input_cutoff_ms`면 설계 오류로 보고 예외를 던진다. 심박은 샘플 시각이 곧 창이라 기기 시계가 앞서면 그대로 기록하고 검사기가 신고하게 둔다
- 판정 행 **조립** 실패와 `ABSTAIN` 저장 실패는 WARN(예외 클래스명·batchId)만 남기고 심박 저장·보호자 알림을 계속한다. `ALERT` 저장은 심박 이벤트와 한 트랜잭션이므로 실패하면 해당 샘플 전체가 롤백되고 앱 재전송으로 회복한다
- 심박 `decider_id`·`decider_version`은 AI 응답에 없어 설정값(`sensor.heart-ai.*`)이다. AI 이미지 태그를 올릴 때 손으로 맞춘다

### `incident` — 위급 알림 뒤의 본인확인·사후 판정 (연구 운영)

- 위급(`ALERT`) 판정 하나가 사건 하나를 연다. `decision_id`가 UK라 같은 판정으로 두 번 열어도 한 건이다 → ADR-0035 결정 4~7, LLD-0054
- **판정 기록과 나눠 둔다**. `decision_record`는 「무엇을 보고 언제 그렇게 말했는가」이고 `incident`는 「본인이 뭐라고 답했고 보호자가 나중에 뭐라고 판정했는가」다(정책 1.8.1). 사후 판정 `outcome`이 실증의 지도학습 라벨이다
- **보호자 도달 시각은 여기 저장하지 않는다**. 그건 판정 기록의 `alert_at_ms`가 답한다(형식서 §3.7)
- 열기는 `HeartRateBatchService`(심박 `HR_ANOMALY`)와 `FallAssessmentService`(낙상 `FALL_SUSPECTED`)의 판정 저장 직후다. 둘 다 `try/catch`라 **사건을 못 열어도 심박 저장·보호자 알림은 그대로 간다**
- 여는 즉시 시니어 본인에게 확인 푸시(`FcmCategory.INCIDENT_SELF_CHECK`, `data.notificationType=SAFETY_SELF_CHECK`, `data.entityId={incidentRef}`, 딥링크 없음)를 보내고 상태를 `CHECKING`으로 둔다. 위듀 앱은 이 `notificationType`으로 본인확인 화면을 띄운다(LLD-0076 §11). 제목·본문에 건강값을 담지 않는다
- **무응답은 서버가 판정한다**. 심박 사건의 `respond_by_ms`는 처음 `opened_at_ms + 90초`(`sensor.incident.prompt-wait-sec`)이고, 시니어 앱이 확인 화면 수신 완료(`POST /api/v1/incidents/{id}/prompt-displayed`)를 보내면 `수신 시각 + 60초`(`self-check-sec`)로 옮긴다. 화면이 끝내 안 뜨면(휴대폰 꺼짐 등) 90초에 무응답이다. 넘어짐 사건도 같은 규칙이다 → LLD-0085, LLD-0223. `IncidentTimeoutScheduler`가 `sensor.incident.timeout-poll-ms`마다 마감 지난 사건을 사건별 새 트랜잭션에서 `ESCALATED`로 올리고 1차 게이트를 잡아 방장에게 알린다(심박 S04, 넘어짐 `FALL_EMERGENCY` S04-FALL). 3분 뒤 보호자 대응이 없으면 전원에게 2차(S06, S06-FALL)다(LLD-0077, LLD-0081). 넘어짐은 마감 안에 `OK`가 없으면(무응답, `HELP`, 늦은 `OK`) 마감 뒤에 알리고, `OK`면 보호자에게 아무것도 보내지 않는다. 넘어짐은 도움 요청처럼 5분 시간 창이 없다(2차, 2차 취소, 상태 조회). 기능 이전에 알림 없이 남은 넘어짐 사건은 V23이 닫았다
- **마감을 넘긴 `OK`는 응답만 남기고 상태는 `ESCALATED`다**. 스케줄러가 아직 돌지 않아 상태가 `CHECKING`이어도 마찬가지다 — `OK_CLOSED`로 적으면 무응답이던 사건이 정상 종료로 둔갑하고 그 뒤 스케줄러 대상에서도 빠진다. 보호자에게 이미 알림이 나간 사건을 「괜찮았던 일」로 되돌리면 그 알림을 설명할 자료가 없어진다
- **응답·사후 판정 저장은 리포지토리의 조건부 UPDATE 한 문장**이다(`respond`: `response is null`·`state <> RESOLVED` / `resolve`: `state <> RESOLVED`. 갱신 0건이면 409). 읽고 고쳐 저장하면 응답은 스케줄러의 벌크 `ESCALATED`와 경합해 stale 상태가 덮고, 사후 판정은 보호자 둘이 동시에 넣을 때 나중 요청이 앞선 라벨과 판정자를 덮는다. 사후 판정 조회는 **가족 접근 확인용**이고 종결 여부는 UPDATE 조건이 정한다
- API 4개: 시니어 응답(`POST /api/v1/incidents/{incidentId}/response`)·보호자 사후 판정(`.../outcome`)·가족 조회(`GET /api/v1/incidents?seniorId=&state=`, `@ValidateFamilyAccess`)·본인 대기 목록(`GET /api/v1/incidents/mine/pending`). 시니어 API는 본인 사건이 아니면 **404**(존재를 드러내지 않는다), 사후 판정은 서비스에서 `FamilyAccessService.verifyFamilyAccess`를 부른다
- **119는 서버가 신고하지 않는다**. 보호자가 신고 시각을 입력하고 서버는 그 사실만 적는다
- 응답 DTO에 bpm·판정 사유·좌표를 싣지 않고 로그에는 식별자와 건수만 남긴다
- 내보내기 `streams/incidents.jsonl`(기기 무관, 형식서 §3.7). 0건이면 파일을 만들지 않고 `streams_absent`에 `NO_DATA_IN_THIS_RUN`으로 신고한다
- **알림 기록 CSV**: 관리자 `GET /api/v1/admin/alert-records?from=&to=`(한국 시간, 최대 31일)가 심박·낙상 사건 한 건을 한 줄로, 그 사건을 연 판정 기록의 근거(심박·사유)와 판정 묶음의 착용 값을 left join해 내보낸다. 회차 없는 알림은 근거 칸이 빈다. 29~31칸은 확인 화면이 뜬 시각(`prompt_displayed_at_ms`), 서버 판정 시각, 보호자 폰 도착 시각이다. 32~42칸(#1267)은 기기 시계로 잰 응답 시각(`device_responded_at_ms`, 서버가 받아들인 첫 응답의 값, 고치지 않음), 화면 기기, 사후 판정자와 시각, 119 시각, 2차 알림 세 시각, 보호자 첫 대응(`incident_guardian_response`의 가장 이른 행, 같으면 id 순)이다. **앞 31칸의 순서와 이름은 바꾸지 않고 새 칸은 끝에 붙인다**(열 위치로 읽는 쪽이 있다). 보호자별 대응 전체는 `GET /api/v1/admin/alert-records/guardian-responses`다. 사건 표의 `guardian_response_*`는 쓰는 코드가 없어 읽지 않는다. 같은 칸을 회차 zip `diagnostics/alert_records.csv`, `guardian_responses.csv`로도 쓴다(`IncidentAlertExportService.runCsv`). 로그에는 행 수만 → LLD-0131, LLD-0188

### `study` — 실증 참여 기록 (연구 동의·보관 정책의 정본)

- 한 회원의 한 번의 국내 실증 참여를 `study_participation` 한 행으로 남긴다. **실증 참여 여부와 연구 보관 정책의 정본**이며 연구 회차가 이 행을 참조한다 → LLD-0052, 지시서 B 1.5
- 관리자 전용 `/api/v1/admin/studies/participations/**` (등록·조회·보관 계획 수정·철회·삭제 처리 기록). 이름·전화번호는 요청·응답·로그에 넣지 않는다
- `participation_id`는 **서버 발급**(`part-` + UUID hex). 같은 `study_id + member_id`의 ACTIVE 참여는 하나만 허용한다(409)
- **보관 날짜 셋은 전부이거나 전무다**(`identified ≤ pseudonymized ≤ research`). IRB 승인 전이라 못 정한 상태와, 일부만 정해 빠진 값이 무한 보관으로 읽히는 상태를 구분한다
- 등록·보관 계획 수정·철회·삭제 처리는 **같은 트랜잭션에서 `study_participation_history` snapshot**을 남긴다. 현행 행을 덮어써도 과거 보관 계획과 철회 범위가 사라지지 않는다
- 변경마다 **관리자 감사 로그**(`AdminAction.STUDY_PARTICIPATION_*`)도 남긴다. snapshot이 "무엇이 바뀌었나", 감사 로그가 "누가 바꿨나"를 답한다. detail에는 식별자만 담는다
- 철회는 **상태만 바꾼다**. 센서 원문·심박·위치의 실제 삭제는 서버가 하지 않으며, 운영자가 수동 삭제를 마치면 `deletion-processed`로 시각만 기록한다
- **종료는 `PUT .../{participationId}/end`로 종료일(`ended_on`, 한국 날짜)을 넣는다**. `ACTIVE`는 `ENDED`가 되고, `ENDED`에 다시 보내면 날짜만 고친다. 철회한 참여는 400, 날짜는 서명일부터 오늘(KST)까지. 열린 회차는 닫지 않는다 → LLD-0226

### `run` — 측정회차·기기 배정·마커 (연구 운영)
- 실증은 기기를 여러 참가자가 돌려 쓴다. 회차가 「누가·어떤 기기를·어디에 차고·언제부터 언제까지」를 묶어 자료 귀속의 다리를 놓는다 → LLD-0045, 지시서 B8
- 운영자는 **관리자 계정**으로 `/api/v1/admin/collection-runs/**`를 호출한다(`ROLE_ADMIN`, 기존 `/api/v1/admin/**` 인가 규칙)
- **불변식**: 회원당 열린 회차 1개(409), 기기는 한 번에 한 열린 회차에만 배정(409), 닫을 때 미해제 배정을 종료 시각으로 함께 해제, `data_policy=RETAIN`이면 보존 날짜 셋 필수·`identified ≤ pseudonymized ≤ research`(`product` 회차 요청값 검증)
- **연구 회차 게이트**: `collection_mode=research`(기본값)는 대상 회원의 **ACTIVE 참여 기록 없이 열 수 없다**. `participationId`가 없으면 `RUN_RESEARCH_PARTICIPATION_REQUIRED`, 회원이 다르면 `RUN_RESEARCH_PARTICIPATION_MISMATCH`, ACTIVE가 아니면 `STUDY_PARTICIPATION_NOT_ACTIVE` → LLD-0052
- 연구 회차는 `study_participation_id` FK만 저장한다. 연구 ID·동의 판·보관 값은 **요청을 믿지 않고 참여 기록에서 읽는다**. `CollectionRun`의 해당 getter가 참여 기록을 우선 읽으므로 응답·내보내기·자료 귀속이 모두 같은 값을 본다. 회차에 남은 중복 컬럼은 `product` 회차와 이 기능 이전 회차에만 쓰이며 운영 백필 후 제거한다
- **마커는 정답 라벨**이다. 판정 결과 기록(B 1.4)과 같은 자리에 섞지 않는다(정책 1.8.1). `marker_id`로 멱등이며 같은 id에 다른 내용이면 409. 누른 기기의 `clock`도 `ClockMappingService.register`로 같은 규칙으로 등록해 센서와 같은 시간축에 놓는다
- **배치 귀속**: `run_id`가 오면 그대로, 없으면 `resend.original_run_id`(늦게 온 자료를 나중 참가자에게 붙이지 않기 위해), 그것도 없으면 `resolveRun(member, device, measured_at_start)`으로 열린 회차를 찾는다. 없으면 null(운영 외 자료)
- `run_id`·`assignment_id`는 서버 발급(`run-`/`asg-` + UUID hex). 사람이 읽는 회차 번호는 `protocol_ref`
- 인시던트(본인확인·SOS·사후 판정)는 이 도메인이 아니라 `incident` 절과 LLD-0054다
- **내보내기(B9)**: 닫힌 회차를 `run_<run_id>.zip` 하나로 꺼낸다. `POST/GET /api/v1/admin/collection-runs/{runId}/exports`로 요청·조회하고, `@Async`가 아니라 `run_export` 큐 + `@Scheduled` 워커가 조립한다(재시작해도 큐가 남는다) → ADR-0032, LLD-0050
- zip 구성은 형식서(`EXPORT_FORMAT.md`)가 정본이다: `manifest.json`·`run.json`·`clock_mappings.json`·`quality.json`·`streams/<스트림>_<기기>.jsonl`·기기 무관인 `streams/incidents.jsonl`. 형식서 밖으로 서버가 더한 것은 `_server.ingest_channel`과 `diagnostics/`(버린 구간, 거절 기록, 빠진 번호 대조 `seq_gaps.csv`, 세션별 누락률 `seq_sessions.csv`, 알림 기록 `alert_records.csv`, 보호자 대응 `guardian_responses.csv`, 충격 한 번에 한 줄인 `impacts.csv`, 0건이어도 머리글)다. `incidents.jsonl`에는 형식서 밖 필드(`decision_id`, `emergency_called_at_ms`, 기기 응답 시각, 화면 기기와 시각, 2차 알림 세 시각, 보호자 첫 대응)를 더 싣는다. 충격 기록은 새 저장 없이 `sensor_batch.trigger_*` 칸에서 만들고 같은 기기의 같은 충격 시각은 한 줄이다. 삼성 낙상 감지는 서버로 오지 않아 빈칸이다(LLD-0188). 빠진 번호는 버림, 거절 기록을 시각이 아니라 세션으로 대조한다(기간 내보내기도 같다) → LLD-0166 원문에 `_server{}` 봉투를 붙여 재직렬화하며, **집계(줄 수·샘플 수·시각 범위·해시)는 쓴 파일을 다시 읽어 센다**. 보존 정보가 없는 회차는 `retention.data_policy: "UNDECIDED"`로 싣는다

### `device` — 기기 상태 하트비트

- 폰이 60초마다 보내는 기기 상태를 `POST /api/v1/device/heartbeats`로 받아 원문 + 질의용 필드를 `device_heartbeat`에 저장한다. 자료가 비었을 때 **왜 비었는지**(배터리·미착용·앱 종료·네트워크)를 아는 유일한 근거다 → LLD-0049, 지시서 B7
- **멱등 키는 `(device_id, session_id, ts_ms)`** — 이 스트림에는 `seq`가 없다. 같은 조합이면 `DUPLICATE`, UK 경합은 재조회로 확인될 때만 중복으로 본다. 회차 귀속은 B8의 `resolveRun`을 재사용한다
- `watch.connected=false`면 나머지 `watch_*`는 **null로 저장한다**(0 치환 금지 — 배터리 0%로 읽힌다). `on_body=false`도 값 그대로 남긴다. 빌드는 `app_ver`(버전 이름, 배포해도 그대로일 수 있음)가 아니라 `app_build`(versionCode 등, 옛 앱은 null)로 가른다(#1292). **배터리·큐·권한 값을 어떤 로그 레벨에도 남기지 않는다** — memberId·deviceId·result만
- **상태 바뀜 기록**(`device_event`): 실험 모드에서 충전·착용·폰 연결·네트워크 등이 바뀐 시각을 `POST /api/v1/device/events`(이벤트 배열)로 받아 항목마다 `STORED`·`DUPLICATE`·`REJECTED`를 돌려준다. 멱등 키 `(device_id, event_id)`, **모르는 `kind`도 저장한다**(길이만 검증), 한 항목 형식 오류가 다른 항목을 막지 않는다. 회차는 `resolveRun`, 기간 내보내기 `device_events.csv` → LLD-0129

### `location` — 실시간 위치
- `realtime`(WebSocket), `parentlocation`(REST). 시니어 발신 → family 검증 → 보호자 `/topic/location/{seniorId}` 구독
- **SUBSCRIBE 거부는 버리되 알린다**: 위치, 심박 토픽의 가족 인가가 실패하거나 허용 목록 밖이거나 목적지가 없으면 구독을 버리고, 인증된 세션이면 그 세션 `/user/queue/errors`에 `{error: "FORBIDDEN", message, destination}`을 보낸다. 대상이 없는 회원인지 가족이 아닌지는 가리지 않는다. STOMP ERROR 프레임은 연결을 닫으므로 쓰지 않는다 → LLD-0032 6절(#1027)
- 위치 이력 Redis 저장. → LLD-0001, ADR-0007
- **위치 원본은 새로 저장하지 않는다**(2026-11-13 사용자 결정, 실증 회차 포함): `/app/location/update`를 `Message<byte[]>`로 받아 파싱하고 실시간 처리만 한다. `location_fix`의 과거 행, 조회, 내보내기, 보관 기간 정리, 탈퇴 삭제는 그대로이고 새 행만 생기지 않는다. 회차 필드는 받되 쓰지 않는다. 내보내기는 위치가 없는 회차를 `LOCATION_RAW_NOT_COLLECTED`로 신고한다. 심박, IMU 원본은 그대로 저장한다 → ADR-0045, LLD-0143 (옛 저장 설계는 LLD-0048)
- **정확도가 낮은 위치도 거르지 않는다**(정책 1.6.6, `accuracy_m > 100`도 저장). `reason`·좌표 범위 검증은 브로드캐스트 **앞**에서 한다(`LOCATION_4000`). **v2 위치의 ACK(`LocationAckResponse`)는 「서버가 이 위치의 처리를 끝냈다」는 뜻이다(보호자 수신 보장 아님)**: 요청의 `deviceId`, `sessionId`, `seq`와 `result`를 싣는다. `APPLIED`는 판정 커밋과 최신 위치 반영, `SKIPPED`는 정상 생략(15분 지남, 최신보다 먼저 잰 위치, 같은 위치 재전송, 밀린 위치), `REJECTED`는 요청 오류다. 저장하지 않고 `STORED`라고 답하지 않는다. 기술 오류는 ACK 없이 오류로 보내 앱이 재전송하게 한다. 이 경로에서 일시적 실패를 `BusinessException`으로 던지지 않는다 → LLD-0143 **좌표 값은 어떤 로그에도 남기지 않는다**(memberId·seq만, LLD-0029)
- **같은 회원 위치는 한 번에 하나씩 실시간 처리한다**(`MemberLocationSequencer`, 단일 인스턴스 전제): 최신 판단부터 체류, 안전구역 판정, 최신 위치 저장, 방송 요청까지 회원별 잠금 안에서 실행하고 잠금은 DB 트랜잭션 전에 잡는다. 대기는 회원당 4건, 3초(`location.realtime.sequencer.*`)이고 넘치면 ACK를 보내지 않는다. v2 위치는 입력, 본인 검증을 실시간 처리 전에 하고, 실시간 처리가 기술 오류로 실패하면 ACK 없이 오류를 보낸다. 시니어 확인은 반영한 위치는 판정 트랜잭션이, 반영하지 않은 위치는 `LocationJudgeService.requireSenior`(읽기 트랜잭션)가 한다. 수신 조율자 `LocationIngestService`는 트랜잭션이 없어(`NOT_SUPPORTED`) 여기서 트랜잭션 없는 저장소 메서드를 부르면 스레드에 묶인 EntityManager가 요청 끝까지 커넥션을 쥐고 실시간 트랜잭션과 교착한다(LLD-0114 재발, 실제 MySQL 테스트로만 드러남). 응답은 세션별 보낸 순서를 지킨다(`setPreservePublishOrder`) → LLD-0139
- **위치 처리 메서드 안에서 트랜잭션 없는 조회를 하지 않는다**: 방송 인가(`FamilyTopicOutboundInterceptor` → `FamilyAccessService.verifyActiveFamilyAccess`)도 보내는 스레드에서 돌므로 읽기 트랜잭션으로 감쌌다. TTL 갱신(`refreshLocationTtl`)은 위치를 다시 저장하지 않고 만료만 늘린다(읽어 둔 옛 위치로 새 위치를 덮지 않게). 같은 회원의 더 늦게 잰 위치가 처리 중이거나 기다리면 먼저 잰 위치는 실시간을 생략하고 `SKIPPED`로 ACK하며, 가장 최근 위치는 대기 상한에 걸리지 않는다 → LLD-0140
- **좌표를 내보낼 때 신선도를 함께 싣는다**: `measuredAtMs`(앱 측정 시각), `receivedAtMs`(서버 수신), `locationSource`(`LATEST`, `STAY`, `REQUEST`), `ageSeconds`. `updatedAt`은 응답을 만든 시각이지 위치를 잰 시각이 아니다. 체류 상태가 없으면 `stayStartTime`은 null이다(지금 시각으로 채우지 않는다). `stayStartTime`과 `stayDurationMinutes`는 30m 체류 시작(`stay_started_at`)이 아니라 안심구역 상태(종류, 이름, 밖)가 바뀐 시각(`zone_changed_at`)부터 센다. 안심구역이 하나도 없는 시니어만 30m 이동마다 새로 센다(LLD-0191). 이동 경로는 점의 측정 시각 기준 15분만 돌려준다. 오프라인 기준 시간은 서버가 정하지 않는다 → LLD-0141
- **체류, 안전구역 전이, 30분 알림 묶음은 MySQL `senior_stay_state`(회원당 1행)다**: 위치 처리 트랜잭션 안에서 상태와 알림 Outbox가 함께 커밋, 롤백된다. 같은 자리(30m) 위치는 잠그지도 쓰지도 않고, 바뀔 때만 있는 행을 `PESSIMISTIC_WRITE`로 잠가 다시 판정한다. 행이 없으면 잠금 조회 없이 INSERT한다(없는 PK의 `FOR UPDATE`는 틈 잠금이라 첫 행을 함께 만드는 회원들이 교착한다, H2로는 안 보여 실제 MySQL 테스트로 확인). Redis `location:stay:*`, `safezone:alert:*`는 더 쓰지 않고 시작 때 `LegacyStayStateImporter`가 빈 행만 채운다(`location.stay-state.import-legacy-redis`). 테이블은 Flyway 기준 스키마(`V1__baseline.sql`)에 들어 있다 → ADR-0044, LLD-0141
- **안심구역 이탈은 계속 밖일 때 확정한다**: 구역 안 상태에서 밖으로 찍히면 `senior_stay_state.pending_exit_since`만 남기고 구역 상태, 체류 지점, 알림은 그대로 둔다. `location.safe-zone.exit-confirm-sec`(기본 60, 0이면 즉시)가 지난 뒤 다음 밖 위치가 도착할 때 `moveTo`와 묶음 규칙으로 이탈을 확정하고(위치가 오지 않으면 확정도 알림도 없다), 그 전에 안으로 찍히면 알림 없이 대기만 지운다. 대기 중에는 같은 자리(30m) 지름길을 타지 않는다(안 타면 확정 검사가 돌지 않는다). 돌아옴은 지연하지 않는다 → LLD-0192
- **판정에 반영한 위치는 상태 행이 기억한다**: 행을 바꾸는 모든 경로가 그 위치의 측정 식별자(`changed_by_device_id`, `changed_by_session_id`, `changed_by_seq`)와 순서 시각(`changed_by_order_ms`)을 `senior_stay_state`에 남긴다. 같은 측정(커밋 뒤 Redis 쓰기 실패로 온 재전송)은 판정 없이 최신 위치 반영(처음 시도에서 맨 앞 최신 위치 저장이 실패해 경로, 방송도 안 됐다)만 다시 하고, 그보다 먼저 잰 위치는 판정과 최신 위치 쓰기 없이 `SKIPPED`다. 같은 측정은 위치 원본의 멱등 키와 같은 식별자로 본다(잰 시각은 시계가 앞선 기기의 재전송마다 순서 시각이 달라지고, 원본은 시계 보정 뒤 다른 측정과 겹칠 수 있다). 앞뒤는 순서 시각으로 봐야 시계가 보정된 뒤의 위치를 먼저 잰 것으로 오판하지 않는다. 확정 시간은 서버 시각 그대로다. 같은 자리 위치는 여전히 쓰지 않아 그 위치의 Redis 쓰기 실패는 한계로 남는다 → LLD-0218
- **STOMP 위치 수신은 회원별 우편함을 거친다**(`MemberLocationMailbox`, #1048): 수신 스레드는 파싱, 검증, 본인 확인만 하고 우편함에 넣은 뒤 돌아간다. 회원마다 실행 1건, 최신 대기 1건, 밀린 항목 16건, 활성 회원 1024, 전체 작업 4096이 상한이다(`location.ingest.*`). 위치 실행기(`websocketLocationExecutor`, 8스레드)가 회원 차례를 번갈아 실행하고 ACK, 오류, 과부하(`TEMPORARILY_BUSY`)를 원래 발신 세션에 보낸다. 밀린 항목은 같거나 늦게 잰 작업이 끝난 결과로만 답한다(반영, 생략이면 `SKIPPED`, 거절이면 `REJECTED`, 실패면 다음 작업을 기다리고 없으면 과부하). 수신 스레드에서 실시간 처리를 하거나 회원 잠금을 기다리게 되돌리지 않는다 → LLD-0144
- **책임은 빈으로 나뉜다**: `LocationIngestService`(수신, 순서 잠금, ACK, 트랜잭션 없음) → 잠금 안에서 `LocationJudgeService.judge`(`@Transactional`, 반환 때 커밋) → `LocationProjectionService.project`(최신 위치 필수, 경로, 방송, 이벤트는 실패 허용) → 잠금 밖에서 원본 저장. 조회는 `LocationQueryService`, TTL과 삭제는 `LocationMaintenanceService`. 판정을 조율자 안으로 다시 넣거나 잠금을 판정 직후 풀지 않는다 → LLD-0142

### `location.access` — 보호자 위치 열람 기록
- 보호자가 시니어 위치를 읽으면 **읽기 경로마다 `location_access_log` 한 줄**을 남긴다(위치정보법 제16조②) → ADR-0036 결정 3, LLD-0056
- **훅 5곳**: `LocationQueryService.getLastLocation`(`REST_LAST`)·`getLocationTrail`(`REST_TRAIL`)·`getTrackedSeniors`(`REST_FAMILY`, 목록의 시니어마다 1행), `JwtChannelInterceptor.handleSubscribe`(`WS_SUBSCRIBE`, 위치 topic만), `GuardianHomeService.getHomeCards`(`HOME_OUTING`). 모두 **권한 검증 통과 뒤**에 건다
- **STOMP는 구독 시점에 한 번**만 기록한다. 그 뒤 흘러가는 위치 메시지는 같은 열람이다
- **본인 조회는 기록하지 않는다.** `viewerId == seniorId`면 아무것도 하지 않는다
- 기록은 `REQUIRES_NEW`이고 **호출부가 `try/catch(Exception)`으로 감싸 WARN만 남긴다**. 프록시가 커밋 시점에 던지는 예외는 서비스 메서드 안에서 잡을 수 없어 훅마다 감싼다. 기록 실패가 위치 조회를 막지 않는다
- **어르신에게 알리지 않는다**(LLD-0219). 열람마다 보내던 즉시 통보(L01, LLD-0130)와 미통보 기록 요약(L02, 서버 시작 시 1회)을 지웠다. 새 행의 `notified_at`은 비어 있다. 알림 종류 `LOCATION_ACCESS_NOTICE`·`LOCATION_ACCESS_DIGEST`는 이미 쌓인 알림센터 행 때문에 남겨 둔다. 다시 알리려면 LLD-0219 5절을 본다
- 시니어 조회는 `GET /api/v1/location/access-logs/mine?from=&to=&page=&size=`(기본 최근 30일). **응답·로그에 좌표를 남기지 않는다**(LLD-0029). 응답의 `viewerName`은 같은 가족 보호자 이름이라 본인에게 공개한다
- 운영자 내보내기는 `GET /api/v1/admin/members/{memberId}/location-access-exports?from=&to=`(한국 시간, 최대 1년, 오류 `LOCATION_4001`) CSV다. 어르신 본인에게 보내는 자료라 보호자 이름을 넣고, 이름은 수식 방지 처리한다. 읽기라 접속기록만 남고 `admin_audit_log`는 남기지 않는다 → LLD-0132
- 보관 기간 정리(`retention`)가 열람 1년 뒤 지운다(`dry-run`이 켜진 동안은 세기만 한다, LLD-0136). 그 밖에 어르신 탈퇴 때 그 어르신의 행을 바로 지운다(LLD-0186, ADR-0043 결정 8). 기록 저장은 어르신 회원 행을 공유 잠금으로 읽어 탈퇴와 줄 서고, 어르신이 탈퇴했으면 기록을 남기지 않는다

### `consent` — 인앱 동의 기록
- 서비스 동의는 앱이 항목별로 받고 서버는 **버전·시각·철회**만 기록한다(정책 1.5.10). 서면 연구 참여 동의는 `study_participation`이 담는다 → ADR-0036 결정 1·2, LLD-0055
- **추가 전용 테이블**이다. `consent_record`를 UPDATE·DELETE하지 않으므로 테이블이 곧 이력이고 현재 상태는 항목별 최신 행이다. 철회도 `granted=false` 행을 새로 남기며 **직전 행의 `version`을 복사**한다(직전 행이 없으면 `-`)
- 같은 값을 다시 제출해도 행을 남긴다 — 「언제 다시 동의했는지」도 기록할 사실이다
- `ConsentKey` 6종은 서버가 고정한다: `PRIVACY_PERSONAL`·`PRIVACY_HEALTH`(민감정보는 별도)·`LOCATION`·`GUARDIAN_LOCATION_PROVIDE`·`LOCATION_NOTICE_BATCHED`·`RETENTION_NOTICE`. 모르는 값은 400 `CONSENT_4000`
- **동의 유무로 기능을 막지 않는다**(ADR-0036 결정 2). 차단은 제품 결정이고 앱 동의 화면과 함께 정한다. 다른 기능은 `ConsentService.isGranted(memberId, key)`로 읽는다(기록이 없으면 false)
- 회원 API는 `PUT`·`GET /api/v1/consents`·`POST /api/v1/consents/withdrawal`, 관리자 이력은 `GET /api/v1/admin/members/{memberId}/consents`(전체 행 최근순)
- **응답·로그에 이름·전화번호를 남기지 않는다**. 로그는 memberId와 항목 수만
- 자동 삭제가 없다(ADR-0036 결정 6). 보관 상한은 법무 검토 뒤 결정한다

### `mypage`
- 시니어/보호자 분리(`SeniorMyPageService`·`GuardianMyPageService`·`MyPageProfileService`). Query/Command 분리 → LLD-0018

### `admin` — 관리자
- **접속기록**: `AdminAccessLogInterceptor`(`WebMvcConfig` 등록)가 `/api/v1/admin/**`·`/api/v1/auth/admin/**` 전 요청을 `admin_access_log`에 남긴다. 요청 본문·Authorization 헤더는 기록하지 않고, 삭제 스케줄러 없이 최소 2년 보관한다. 업무 행위 기록인 `admin_audit_log`와 역할이 다르다 → LLD-0057, ADR-0036

### `retention` — 처리방침 보관 기간 정리
- 매일 03:30 `RetentionPurgeScheduler`가 대상 11개 테이블의 기간 지난 행을 세고 테이블별 대상 건수·참가자 제외 건수를 `data_purge_log`에 남긴다. **`retention.purge.dry-run`(기본 `true`)이 켜져 있으면 아무것도 지우지 않는다.** 끄면 1,000건 묶음마다 트랜잭션 하나로 지우고 `deleted_rows`·`capped`를 남긴다(테이블당 하룻밤 `max-rows-per-table`, 기본 30만) → ADR-0043, LLD-0136
- 지울 PK는 세는 조건(`RetentionTarget.targetCondition()`)으로 고르고 지울 때 다시 건다. 참가자를 빼는 표는 묶음마다 `study_participation`을 잠가 참가 등록과 줄 세운다. `incident` 앞에 딸린 표 6개를 같은 트랜잭션에서 먼저 지운다(`RetentionTarget`의 딸린 문장, 탈퇴 삭제와 같은 순서). 발송 대기 행이 가리키는 `fcm_notification`은 미룬다. **`sensor_batch`는 S3 원문을 먼저 지운다**: 행이 원문의 유일한 목록이라, 묶음마다 `DeleteObjects` 한 번(동기, 삭제 작업 큐를 쓰지 않음)으로 원문을 지우고 성공한 키의 행만 지운다. 실패한 키의 행은 남아 다음 날 다시 고르고 `failed_objects`로 센다. 호출이 예외로 끝나면 묶음이 롤백되어 행이 그대로다. 참가 기록 잠금을 S3 호출 동안 쥔다(`RetentionTarget.objectKeyColumn()`, LLD-0136 5.5)
- **참가자 기준**은 `RetentionTarget.Refs.PARTICIPANTS` 한 문자열이다: 삭제 처리 전이고 종료일이 없거나 종료일에서 1년이 지나지 않은 참여(`:keepEndedFrom` = KST 오늘 − 1년)의 회원. 참여가 여럿이면 하나만 맞아도 남는다. 연구 자료 표와 `fcm_outbox` 긴급 알림 조건이 함께 쓴다 → LLD-0226
- 테이블별 기준 시각 칸·보관 기간·추가 조건·참가자 제외는 `RetentionTarget` 한 곳에 둔다. 건수와 삭제가 같은 조건을 써야 하므로 다른 곳에 조건을 복제하지 않는다
- **`fcm_outbox`도 실증 참가자 어르신의 긴급 알림 행은 남긴다**: 폰 도착을 재는 종류(`NotificationType.tracksDeviceReceipt()`, 본인확인, 심박 위급, 도움 요청)이면서 받는 사람이나 관련 회원(사건의 어르신)이 참가자인 행이다. 보호자별 폰 도착 시각이 이 표에만 있어서다. 일반 알림 발송 행은 참가자여도 30일에 지운다. 참가자 조건은 `NOT`으로 뒤집으므로 NULL을 내면 안 된다(종류, 관련 회원 칸은 `IS NOT NULL`로 감싼다). 남은 발송 행이 가리키는 알림센터 항목도 함께 남는다 → LLD-0224
- 기준 시각 인덱스가 없다. 기준 시각이 PK와 함께 늘어나는 점을 써서 PK 이분 탐색으로 경계를 찾고 `pk < 경계` 범위만 읽는다. 새 대상 테이블도 서버가 채우는 생성 시각 칸이어야 한다
- **탈퇴 30일 뒤 삭제**: 매일 03:50 `WithdrawnMemberPurgeScheduler`가 `withdrawn_at`이 30일 지나고 `personal_data_purged_at`이 빈 회원(100명씩 이어 골라 그날 모두)의 개인 자료를 회원마다 한 트랜잭션으로 **바로 지운다**(dry-run 없음, 긴급 정지는 `retention.withdrawal-purge.enabled=false`). 표와 순서는 `WithdrawnMemberPurgeStep` 한 곳이다. 탈퇴자가 올린 앨범과 딸린 행은 모두 지우고(S3는 삭제 작업 큐), 다른 가족 앨범에 단 댓글은 답글이 매달려 있어 내용만 가린다. 실증 참가자도 연구 자료, 참여 기록, 회차(배정, 마커, 내보내기)까지 지운다. 남기는 것은 회원 행(묘비), 결제, 동의, 관리자 접속기록과 업무 기록, 보호자가 열람자인 위치 열람 기록, S3 삭제 작업 큐, 기기 시계 매핑뿐이다. 지운 건수는 `data_purge_log`(`withdrawn.*`, `dry_run=false`) → LLD-0187
- **판정 서버 자료를 먼저 지운다**: 회원마다 트랜잭션 밖에서 `AiMemberForgetClient.forget`이 ver3 `/api/stage0/forget`(주소가 있을 때), ver2 `/api/forget`을 부르고 결과 셋(`DELETED`, `DEFERRED`, `SKIPPED`)을 돌려준다. 둘 다 200 `ok: true`일 때만 `DELETED`이고 그때만 DB를 지운다. 404(입구 없는 옛 이미지), 3xx, 시간 초과, 요청을 못 만드는 주소는 `DEFERRED`로 그 회원을 미루고 `withdrawn.ai_forget`(`DEFERRED_MEMBERS=n`)에 센다. 대상 여부와 `keep_pseudonymized`는 송신 잠금(`Stage0Sender.whileSendingPaused`)을 얻은 뒤, ver3 주소가 없으면 ver2 직전에 한 번 읽는다(고르기와 같은 조건 `DUE_MEMBER`). 대상이 아니면 `SKIPPED`로 아무것도 부르지 않고 버퍼도 두며 세지 않는다. 대상이면 잠금 안에서 그 회원 버퍼를 지운 뒤 ver3를 부르고, ver2는 잠금 밖에서 같은 값으로 부른다. `keep_pseudonymized`는 선택 동의 `pseudonymized_research_use`가 true이고 어떤 참여도 그 항목을 철회(전체 철회 포함)하지 않았을 때만 true다. 클라이언트는 리다이렉트를 따라가지 않는 `stage0RestTemplate`이고, 요청 객체 `ForgetRequest`의 `toString()`은 회원 번호와 동의 값을 뺀다 → LLD-0225

## Redis 임시 데이터

쿼리 캐시가 아닌 **TTL 기반 임시 저장**. `@RedisHash` + `@TimeToLive`로 자동 만료.

| 키 | 용도 |
|----|------|
| `RefreshToken` | JWT 리프레시 토큰 |
| `VerificationCode` | SMS 인증코드 (단기 TTL) |
| `TemporaryMember` | 회원가입 임시 상태 (30분) |
| `OAuthState` | OAuth CSRF 방지 |
| `SeniorLocation` | 실시간 위치 + 이력 |

**`RedisTemplate<String, Object>` 값은 타입 정보 없이 저장된다.** 객체 값을 `get`·`range`로 읽으면 원래 타입이 아니라 `LinkedHashMap`이 돌아오므로 `instanceof`로 꺼내지 않는다. `RedisConfig.redisObjectMapper().convertValue(raw, Type.class)`로 바꾼다. 테스트에서 저장 객체를 그대로 돌려주도록 mock하면 이 문제가 가려진다 → LLD-0097

## 설정 · 외부 연동

- **Profile**: `application.yml`에 그룹(local/dev/test) 정의, 관심사별 `application-*.yml` 분리(datasource·security·oauth·fcm·pay·redis·s3·coolsms·video·medicine·actuator).
- **외부 연동**: Firebase FCM, AWS S3(ACL 없이 버킷 정책으로 접근 제어. 익명 읽기는 `profile/`, `albums/`만 허용하고, 그 밖의 경로 주소를 앱에 줄 때는 `S3ReadUrlSigner`로 서명 주소를 만든다 → LLD-0194), Apple/Naver/Kakao OAuth, TossPayments, Coolsms(SMS), FFmpeg, 공공 약품 API, AI Heart Rate(Flask).
- **엔티티/영속성**: `@Entity`는 `widyu-domain`, `BaseTimeEntity`로 `createdAt`/`updatedAt` 자동. 테스트는 H2 in-memory(`application-test.yml`).
- **스키마 변경**: 테이블, 컬럼, 인덱스 변경은 `widyu-api`의 `src/main/resources/db/migration`에 Flyway 버전 파일(`V<다음 번호>__<설명>.sql`)로만 한다. 이미 머지된 버전 파일은 고치지 않고 새 버전을 더한다. dev와 prod는 `ddl-auto: validate`라 엔티티만 바꾸고 버전 파일을 빠뜨리면 기동이 멈춘다. 새 파일 확인은 `FlywayMigrationMySqlTest`(일회용 MySQL)로 한다. `scripts/mysql/*.sql`은 도입 전 이력이라 지우지 않지만 스키마 변경 스크립트를 새로 더하지 않는다(LLD-0154).

## 백엔드 코딩 주의사항

- **Swagger**: `controller/docs/`에 별도 `Docs` 인터페이스로 문서화 — 컨트롤러 본문은 깔끔하게 유지.
- **요청 검증 위치**: `Docs` 인터페이스를 구현하는 컨트롤러는 `@RequestParam`·`@PathVariable`의 제약(`@Min`·`@Max` 등)과 `@Valid`를 **Docs 인터페이스 메서드에** 선언하고, 구현과 맞춘다. 구현 쪽에만 붙이면 Hibernate Validator가 `HV000151`(오버라이드 메서드의 파라미터 제약 변경)을 던져 정상 요청까지 500이 된다. 저장 필드에는 엔티티 컬럼 길이에 맞춘 `@Size`를 붙인다(LLD-0085).
- **`@Async` 비동기**:
  - `@Async` 메서드는 **별도 빈**에 배치 (self-invocation 프록시 우회 방지)
  - `MultipartFile`은 요청 종료 후 삭제되므로 `File`로 변환해 async 스레드에 전달
  - 새 스레드는 호출자 트랜잭션을 전파받지 못하므로, DB 작업이 있는 `@Async` 메서드에는 `@Transactional`을 직접 선언한다 (훅이 누락 시 경고)
  - 임시 파일은 `finally`에서 삭제
- **enum 컬럼**: `@Enumerated(EnumType.STRING)`에는 `@JdbcTypeCode(SqlTypes.VARCHAR)`와 `@Column(length = n)`을 함께 단다. 빠뜨리면 Hibernate 6이 MySQL native `ENUM(...)`으로 매핑해, 값을 더할 때마다 ALTER가 필요하고 dev, prod validate가 VARCHAR 컬럼과 어긋난다고 기동을 멈춘다. 버전 파일에서도 VARCHAR로 만들고 enum 값 CHECK 제약을 걸지 않는다. 그러면 enum 값 추가에 스키마 변경이 필요 없다(LLD-0155).

## 테스트 작성 규칙

**프레임워크**: JUnit 5 + Mockito (`@ExtendWith(MockitoExtension.class)`), H2 in-memory (`application-test.yml`).

1. **DAMP > DRY** — `@BeforeEach`로 상태 공유 금지. 반복 객체 생성은 Fixture 클래스로 분리해 각 테스트를 독립적으로 유지한다.
2. **결과를 검증한다** — `verify(...)` 같은 구현 호출이 아니라 상태 변화를 검증 (`assertEquals(Status.PASS, applicant.getStatus())`).
3. **AAA 패턴** — `// given / when / then` 주석으로 구분한다.
4. **명세에 비즈니스 행위를 담는다** — 메서드명은 한글 언더스코어(`관리자_정보로_가입한다`), `@DisplayName`은 `<행위>하면 <결과>한다/반환한다/예외가 발생한다` 형식. "성공·실패·테스트" 접미사 금지.
5. **BDDMockito** — `given(...).willReturn(...)` 사용 (`when/thenReturn` 금지).
6. **예외 테스트** — `assertThatThrownBy(() -> ...).isInstanceOf(BusinessException.class)`.

**테스트 구분**: Unit(도메인 모델·비즈니스 로직) / Integration(주요 흐름·DB 등 외부 의존성) / E2E(사용자 흐름 전체).
