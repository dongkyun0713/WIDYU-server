# LLD-0237: 운영 서버가 멈춘 것을 서버 밖에서 감지한다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1324) |
| Issue | #1324 |
| 관련 ADR | - |
| 작성자 | Claude |
| 작성일 | 2026-12-27 |

## 1. 목적 / 배경

운영 알림은 운영 서버 안의 Grafana가 보낸다(LLD-0234). 서버가 통째로 멈추면 Grafana도 멈춰 아무 알림도 오지 않는다. 서버 밖에서 상태를 확인해 이 경우를 알린다.

## 2. 범위

### In scope
- `.github/workflows/uptime.yml`: 5분 간격 예약 실행
- `scripts/ci/uptime-check.sh`: 상태 확인, 직전 상태 조회, 알림. 테스트는 `scripts/ci/test_uptime_check.py`
- `docs/production-deployment.md`의 모니터링 절

### Out of scope
- 개발 서버 감시, 응답 시간 측정, 로그인 같은 기능 단위 확인
- RDS와 CPU 크레딧(LLD-0234 9절)

## 3. 설정

| 종류 | 이름 | 값 |
| --- | --- | --- |
| 저장소 변수 | `UPTIME_HEALTH_URL` | 확인할 전체 주소. 없으면 실행을 건너뛴다 |
| 저장소 비밀값 | `DISCORD_DEPLOY_WEBHOOK_URL` | 이미 있는 배포 알림 채널의 주소 |

`vars.PROD_DOMAIN`은 production Environment의 변수다. 쓰려면 작업에 `environment: production`을 붙여야 하는데, 그러면 5분마다 배포 기록이 하나씩 생기고 감시 작업이 운영 비밀값에 접근할 수 있게 된다. 그래서 저장소 변수를 따로 둔다.

## 4. 처리 흐름

1. 주소에 요청한다. 10초 안에 성공 응답이 오고 본문의 `status`가 `UP`이어야 정상이다. 실패하면 30초 간격으로 모두 4번 시도한다.
2. 직전에 성공으로 끝난 실행을 조회해 직전 상태를 읽는다. 기록이 없으면 정상으로 본다.
3. 상태가 달라졌을 때만 Discord로 알린다.
4. 실패 상태면 `Record down state` 단계를 실행한다. 다음 실행은 이 단계가 실행됐는지로 직전 상태를 안다.

| 직전 | 지금 | 알림 |
| --- | --- | --- |
| 정상 또는 기록 없음 | 정상 | 없음 |
| 정상 또는 기록 없음 | 실패 | 서버 응답 없음 |
| 실패 | 실패 | 없음 |
| 실패 | 정상 | 서버 응답 복구 |

## 5. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| 직전 상태의 위치 | 직전 실행의 단계 실행 여부 | 실행 자체를 실패로 끝내기: 더 단순하지만 장애가 이어지는 동안 GitHub이 실행마다 실패 메일을 보낼 수 있다. 캐시나 파일: 저장소가 하나 더 생긴다 |
| 실행 위치 | GitHub Actions | 외부 감시 서비스: 더 정확하지만 계정과 설정을 따로 관리해야 한다. 6절의 한계가 문제가 되면 옮긴다 |

## 6. 실패 처리와 한계

- 직전 상태 조회나 Discord 전송이 실패하면 실행이 실패로 끝난다. 실패한 실행은 직전 상태로 치지 않으므로 다음 실행이 같은 변화를 다시 알린다.
- GitHub의 예약 실행은 최소 간격이 5분이고, 부하가 크면 늦어지거나 건너뛸 수 있다. 장애를 5분 안에 안다고 보장하지 않는다.
- 공개 저장소는 60일 동안 활동이 없으면 GitHub이 예약 실행을 끈다.
- GitHub Actions나 Discord에 장애가 나면 알림도 멈춘다.
- 배포로 약 2분 넘게 응답이 끊기면 장애와 똑같이 알린다. 운영 배포의 실제 중단 시간은 재지 않았다.
- 러너와 서버 사이의 통신 문제도 서버 장애로 보인다.
- 공개 저장소의 표준 러너는 실행 시간 요금이 없다.

## 7. 인수조건 (Acceptance Criteria)

- [x] 1. 4절 표대로 상태가 바뀔 때만 알린다.
- [x] 2. 3번 실패하고 4번째에 성공하면 정상으로 본다.
- [x] 3. 응답이 와도 본문이 `UP`이 아니면 실패로 본다.
- [x] 4. 조회나 전송이 실패하면 상태를 남기지 않고 실행이 실패한다.
- [ ] 5. 실제 예약 실행이 운영 주소를 확인한다. **미실행.** develop에 머지하고 저장소 변수를 넣은 뒤 확인한다.
- [ ] 6. 실제 Discord 채널에 장애와 복구 알림이 온다. **미실행.**

1~4번은 가짜 `curl`과 `gh`로 확인한다.

```bash
python3 -m unittest discover -s scripts/ci -p 'test_uptime_check.py'
```

## 8. 영향 범위 / 마이그레이션

서버 코드와 배포는 바뀌지 않는다. 저장소 변수를 넣기 전까지는 실행이 모두 건너뛴다.

## 9. 미결정 사항 (Open Questions)

없음.

## 10. 참고

- GitHub: [예약 실행](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#schedule), [실행 요금](https://docs.github.com/en/billing/concepts/product-billing/github-actions)
