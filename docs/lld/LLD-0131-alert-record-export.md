# LLD-0131: 알림 한 건마다 판정 근거와 어르신 응답을 한 줄로 내보내기

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

> **2026-11-23:** CSV 끝에 `prompt_displayed_at_ms`(확인 화면이 뜬 시각), `decision_at_ms`(서버 판정 시각), `guardian_device_received_at_ms`(보호자 폰 도착)를 더했다. 같은 칸을 회차 내보내기 `diagnostics/alert_records.csv`로도 쓴다(LLD-0188).

> **2026-12-12 (#1267):** CSV 끝에 열 11개를 더한다. 어르신이 기기에서 누른 시각, 확인 화면을 띄운 기기, 사후 판정한 사람과 시각, 119 신고 시각, 2차 알림 예정, 발송, 취소 시각, 보호자 첫 대응(종류, 시각, 보호자)이다. 보호자별 대응 전체는 별도 CSV `GET /api/v1/admin/alert-records/guardian-responses`로 낸다. 기존 31개 열의 순서, 이름, 값은 그대로다. 개정 내용은 3.4절, 5.5절, 7절 끝, 9절이다. 회차 zip 쪽은 LLD-0188 2026-12-12 개정이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #993, #1267(2026-12-12 개정) |
| 관련 ADR | [ADR-0035](../adr/ADR-0035-alert-decision-and-incident.md)(판정 기록과 사건 분리), [ADR-0038](../adr/ADR-0038-self-check-first-safety-flow.md)(본인확인 선행), ADR-0042(활동 상태·본인 기준, Proposed) |
| 선행 LLD | [LLD-0053](LLD-0053-heart-decision-record.md), [LLD-0054](LLD-0054-incident.md), [LLD-0070](LLD-0070-self-check-first-heart.md), [LLD-0126](LLD-0126-heart-wear-gate.md), [LLD-0108](LLD-0108-admin-sensor-window-export.md) |
| 작성자 | Claude |
| 작성일 | 2026-11-10 |

## 1. 목적 / 배경

대여 실증에서 연구팀이 볼 숫자는 알림이 하루에 몇 번 울렸는지, 어르신이 「괜찮아요」를 누른 비율, 응답하지 않은 비율, 보호자에게까지 간 비율이다. 모두 알림 한 건마다 남는 기록에서 나온다.

서버에는 이 값이 세 표에 흩어져 있다. 사건(`incident`)에 어르신 응답·응답 시각·상태·보호자 알림 시각이, 회차가 있는 배치의 판정 기록(`decision_record`)에 그때 심박·정확도·AI 판정 사유·보호자 FCM 도달이, 센서 묶음(`sensor_batch`)에 착용 값이 있다. 회차 내보내기(LLD-0050)는 회차 하나 단위로 `decisions.jsonl`과 `incidents.jsonl`을 따로 내보내고, 회차 없이 열린 사건은 꺼내지 못한다. 이 LLD는 관리자가 기간만 주면 알림 한 건이 한 줄인 CSV를 받게 한다. 새 저장 구조는 만들지 않고 있는 표를 조인한다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api
- 관리자 전용 동기 API 하나. 응답은 CSV 한 개.
- 조회 전용 저장소 하나(`IncidentAlertRecordRepository`). 사건 → 판정 기록 → 센서 묶음을 JPQL 한 문장으로 left join한다.

### Out of scope
- 본인 기준값·이어진 시간·활동 상태의 저장. ADR-0042 결정 뒤 별도 작업이다. 이번에는 CSV 칸만 두고 비운다(5.3).
- 회차 없는 알림의 판정 근거 저장. 판정 기록 행은 회차가 있는 배치에만 생긴다(LLD-0053). 회차 없는 알림의 근거 칸은 빈다.
- 보호자 푸시의 실제 도달 시각을 회차 없는 알림에도 남기는 일(5.4).
- 회원 이름·전화번호, 위치 좌표. CSV에는 회원 ID만 넣는다.
- 관리자 웹 화면(2026-12-29 #1377에서 더했다, LLD-0241), 비동기 잡.
- (2026-12-12) 확인 화면을 띄운 시각과 푸시를 받은 시각의 **기기 시계 값**. 받으려면 앱 변경이 필요하다. 화면 수신 신호(`PromptDisplayedRequest`)에는 기기 시각 필드가 없다. 푸시 도착은 서버에 받는 자리가 이미 있다(`POST /api/v1/fcm/deliveries/{id}/received`의 `deviceReceivedAtMs` → `fcm_outbox.device_reported_at_ms`, LLD-0181, 본인확인 푸시 `SAFETY_SELF_CHECK`도 대상). 그러나 두 앱 모두 이 API를 부르지 않는다고 확인됐다(앱 확인 기록 A-NOTI-10, A-NOTI-11). 지금 있는 `prompt_displayed_at_ms`는 서버가 신호를 받은 시각이다.
- (2026-12-12) 보호자별 알림 열람(`fcm_notification.read_at`)과 보호자별 폰 도착(`fcm_outbox.device_received_at`). 요청은 「누른 시각과 보호자 대응」이고, 두 값은 다른 표에 있으며 보관 기간 정리(LLD-0136)가 outbox를 30일 뒤 지운다(실증 참가자 제외 없음, 지금은 `dry-run`이라 세기만 한다). 사건과 보호자 대응은 180일이라 실증 뒤에 내려받으면 열람, 도착 칸만 비는 알림이 생긴다. 첫 도착은 이미 `guardian_device_received_at_ms`(회차 있는 알림만)로 나간다.
- (2026-12-12) 응답 시도 이력 전체(`incident_response_attempt`). 필요 여부는 9절 2번이다.
- (2026-12-12) 사건 표의 옛 칸 `guardian_response_type`, `guardian_response_at_ms`, `guardian_response_by`를 지우는 일. 읽지도 않는다(3.4.4).

## 3. 인터페이스 / API

```http
GET /api/v1/admin/alert-records?from=2026-11-01T00:00:00&to=2026-11-08T00:00:00
Authorization: Bearer <관리자 토큰>

200 OK
Content-Type: text/csv;charset=UTF-8
Content-Disposition: attachment; filename="alert_records_20261101T0000-20261108T0000.csv"
```

| 파라미터 | 필수 | 설명 |
| --- | --- | --- |
| `from`, `to` | O | **한국 시간(Asia/Seoul)** ISO 날짜시간. 알림 시각이 `[from, to)`인 행. `from < to`, 최대 31일 |

### 3.1 「알림 한 건」의 정의

**알림 한 건 = 서버가 이상을 감지해 연 사건(`incident`) 한 건**이다. 대상 종류는 `HR_ANOMALY`(심박)와 `FALL_SUSPECTED`(낙상)다.

| 후보 | 채택 | 이유 |
| --- | --- | --- |
| 사건 `incident` | 채택 | 어르신에게 「괜찮으세요?」 확인 알림이 나가는 단위가 사건이다(LLD-0070 5.1). 회차가 있든 없든, 배치든 단건이든 위급 판정이면 사건이 열린다. 어르신 응답·응답 시각·보호자 알림 시각이 이미 이 행에 있다 |
| 판정 기록 `decision_record` | 기각 | 회차가 있는 배치에만 생긴다(LLD-0053). 제품 모드 알림을 빠뜨린다. 같은 상황의 재감지는 사건 하나에 붙어(LLD-0072 `detection_count`) 판정 행 수가 알림 수보다 많다 |
| 보호자 FCM 발송 | 기각 | 보호자가 여럿이면 한 알림이 여러 건이 되고, 본인확인 선행(`self-check-first=true`)에서 어르신이 기한 안에 「괜찮아요」를 누르면 발송이 0건이라 그 알림이 빠진다. 「보호자에게까지 간 비율」의 분모가 될 수 없다 |

`SELF_HELP_REQUEST`(어르신이 직접 누른 도움 요청)는 서버 판정이 울린 알림이 아니라 제외한다. `SAFE_ZONE_EXIT`는 새 사건에 쓰지 않는 옛 값이라 제외한다.

판정 근거는 사건을 연 판정(`incident.decision_id`)의 값을 쓴다. 같은 사건에 붙은 뒤 감지는 `detection_count`로만 보인다.

### 3.2 CSV 칸

한 줄이 사건 한 건이다. 알림 시각 오름차순, 같으면 사건 순.

| 칸 | 출처 | 비고 |
| --- | --- | --- |
| `alert_at_kst` | `incident.opened_at_ms` | `yyyy-MM-dd HH:mm:ss.SSS`, 한국 시간 |
| `alert_at_ms` | `incident.opened_at_ms` | UTC epoch ms |
| `incident_id` | `incident.incident_ref` | 회차 내보내기 `incidents.jsonl`의 `incident_id`와 같다 |
| `member_id` | `incident.member_id` | 어르신 회원 ID |
| `kind` | `incident.kind` | `HR_ANOMALY` / `FALL_SUSPECTED` |
| `run_id` | `incident.run_id` | 회차 없으면 빈칸 |
| `detection_count` | `incident.detection_count` | 같은 상황에 붙은 감지 수 |
| `decision_id` | `incident.decision_id` | 회차 없으면 빈칸 |
| `severity` | `incident.level` | AI `level` |
| `hr_bpm` | `decision_record.hr_bpm` | 회차 있는 심박 알림만 |
| `hr_measured_at_ms` | `decision_record.hr_measured_at_ms` | 〃 |
| `hr_accuracy` | `decision_record.hr_accuracy` | 〃 |
| `ai_reason` | `decision_record.reason` | AI 판정 사유 원문. 〃 |
| `on_body` | `sensor_batch.on_body` | 판정을 일으킨 묶음(`decision_record.trigger_batch_id`)의 값. 회차 있는 알림만 |
| `wear_state` | `sensor_batch.wear_state` | 〃 |
| `baseline_bpm` | — | **빈칸.** 본인 기준값. ADR-0042 이후 |
| `held_seconds` | — | **빈칸.** 이상이 이어진 시간. ADR-0042 이후 |
| `activity_state` | — | **빈칸.** 활동 상태. ADR-0042 이후 |
| `respond_by_ms` | `incident.respond_by_ms` | 어르신 응답 마감(확인 화면이 뜨면 옮겨진 최종값) |
| `senior_response` | 계산 | `OK` / `HELP` / `NO_RESPONSE` / `PENDING` (5.2) |
| `response` | `incident.response` | 어르신이 실제 보낸 값(`OK`/`HELP`) |
| `responded_at_ms` | `incident.responded_at_ms` | 서버 수신 시각 |
| `response_via` | `incident.response_via` | `WATCH` / `PHONE` |
| `state` | `incident.state` | 사건 상태 |
| `guardian_alert_queued_at_ms` | `incident.initial_alert_sent_at_ms` | 보호자 최초 알림 단계에 들어간 시각(5.4) |
| `guardian_push_delivered` | `decision_record.alert_delivered` | 보호자 FCM 첫 전송 성공 여부. 회차 있는 알림만 |
| `guardian_push_delivered_at_ms` | `decision_record.alert_at_ms` | 〃 |
| `outcome` | `incident.outcome` | 보호자 사후 판정 |

### 3.3 이미 남는 항목과 새로 만들어야 하는 항목

| 노션 1-1 항목 | 회차 있는 알림 | 회차 없는 알림(제품 모드) | 칸 |
| --- | --- | --- | --- |
| 알림 시각 | 남음 | 남음 | `alert_at_*` |
| 어르신 | 남음 | 남음 | `member_id` |
| 알림 종류 | 남음 | 남음 | `kind` |
| 그때 심박 | 남음 | **현재 남지 않음**(판정 기록 없음) | `hr_bpm`, `hr_measured_at_ms`, `hr_accuracy` |
| AI 판정 사유 | 남음 | **현재 남지 않음** | `ai_reason` |
| 착용 상태 | 남음(심박은 착용 게이트 LLD-0126을 거친 묶음) | **현재 남지 않음**(사건과 묶음의 연결이 없음) | `on_body`, `wear_state` |
| 본인 기준값 | **새로 만들어야 함**(ADR-0042) | **새로 만들어야 함** | `baseline_bpm` 빈칸 |
| 얼마나 이어졌는지 | **새로 만들어야 함**(ADR-0042). 사건 단위 재감지 수만 있음 | 〃 | `held_seconds` 빈칸, `detection_count` |
| 활동 상태 | **새로 만들어야 함**(ADR-0042) | **새로 만들어야 함** | `activity_state` 빈칸 |
| 어르신 응답(괜찮아요/도움 요청/응답 없음) | 남음 | 남음 | `senior_response`, `response` |
| 응답 시각 | 남음 | 남음 | `responded_at_ms` |
| 보호자에게 갔는지와 그 시각 | 남음(알림 단계 시각 + FCM 첫 성공) | 알림 단계 시각만 남음. FCM 실제 성공은 **현재 남지 않음** | `guardian_alert_queued_at_ms`, `guardian_push_*` |

### 3.4 2026-12-12 개정: 기기에서 누른 시각과 보호자 대응 (#1267)

PM 요청은 「위급 알림 기록을 내려받으면 어르신이 워치에서 누른 시각과 보호자 대응까지 함께 볼 수 있게 해 달라」다. 실증 뒤 알림마다 실제로 무슨 일이었는지 붙이는 근거로 쓴다. 지금 CSV의 응답 시각 `responded_at_ms`는 서버가 응답을 받은 시각이라, 폰이 늦게 올리면 누른 시각보다 늦고 반응 시간이 길게 읽힌다. 기기가 잰 시각과 보호자 대응은 이미 저장되지만 CSV에 칸이 없다.

#### 3.4.1 더하는 열

기존 31개 열(3.2절 28개 + LLD-0188 3개) 뒤에 붙인다. 기존 열의 순서, 이름, 값은 바꾸지 않는다. 열 위치로 읽는 스크립트가 있어도 기존 위치가 같다. 값이 없으면 기존 열처럼 빈칸이다. 열 이름은 회차 내보내기 `incidents.jsonl`의 필드 이름과 같게 한다(LLD-0188 2026-12-12 개정).

| 번호 | 칸 | 출처 | 비고 |
| --- | --- | --- | --- |
| 32 | `device_responded_at_ms` | `incident.device_responded_at_ms` | 어르신 기기가 잰 응답 시각(기기 시계, UTC epoch ms). 3.4.2 |
| 33 | `prompt_displayed_via` | `incident.prompt_displayed_via` | 확인 화면을 띄웠다고 알린 기기 `WATCH` / `PHONE`. `prompt_displayed_at_ms`가 빈칸이면 빈칸 |
| 34 | `resolved_by` | `incident.resolved_by` | 사후 판정을 넣은 보호자 회원 ID |
| 35 | `resolved_at_ms` | `incident.resolved_at_ms` | 사후 판정을 서버가 받은 시각 |
| 36 | `emergency_called_at_ms` | `incident.emergency_called_at_ms` | 보호자가 사후 판정 때 입력한 119 신고 시각 그대로. 서버는 신고하지 않는다 |
| 37 | `second_alert_due_at_ms` | `incident.second_alert_due_at_ms` | 2차 알림 예정 시각(보호자 최초 알림 단계 시각 + 180초). 3.4.3 |
| 38 | `second_alert_sent_at_ms` | `incident.second_alert_sent_at_ms` | 2차 알림을 발송 대기열에 넣은 시각. FCM 성공 시각이 아니다. 3.4.3 |
| 39 | `second_alert_cancelled_at_ms` | `incident.second_alert_cancelled_at_ms` | 2차 알림을 보내지 않기로 닫은 시각. 이유가 여러 가지다. 3.4.3 |
| 40 | `first_guardian_response_type` | `incident_guardian_response.response_type` | 그 알림의 보호자 대응 중 가장 이른 행. `ACKNOWLEDGED` / `MESSAGE_SENT` / `CALL_INITIATED`. 3.4.4 |
| 41 | `first_guardian_response_at_ms` | `incident_guardian_response.responded_at_ms` | 같은 행. 서버 시각 |
| 42 | `first_guardian_response_by` | `incident_guardian_response.guardian_member_id` | 같은 행. 보호자 회원 ID |

보호자는 회원 ID만 싣는다. 기존 CSV가 어르신을 `member_id`로만 싣고, 회차 `incidents.jsonl`이 사후 판정한 보호자를 `resolved_by`(회원 ID)로 싣는 것과 같은 수준이다. 보호자 이름, 전화번호는 싣지 않는다.

#### 3.4.2 기기에서 누른 시각 `device_responded_at_ms`

- 이 칸을 쓰는 곳은 `IncidentRepository.respond`의 조건부 UPDATE 하나다. 조건이 `response IS NULL`이라 **서버가 받아들인 첫 응답의 기기 시각**이 남는다. 앱 응답(`POST /api/v1/incidents/{id}/response`)은 요청의 `deviceRespondedAtMs`, 워치 도움 요청이 열린 심박 사건에 붙는 경우(`POST /api/v1/incidents/help-requests`, `IncidentService.openHelpRequest`)는 `deviceRequestedAtMs`를 쓴다.
- 그 뒤 들어온 응답(`DUPLICATE`, 끝난 사건의 늦은 응답)은 사건 표를 바꾸지 않고 `incident_response_attempt`에만 남는다(LLD-0082). 그래서 이 값은 「가장 먼저 누른 시각」이 아니라 「서버에 먼저 도착한 응답이 누른 시각」이다. 워치에서 먼저 눌렀는데 폰 응답이 먼저 도착하면 폰의 시각이 남는다. 시도 이력 전체를 낼지는 9절 2번이다.
- 요청 필드가 선택이라(`IncidentRespondRequest`, `HelpRequestCreateRequest`) 기기가 보내지 않은 응답은 빈칸이다.
- **기기 시계 값을 고치지 않고 그대로 낸다.** 서버는 범위를 검사하지 않는다. 기기 시계가 틀리면 `alert_at_ms`보다 앞서거나 `responded_at_ms`보다 한참 뒤일 수 있다. 읽는 쪽은 `alert_at_ms <= device_responded_at_ms <= responded_at_ms`를 벗어나는 행을 시계 오차로 보고 따로 다룬다. 시계 매핑(`clock_mapping`)으로 보정하지 않는다. 응답에는 매핑 식별자가 오지 않는다.
- 마감 판정과 `senior_response` 계산(5.2)은 지금처럼 서버 시각 `responded_at_ms`로 한다(LLD-0070).

#### 3.4.3 2차 알림 세 칸

- `second_alert_due_at_ms`: 보호자 최초 알림 시각을 적는 두 곳(`Incident.markInitialAlertSent`, `IncidentRepository.claimInitialAlertIfDue`)이 같이 `최초 알림 시각 + 180000`으로 적는다. 최초 알림 단계에 들어가지 않은 알림과 #739 이전 사건(백필하지 않음, LLD-0081)은 빈칸이다.
- `second_alert_sent_at_ms`: `IncidentRepository.claimSecondAlertIfDue` 게이트를 얻은 시각이다(LLD-0082의 ② enqueue 게이트). 가족이 없으면 게이트만 얻고 보내지 않아도 찍힌다(`IncidentEscalation`). 보호자 폰 도착이나 FCM 성공이 아니다.
- `second_alert_cancelled_at_ms`: 적는 곳이 넷이고 이유 칸은 없다.
  1. 보호자 대응(`IncidentService.recordGuardianResponse` → `cancelSecondAlertIfPending`). 대응 저장과 같은 `nowMs`를 쓰므로 **이 칸이 `first_guardian_response_at_ms`와 같으면 보호자 대응으로 멈춘 것**이다.
  2. 스케줄러가 끝났거나 2차 알림 대상이 아닌 사건의 게이트를 닫을 때(`IncidentEscalation` → `closeSecondAlertIfPending`). 2차 알림은 `HR_ANOMALY`와 `SELF_HELP_REQUEST`만 보내므로 **낙상 알림은 2차 알림이 나가지 않는다.** 예정 시각이 있는 낙상 알림은 이 경로로 닫힌다.
  3. 어르신이 도움 요청을 취소할 때(`cancelHelpRequest`). 도움 요청은 이 CSV에 없다.
  4. #739 배포 때 이미 있던 심박 사건을 일괄 억제한 값(`scripts/mysql/alter_incident_second_alert.sql`, LLD-0081). 배포 시각과 같다.

#### 3.4.4 보호자 첫 대응과 보호자별 대응 파일

**원천은 `incident_guardian_response`다.** 보호자가 대응 화면에서 확인함, 메시지 보냄, 전화 걺을 누르면 `POST /api/v1/incidents/{id}/guardian-response`가 사건 행을 잠그고 한 행을 남긴다(`IncidentService.recordGuardianResponse`). 유일 키가 사건 + 보호자 + 종류라 보호자 한 명이 종류별로 한 행씩, 여러 보호자면 여러 행이다. `responded_at_ms`는 서버 시각이다.

**첫 대응은 그 알림의 행 중 `responded_at_ms`가 가장 이른 행이다.** 같은 밀리초면 `id`가 작은 행이다. 대응이 없는 알림은 40~42열이 빈칸이고 줄은 그대로 한 줄이다.

**사건 표의 `guardian_response_type`, `guardian_response_at_ms`, `guardian_response_by`는 쓰지 않는다.** PM 요청서는 이 칸에 보호자 첫 대응이 저장된다고 적었지만, 코드에 이 칸을 쓰는 곳이 없다. LLD-0081(#739)이 보호자 대응을 새 표로 옮기며 이 칸을 「옛 조회 응답 호환용 읽기 전용」으로 남겼고, 지금 읽는 곳은 사건 조회 응답(`IncidentResponse.from`)과 애플 계정 합치기 전 빈 회원 확인(`MemberRepository.countOwnedContentFlag`, LLD-0157)뿐이다. `IncidentRepositoryTest`는 대응을 저장한 뒤에도 이 칸이 비어 있음을 확인한다. #739 이전 값은 그 배포 스크립트가 세 칸이 모두 있을 때 새 표로 옮겼다(9절 3번).

**보호자별 대응 전체는 별도 CSV로 낸다.** 알림 기록과 같은 기간 규칙의 관리자 API를 하나 더한다.

```http
GET /api/v1/admin/alert-records/guardian-responses?from=2026-11-01T00:00:00&to=2026-11-08T00:00:00
Authorization: Bearer <관리자 토큰>

200 OK
Content-Type: text/csv;charset=UTF-8
Content-Disposition: attachment; filename="guardian_responses_20261101T0000-20261108T0000.csv"
```

- 파라미터, 검사, 오류는 3절과 같다(한국 시간, `[from, to)`, 최대 31일, `SENSOR_4004`).
- 대상은 같은 기간 알림 기록 CSV에 실리는 알림(알림 시각이 `[from, to)`인 `HR_ANOMALY`, `FALL_SUSPECTED`)의 대응 전부다. 대응 시각이 `to` 뒤여도 싣는다. 그래서 같은 `from`, `to`로 받은 두 파일은 `incident_id`로 빠짐없이 이어진다.
- 한 줄이 대응 한 행이다. 순서는 알림 기록과 같은 알림 순(알림 시각, 사건 순), 그 안에서 대응 시각, `id` 순이다. 대응이 없으면 머리글만이다.

| 칸 | 출처 | 비고 |
| --- | --- | --- |
| `responded_at_kst` | `incident_guardian_response.responded_at_ms` | `yyyy-MM-dd HH:mm:ss.SSS`, 한국 시간 |
| `responded_at_ms` | `incident_guardian_response.responded_at_ms` | 서버 시각, UTC epoch ms |
| `incident_id` | `incident.incident_ref` | 알림 기록 CSV의 `incident_id`와 같다 |
| `member_id` | `incident.member_id` | 어르신 회원 ID |
| `guardian_member_id` | `incident_guardian_response.guardian_member_id` | 보호자 회원 ID |
| `response_type` | `incident_guardian_response.response_type` | `ACKNOWLEDGED` / `MESSAGE_SENT` / `CALL_INITIATED` |

형식은 기존 관리자 내보내기 관례에서 가장 단순한 것으로 정했다.

| 후보 | 채택 | 이유 |
| --- | --- | --- |
| 같은 경로 아래 새 CSV API | 채택 | 알림 기록(이 LLD), 위치 열람 기록(LLD-0132)처럼 관리자 동기 API 하나가 CSV 하나를 준다. 기간 검사와 CSV 규칙을 그대로 쓴다 |
| 알림 기록 API 응답을 zip으로 바꾸기 | 기각 | 지금 CSV를 받는 AI 담당의 읽는 방법(Content-Type, 파일 형식)이 바뀐다. 열을 끝에 더하는 결정과 어긋난다 |
| 알림 기록 한 칸에 보호자별 대응을 묶어 넣기 | 기각 | 한 칸에 여러 값이 들어가 CSV로 바로 세지 못하고 읽는 쪽이 다시 풀어야 한다 |
| 기간 센서 내보내기 zip(LLD-0108)에 넣기 | 기각 | 회원 한 명, 최대 90분 단위라 알림 기록의 기간(최대 31일, 전체 회원)과 단위가 다르다 |

회차 내보내기는 같은 칸의 `diagnostics/guardian_responses.csv`를 더한다(LLD-0188 2026-12-12 개정).

## 4. 데이터 모델

스키마 변경 없음. 조회 전용 저장소와 결과 record만 더한다.

- `IncidentAlertRecordRepository extends Repository<Incident, Long>`: `findAlertRecords(fromMs, toMs, kinds)` 한 메서드.
- `IncidentAlertRow` record: 위 3.2의 출처 값을 그대로 담는다(JPQL 생성자 식).

기존 `IncidentRepository`에 메서드를 더하지 않는다. 보관·탈퇴 작업(LLD-0133·0134)이 같은 파일을 고칠 수 있어 충돌을 피한다.

**2026-12-12 개정.** 스키마 변경 없음. 모두 이미 있는 칸을 읽는다.

- `IncidentAlertRow` 끝에 사건 표의 8개 값을 붙인다: `deviceRespondedAtMs`, `promptDisplayedVia`, `resolvedBy`, `resolvedAtMs`, `emergencyCalledAtMs`, `secondAlertDueAtMs`, `secondAlertSentAtMs`, `secondAlertCancelledAtMs`. 기존 26개 값의 순서는 그대로다.
- 새 record `IncidentGuardianResponseRow(incidentRef, memberId, guardianMemberId, responseType, respondedAtMs)`. 위치는 `IncidentAlertRow`와 같은 `incident.repository`다.
- `IncidentAlertRecordRepository`에 JPQL 메서드 둘을 더한다: `findGuardianResponses(fromMs, toMs, kinds)`, `findRunGuardianResponses(runId, kinds)`. 기존 두 메서드와 같은 파일, 같은 JPQL 생성자 식이다(ADR-0044, QueryDSL 없음). `IncidentGuardianResponseRepository`에는 더하지 않는다. 내보내기 조회를 한 파일에 두는 위 이유와 같다.

## 5. 처리 흐름

### 5.1 요청
1. `SecurityConfig`의 `/api/v1/admin/**` `hasRole("ADMIN")`로 관리자만 들어온다. `AdminAccessLogInterceptor`(LLD-0057)가 관리자·시각·경로·쿼리 키 이름(`from&to`)·결과를 남긴다. 쿼리 값은 남기지 않는다.
2. `IncidentAlertExportService.export(from, to)`가 `from < to`, 31일 이하를 검사한다. 어기면 `SENSOR_EXPORT_RANGE_INVALID`(400, 「내보내기 시간대가 올바르지 않습니다.」)를 그대로 쓴다.
3. 한국 시간을 epoch ms로 바꿔 JPQL 한 문장으로 읽는다.

```sql
select … from Incident i
  left join DecisionRecord d on d.decisionId = i.decisionId
  left join SensorBatch b on b.batchId = d.triggerBatchId
 where i.openedAtMs >= :fromMs and i.openedAtMs < :toMs and i.kind in :kinds
 order by i.openedAtMs, i.id
```

`decision_record.decision_id`·`sensor_batch.batch_id`는 UK라 한 사건이 두 줄이 되지 않는다. `incident.opened_at_ms`만으로 거는 인덱스는 없다. 사건은 위급 판정마다 하나라 행 수가 작아 이번에는 범위 스캔으로 둔다.

4. 머리글 + 행을 UTF-8 CSV로 만든다. 스프레드시트가 수식으로 읽는 문자(`= + - @` 탭·CR)로 시작하는 문자열은 앞에 작은따옴표를 붙인다(LLD-0108과 같은 규칙). AI 사유 원문이 들어가기 때문이다. BOM은 붙이지 않는다(LLD-0108과 같음). 엑셀에서는 「데이터 가져오기」로 UTF-8을 지정해 연다.
5. 로그에는 기간 일수 없이 **행 수만** 남긴다. 회원 ID·심박·사유를 남기지 않는다(#639).

### 5.2 `senior_response` 계산

서버가 상태를 정하는 규칙(LLD-0070 5.2)과 같은 기준으로 계산한다. 응답 시각이 마감과 같거나 늦으면 늦은 응답이다.

| 조건 | 값 |
| --- | --- |
| `response = HELP` | `HELP` |
| `response = OK`이고 `responded_at_ms < respond_by_ms` | `OK` |
| `response = OK`이고 마감과 같거나 뒤 | `NO_RESPONSE` (늦은 응답. `response` 칸에 `OK`가 남는다) |
| 응답 없음, 내보낸 시각이 마감 이후 | `NO_RESPONSE` |
| 응답 없음, 아직 마감 전 | `PENDING` |

늦은 `OK`를 `NO_RESPONSE`로 두는 이유: 서버는 이미 그 사건을 무응답으로 보고 보호자 단계로 올렸다. 「괜찮아요 비율」에 넣으면 보호자에게 간 알림이 괜찮았던 일로 잡힌다. 원래 값은 `response`에 남아 연구팀이 다시 나눌 수 있다.

### 5.3 ADR-0042 값은 칸을 두고 비운다

빼는 대신 빈칸으로 둔다. 연구팀이 이 CSV로 분석 양식을 먼저 만들면, ADR-0042 뒤 값이 채워져도 칸 순서가 바뀌지 않아 양식을 고치지 않는다. 비어 있는 것이 「현재 남지 않음」이라는 뜻임은 Swagger와 3.3 표에 적는다.

### 5.4 보호자 알림 칸 두 가지

- `guardian_alert_queued_at_ms`(`incident.initial_alert_sent_at_ms`): 보호자 최초 알림을 발송 대기열에 넣은 시각이다. 모든 사건에 남는다. 다만 가족이 없거나 방장이 0명이면 발송 없이도 이 시각이 찍힌다(LLD-0070 5.3, 게이트를 닫는 용도). 또 `self-check-first=false`(현재 기본값)이면 사건이 열리자마자 찍혀, 어르신 응답과 무관하게 모든 사건이 보호자 단계에 들어간다.
- `guardian_push_delivered`·`_at_ms`(`decision_record.alert_delivered`·`alert_at_ms`): FCM이 받아 준 첫 성공이다. 회차 있는 알림만 남는다. 「보호자에게까지 간 비율」은 이 칸이 더 정확하다.

### 5.5 2026-12-12 개정: 새 열과 보호자별 대응 파일 만들기

1. 기존 두 알림 조회(`findAlertRecords`, `findRunAlertRecords`)의 SELECT 끝에 사건 표의 8개 값(`i.deviceRespondedAtMs`부터 `i.secondAlertCancelledAtMs`)을 더한다. **조인은 더하지 않는다.** 그래서 줄 수는 지금과 같다.
2. 보호자 대응은 따로 한 번 읽는다.

```sql
select new …IncidentGuardianResponseRow(i.incidentRef, i.memberId, g.guardianMemberId, g.responseType, g.respondedAtMs)
  from IncidentGuardianResponse g
  join Incident i on i.id = g.incidentId
 where i.openedAtMs >= :fromMs and i.openedAtMs < :toMs and i.kind in :kinds   -- 회차는 i.runId = :runId
 order by i.openedAtMs, i.id, g.respondedAtMs, g.id
```

3. `IncidentAlertExportService`가 이 목록을 `incidentRef`별로 처음 나온 행 하나씩 모아(첫 대응 규칙 3.4.4는 위 `order by`와 이 한 곳이 정한다) 알림 줄의 40~42열을 채운다. 대응이 없는 알림은 빈칸이다.
4. `exportGuardianResponses(from, to)`는 `export`와 같은 기간 검사 뒤 같은 목록을 그대로 CSV로 만든다. 수식 방지, 따옴표 규칙은 기존 `line`, `escape`를 쓴다. 새 값은 숫자와 enum이라 작은따옴표가 붙을 일은 없다.
5. 로그는 지금처럼 행 수만 남긴다(알림 행 수, 대응 행 수). 회원 ID를 남기지 않는다.
6. **두 조회는 같은 스냅샷에서 읽는다.** 따로 읽으면 그 사이에 첫 대응과 2차 알림 취소가 함께 커밋될 때 같은 줄에 첫 대응만 채워지고 취소 시각은 빈다. 기간 내보내기 `export`는 `@Transactional(readOnly = true, isolation = REPEATABLE_READ)`로 묶는다. 회차 경로는 `RunExportAssembler.build`의 읽기 트랜잭션 하나 안에서 세 메서드를 부르므로 따로 묶지 않는다. 대응 파일만 내는 `exportGuardianResponses`는 조회가 하나라 묶지 않는다.

**한 문장 조인을 쓰지 않는 이유.** 사건에 대응 표를 그냥 left join하면 대응 수만큼 알림 줄이 늘어난다. 「가장 이른 행」만 붙이려면 상관 서브쿼리에 같은 시각의 동점 처리(`id` 최소)까지 두 겹이 필요하고, 그 조건이 틀리면 줄이 늘거나 빠진다. 두 번 읽고 서비스에서 고르면 알림 조회는 지금 문장 그대로라 줄 수가 바뀔 수 없고, 같은 대응 목록을 별도 파일에도 쓴다.

**조회 부담.** 알림 조회는 지금과 같은 사건 범위 스캔이다(`opened_at_ms` 단독 인덱스 없음, 4절의 기존 판단). 기간 내보내기는 같은 범위를 한 번 더 훑고, 대응 표는 유일 키 `uk_incident_guardian_response_kind(incident_id, guardian_member_id, response_type)`의 앞 칸 `incident_id`로 찾는다. 회차 조회는 `idx_incident_run_time(run_id, opened_at_ms)`를 쓴다. 사건은 위급 판정마다 하나이고 대응은 사건당 보호자 수 × 3 이하라 31일 범위에서 두 번 읽어도 작다고 본다. 운영 자료로 잰 값은 없다.

## 6. 예외 / 에러 처리

새 ErrorCode 없음.

| 상황 | 응답 |
| --- | --- |
| `from >= to` 또는 31일 초과 | 400 `SENSOR_4004` |
| `from`·`to` 누락·형식 오류 | 400 (공통 요청 검증) |
| 관리자 아님 | 403 (보안 설정) |
| 기간에 알림 없음 | 200, 머리글만 있는 CSV |

2026-12-12 개정의 보호자별 대응 API도 같은 표를 따른다. 새 ErrorCode는 없다. 기간에 대응이 없으면 200, 머리글만이다.

## 7. 인수조건 (Acceptance Criteria)

- [x] 기간 안에 열린 심박·낙상 사건이 사건마다 한 줄로 알림 시각 순서대로 내려온다. 기간 밖, `SELF_HELP_REQUEST`, `SAFE_ZONE_EXIT` 사건은 없다.
- [x] 회차 있는 심박 알림은 판정 기록의 `hr_bpm`·`hr_measured_at_ms`·`hr_accuracy`·`ai_reason`·`guardian_push_delivered`·`guardian_push_delivered_at_ms`와 판정 묶음의 `on_body`·`wear_state`가 채워진다.
- [x] 회차 없는 알림은 그 칸들이 비고 사건 칸(응답·상태·보호자 알림 단계 시각)은 채워진다.
- [x] `baseline_bpm`·`held_seconds`·`activity_state`는 머리글에 있고 값은 비어 있다.
- [x] `senior_response`가 5.2 표대로 계산된다(기한 안 OK, HELP, 정확히 마감의 OK, 응답 없음 마감 후, 마감 전).
- [x] 수식처럼 시작하는 사유 문자열은 작은따옴표가 붙고, 쉼표·따옴표가 든 값은 CSV 규칙대로 감싸진다.
- [x] `from >= to`나 31일 초과는 `SENSOR_4004`다.
- [x] 관리자 경로라 접속기록이 남고(기존 인터셉터), 로그에는 행 수만 남는다.
- [x] Swagger에 파라미터·칸 설명·오류가 반영된다.
- [x] `bash scripts/harness/verify.sh`가 통과한다.

**2026-12-12 개정(#1267)**

테스트는 `backend/CLAUDE.md` 테스트 규칙을 따른다(한글 메서드명, `@DisplayName` 「~하면 ~한다」, `// given / when / then`, BDDMockito `given`, `@BeforeEach` 상태 공유 없이 픽스처 메서드, 결과 값 검증).

- [x] **기존 31개 열 고정.** `IncidentAlertExportServiceTest`가 머리글 앞 31칸을 상수가 아닌 문자열 그대로(`alert_at_kst,…,guardian_device_received_at_ms`) 비교하고, 기존 행 기대값의 앞 31칸이 바뀌지 않는다. 지금 테스트는 머리글을 `HEADER` 상수와 비교해 순서가 바뀌어도 통과하므로 이 고정 테스트를 새로 둔다.
- [x] 머리글 32~42칸이 3.4.1 표의 이름과 순서다.
- [x] 32~39칸이 사건 행의 원천 값과 같다. 값이 없는 사건은 빈칸이다(서비스 단위 테스트와 `IncidentAlertRecordRepositoryTest`의 H2 조회 둘 다).
- [x] 보호자 둘이 여러 대응을 남긴 알림에서 40~42칸은 `responded_at_ms`가 가장 이른 행이다. 같은 밀리초면 `id`가 작은 행이다.
- [x] 대응이 없는 알림도 한 줄이고 40~42칸이 빈칸이다. 대응이 여러 행인 알림이 있어도 알림 CSV 줄 수는 사건 수와 같다(리포지토리 테스트에서 대응 3행이 달린 사건 1건 → 알림 1줄).
- [x] `GET /api/v1/admin/alert-records/guardian-responses`가 같은 기간 알림의 대응을 모두(보호자 둘, 종류 셋이면 그 행 수 그대로) 3.4.4 순서로 내보낸다. 기간 밖 알림, `SELF_HELP_REQUEST` 사건의 대응은 없고, 알림 시각이 기간 안이면 대응 시각이 `to` 뒤여도 있다. 대응이 없으면 머리글만이다.
- [x] 보호자별 대응 API도 `from >= to`, 31일 초과가 `SENSOR_4004`다.
- [x] 회차 `diagnostics/alert_records.csv`가 관리자 CSV와 같은 `HEADER`를 쓴다(LLD-0188 2026-12-12 인수조건).
- [x] Swagger(`AdminAlertRecordExportDocs`)에 새 열 설명, 기기 시계 주의, 보호자별 대응 API가 반영된다.
- [x] `bash scripts/harness/verify.sh`가 통과한다.

## 8. 영향 범위 / 마이그레이션

신규 API·저장소만 추가한다. DDL·ENUM 변경 없음. 기존 회차 내보내기와 센서 시간대 내보내기는 바뀌지 않는다.

**2026-12-12 개정.** DDL 없음, 배포 순서 제약 없음. 앱 대응은 필요 없다. 관리자 API 응답(알림 기록 CSV 머리글)이 바뀌고 관리자 API가 하나 는다.

- 깨지는 기존 테스트: `IncidentAlertRow` 생성자가 길어져 `IncidentAlertExportServiceTest.row(...)`, `RunExportAssemblerTest`의 알림 행 생성이 컴파일되지 않는다. 행을 문자열 그대로 비교하는 `기간을_주면_알림마다_한_줄씩_내보낸다`, 끝을 비교하는 `회차_알림_기록은_같은_칸이고_0건이면_머리글만이다`, `RunExportAssemblerTest.회차_알림은_세_시각과_함께_알림_기록에_쓴다`는 끝에 11칸이 붙어 기대값을 늘려야 한다. 앞 31칸의 기대값은 고치지 않는다.
- `backend/CLAUDE.md`의 `incident` 절 「알림 기록 CSV」 줄과 `run` 절 진단 파일 목록을 구현 PR에서 고친다.

**파일을 읽는 쪽(AI 담당)에게 알릴 내용.** 알림 기록 CSV 끝에 열 11개가 붙습니다. 기존 31개 열의 순서와 값은 그대로라 열 위치로 읽어도 영향이 없습니다. `device_responded_at_ms`는 어르신 기기 시계로 잰 응답 시각이라 서버 시각(`alert_at_ms`, `responded_at_ms`)과 어긋날 수 있고, 서버에 먼저 도착한 응답의 시각입니다. 반응 시간은 이 값에서 `alert_at_ms`를 빼서 보되, `responded_at_ms`보다 늦거나 `alert_at_ms`보다 이른 값은 시계 오차로 따로 봐 주세요. 보호자 첫 대응은 40~42열이고, 보호자별 대응 전체는 같은 기간으로 `guardian_responses_*.csv`(회차 zip은 `diagnostics/guardian_responses.csv`)를 받아 `incident_id`로 이으면 됩니다. 2차 알림 취소 시각이 첫 대응 시각과 같으면 보호자 대응으로 멈춘 알림입니다.

## 9. 미결정 사항 (Open Questions)

- 없음. 본인 기준값·이어진 시간·활동 상태를 언제 채울지는 ADR-0042가 정한다.

**2026-12-12 개정**

2026-12-12 결정: 아래 1, 2, 4번은 이번 범위 밖이다. 답이 오면 별도 이슈로 한다. 3번은 사용자가 개발 DB에서 확인하고, 구현은 `incident_guardian_response`만 읽는다.

- [ ] 1. **(앱 담당)** 확인 화면을 띄운 시각과 푸시를 받은 시각의 기기 시계 값. 화면 수신 신호는 요청 본문에 기기 시각이 없어(`PromptDisplayedRequest`는 `via`만) 필드를 새로 정해야 한다. 푸시 도착은 서버 API가 이미 있고 앱이 부르기만 하면 `fcm_outbox`에 남는다(LLD-0181). 둘 다 별도 이슈로 한다.
- [ ] 2. **(PM, AI 담당)** 응답 시도 이력 전체가 필요한가. `device_responded_at_ms`는 서버가 받아들인 첫 응답의 값이라, 워치에서 먼저 누르고 폰 응답이 먼저 도착한 경우 워치 시각은 `incident_response_attempt`에만 있다. 필요하면 대응 파일과 같은 방식의 `response_attempts` CSV(시도마다 한 줄: `incident_id`, `response`, `response_via`, `device_responded_at_ms`, `received_at_ms`, `outcome`)를 더한다.
- [ ] 3. **(운영자)** #739 이관이 개발 서버에서 실행됐는지. 이관 전 사건은 첫 대응이 사건 표 옛 칸에만 있을 수 있다. 확인 쿼리: `select count(*) from incident i where i.guardian_response_type is not null and not exists (select 1 from incident_guardian_response g where g.incident_id = i.incident_id)`. 0이 아니면 그 사건들의 40~42칸이 빈다. 실증 회차가 #739 이후라면 영향이 없다.
- [ ] 4. **(AI 담당)** 2차 알림 취소 이유를 칸으로 나눠야 하는가. 지금은 3.4.3의 네 경우를 시각 비교로만 가린다.

## 10. 참고

- 노션 「알림마다 판정 근거와 어르신 응답을 저장하고 내보낼 수 있게 하기」(긴급도 1) 1-1~1-3
- `IncidentService.openForAlert`(사건 열기), `IncidentEscalation`(보호자 최초 알림 게이트), `FcmOutboxTransactions.finish`(판정의 알림 도달), `SensorWindowExportService`(관리자 내보내기 패턴)
