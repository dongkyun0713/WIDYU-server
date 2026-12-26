# LLD-0236: 커밋의 비밀값과 라이브러리 취약점을 검사한다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1323) |
| Issue | #1323 |
| 관련 ADR | - |
| 작성자 | Claude |
| 작성일 | 2026-12-27 |

## 1. 목적 / 배경

공개 저장소이고 AI 에이전트가 커밋을 많이 만든다. 비밀값이 섞인 커밋은 push하는 순간 공개되고, 뒤에 지워도 이력에 남는다. 라이브러리의 알려진 취약점을 확인하는 검사도 없다.

## 2. 범위

### In scope
- 비밀값: `.gitleaks.toml`, `.github/workflows/secret-scan.yml`, `scripts/harness/pre-bash-guard.sh`의 `git commit` 검사
- 취약점: `.github/workflows/dependency-scan.yml`, `.github/dependabot.yml`

### Out of scope
- 발견된 취약점 수정, 취약점으로 PR 막기, 브랜치 보호 설정
- `docker-compose*.yml`의 이미지 버전 갱신, `infra/`의 설정 검사

## 3. 비밀값 검사

| 시점 | 검사 대상 | 발견 시 | 검사를 못 할 때 |
| --- | --- | --- | --- |
| 에이전트의 `git commit` 직전 | 그 커밋에 들어갈 내용 | 명령을 막고 파일, 줄, 종류를 알린다 | gitleaks가 없거나 실행이 실패하면 경고하고 통과한다 |
| PR | PR이 더한 커밋 전부(넣었다가 지운 값 포함) | 체크 실패 | 체크 실패 |

- 어느 쪽도 값을 출력하지 않는다.
- 커밋 전 훅은 명령을 실행하기 전에 돈다. `git add x && git commit`이면 x가 아직 인덱스에 없으므로, 인덱스 사본에 같은 `git add`를 해 보고 그 사본을 검사한다. `commit -a`와 `commit <경로>`도 같은 방식이다. 원래 인덱스는 바꾸지 않는다.
- 사람이 터미널에서 직접 하는 커밋과, 같은 명령 안에서 파일을 만들어 바로 커밋하는 경우는 훅이 잡지 못한다. PR 검사가 잡지만 그때는 이미 공개된 뒤이므로 값을 폐기해야 한다.
- 병합 커밋에서 충돌을 풀며 새로 넣은 값은 PR 검사가 보지 못한다.

### 기존 이력

2026-12-27 develop `16d1f592`까지의 전체 이력에서 33건이 걸렸고 모두 오탐이다. 서로 다른 값은 아래 세 종류뿐이며 `.gitleaks.toml`에 이유와 함께 허용했다. 허용 뒤 전체 이력 검사는 0건이다.

| 종류 | 오탐인 이유 |
| --- | --- |
| Swagger 예시 토큰 | 앞부분만 적고 말줄임표로 끝난다 |
| 테스트 전용 AES 키 | `0123456789abcdef`를 두 번 이은 값이다 |
| 네이버 로그인 단위 테스트의 리프레시 토큰 | 16글자의 가짜 값이다 |

폴더 단위로는 허용하지 않는다. 테스트 폴더에 섞인 진짜 값을 놓치기 때문이다.

## 4. 취약점 검사

Trivy가 HIGH와 CRITICAL을 실행 요약에 남긴다. 발견해도 체크는 성공한다. 의존성이나 Dockerfile이 바뀐 PR과 매주 월요일 10시(한국 시간)에 돈다.

| 대상 | 방법 | 2026-12-27 건수 |
| --- | --- | --- |
| admin 패키지, Dockerfile 설정 | 소스 검사 | HIGH 1 |
| API 이미지(백엔드 라이브러리, OS 패키지) | 이미지를 만들어 검사 | CRITICAL 17, HIGH 76 |
| alert-relay 이미지 | 이미지를 만들어 검사 | HIGH 53 |

Gradle 잠금 파일이 없어 소스만 검사하면 백엔드 라이브러리가 한 건도 나오지 않는다. 그래서 이미지 안의 JAR를 검사한다.

## 5. 라이브러리 갱신

Dependabot이 매주 월요일 9시에 gradle, npm(admin), docker, github-actions별로 PR을 하나씩, 많아도 4개 연다. 큰 버전 갱신은 코드 수정이 따르므로 열지 않는다. github-actions는 저장소가 `v4` 같은 큰 버전 태그를 써서 큰 버전도 연다.

## 6. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| gitleaks 실행 | 고정 버전 실행 파일을 받아 체크섬 확인 | `gitleaks-action`: 조직 저장소는 라이선스 키가 필요하다 |
| 커밋 전 검사 위치 | 기존 명령 가드 | Git pre-commit 훅: 저장소에 Git 훅을 설치하는 절차가 없어 새로 만들어야 한다 |
| 오탐 처리 | 값의 모양으로 허용 | 커밋별 기준선 파일: 같은 테스트 키를 새 테스트에 쓸 때마다 다시 걸린다 |
| Trivy 결과 위치 | 실행 요약 | GitHub 보안 탭(SARIF): 이 저장소의 PR은 포크에서 오므로 토큰에 업로드 권한이 없다 |

gitleaks와 Trivy의 버전은 워크플로에 적혀 있고 Dependabot이 올려 주지 않는다. 손으로 올린다.

## 7. 인수조건 (Acceptance Criteria)

- [x] 1. 비밀값을 넣었다가 지운 PR도 검사가 실패하고, 로그에 값이 없다.
- [x] 2. develop 이력에만 있는 값은 새 PR을 막지 않는다.
- [x] 3. `git add x && git commit`, `commit -a`, `commit <경로>`에서 비밀값이 있으면 커밋을 막는다. 커밋에 들어가지 않는 변경은 막지 않는다.
- [x] 4. gitleaks가 없거나 실패하면 경고하고 통과한다.
- [x] 5. 전체 이력 검사가 0건이다.
- [ ] 6. Dependabot이 묶음 PR을 연다. **미실행.** develop에 머지된 뒤 확인한다.

1, 2번은 임시 저장소에서 워크플로의 스크립트를 진짜 gitleaks로 실행해 확인했다. 3, 4번은 `scripts/harness/test_secret_gate.py`가 확인한다.

## 8. 영향 범위 / 마이그레이션

서버 코드와 배포는 바뀌지 않는다. 커밋 전 검사를 쓰려면 `brew install gitleaks`가 필요하다. 훅은 원본 체크아웃의 스크립트를 실행하므로 원본 체크아웃의 develop을 갱신해야 켜진다.

## 9. 미결정 사항 (Open Questions)

- [ ] 1. develop에 브랜치 보호가 없어 검사가 실패해도 머지할 수 있다. `gitleaks`를 필수 체크로 지정할지 정해야 한다.
- [ ] 2. 취약점으로 PR을 막는 시점과 기준. 지금 건수를 줄인 뒤 정한다.

## 10. 참고

- [gitleaks](https://github.com/gitleaks/gitleaks), [trivy-action](https://github.com/aquasecurity/trivy-action), [Dependabot 설정](https://docs.github.com/en/code-security/dependabot/working-with-dependabot/dependabot-options-reference)
