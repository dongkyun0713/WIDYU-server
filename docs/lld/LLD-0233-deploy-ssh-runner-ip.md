# LLD-0233: 운영 배포가 배포하는 동안만 GitHub 러너 IP에 SSH를 연다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review (구현 #1313) |
| Issue | #1313 |
| 관련 ADR | [ADR-0023](../adr/ADR-0023-production-single-container-deployment.md)(단일 컨테이너 배포) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영 배포는 GitHub 러너에서 서버로 ssh와 scp를 실행한다. 운영 서버는 80과 443만 열려 있어 그대로는 첫 ssh에서 실패한다. 러너 IP는 실행마다 달라 미리 허용할 수 없다.

운영 자원 템플릿(#1307, LLD-0231)은 `EnableDeploySsh=true`일 때 22번을 허용할 IP 목록(관리형 접두사 목록, 최대 5개)과 그 목록만 바꿀 수 있는 배포 역할을 만든다. 이 문서는 그 자원을 쓰는 워크플로를 정한다.

## 2. 범위

### In scope
- `.github/workflows/deploy-prod.yml`: 역할 받기, 열기, 닫기 단계와 ssh 재시도
- `scripts/ci/deploy-ssh-access.py`(신규)와 테스트, `harness.yml`의 테스트 실행
- `docs/production-deployment.md`의 배포 접속 절

### Out of scope
- AWS 자원 정의(#1307)와 스택 갱신, 실제 배포 실행
- SSM으로 배포하는 방식으로 전환

## 3. 입력

모두 GitHub production Environment의 변수다. 비밀값이 아니다.

| 변수 | 값 |
| --- | --- |
| `PROD_DEPLOY_ROLE_ARN` | 스택 출력 `DeployRoleArn` |
| `PROD_DEPLOY_SSH_PREFIX_LIST_ID` | 스택 출력 `DeploySshPrefixListId` |
| `PROD_AWS_REGION` | 스택의 리전 |

## 4. 처리 흐름

1. 이미지 게시와 환경 값 받기가 끝난 뒤 `aws-actions/configure-aws-credentials`로 역할을 받는다. 빌드가 길어도 22번이 열려 있는 시간과 자격 증명이 있는 시간은 배포 구간뿐이다.
2. **열기**: 목록을 비우고, `https://checkip.global.api.aws/`에서 IPv4를 받아 형식과 공인 주소 여부를 확인하고, `/32`로 넣는다.
3. **배포**: 기존 ssh, scp 순서 그대로다. 접속은 10초 제한으로 6번까지 시도한다. 목록 적용 직후 보안 그룹에 반영되는 시간을 AWS 문서에서 확인하지 못해 둔 여유다.
4. **닫기**: `if: always()`로 목록을 비운다. 열기 단계가 시작되지 않았으면 건너뛴다.

목록 수정은 매번 다음 순서를 지킨다.

- 상태가 `-in-progress`면 끝날 때까지 2초 간격으로 최대 45번 조회한다.
- 조회한 버전을 `--current-version`으로 넘긴다. 버전이 다르면 AWS가 거절한다.
- 수정한 뒤 버전이 올라간 것까지 확인한다. 상태만 보면 수정 직후의 늦은 조회를 완료로 착각할 수 있다.

## 5. 선택과 버린 대안

| 항목 | 선택 | 버린 대안과 이유 |
| --- | --- | --- |
| 접속 경로 | 러너 IP를 잠깐 연다. 기존 ssh 배포와 파일 전송을 그대로 쓴다 | SSM 배포: 22번을 열 필요가 없지만 파일 전송과 결과 확인을 새로 만들고, 역할에 서버 명령 실행 권한을 줘야 한다. 고정 IP 러너: 서버 한 대를 더 운영해야 한다 |
| 닫기 보장 | 별도 단계의 `if: always()` | 배포 스크립트의 `trap`: 취소하면 GitHub이 약 10초 안에 프로세스를 끝내므로 AWS 적용을 기다릴 수 없다. `always()` 단계는 취소 뒤에도 돌고 제한은 5분이다 |
| 러너가 죽어 남은 IP | 다음 열기가 목록을 비운다. `concurrency: deploy-prod`가 동시 실행을 막아 다른 배포의 IP를 지울 일이 없다 | 정기 청소 작업: 역할을 받는 워크플로가 하나 더 필요하다. 배포가 드물어 남은 IP가 오래 갈 수 있는 점은 7절에 남긴다 |
| 비우기와 넣기 | 두 번의 수정 | 한 번에 처리: 남은 IP와 새 IP가 같은 경우를 따로 다뤄야 한다. 남은 항목이 있을 때만 수정이 한 번 는다 |
| 자격 증명 | AWS 공식 액션, 저장소의 기존 액션과 같은 메이저 태그(`@v6`) | 커밋 SHA 고정: 더 안전하지만 저장소의 다른 액션이 모두 태그다. 바꾸려면 전체를 함께 바꾼다 |

## 6. 실패 처리

| 상황 | 결과 |
| --- | --- |
| 역할을 받지 못함 | 배포하지 않는다. 연 것이 없어 닫기를 건너뛴다 |
| 주소 형식이 틀리거나 사설 주소 | 넣지 않고 실패한다 |
| 수정 거절, 적용 실패, 90초 초과 | 배포하지 않고 닫기를 시도한다 |
| 열기가 실패해 목록이 비어 있음 | 닫기는 성공한다 |
| 닫기가 실패 | 배포가 끝났어도 실행을 실패로 표시하고 Discord에 「SSH 접속 닫기 단계」로 알린다. 22번이 열려 있을 수 있어서다. 취소된 실행은 알림이 없다 |

## 7. 남는 위험

- 배포 중에는 러너 IP 하나에 22번이 열린다. 이 IP는 다른 저장소의 작업과 공유될 수 있어 SSH 키가 유일한 인증이다.
- 러너가 죽으면 다음 배포 때까지 IP가 남는다. 운영 배포 문서에 직접 지우는 방법을 적었다.
- `id-token: write`는 작업 전체에 적용돼 빌드 단계도 역할을 요청할 수 있다. 역할이 할 수 있는 일은 이 목록을 바꾸는 것뿐이다.
- 역할은 production Environment에서 온 실행을 모두 받아들인다. Environment의 배포 허용 브랜치 설정이 경계다.

## 8. 인수조건 (Acceptance Criteria)

- [x] 1. 열면 러너 IP `/32` 하나만 목록에 있고, 적용이 끝난 뒤 돌아온다. 닫으면 빈다.
- [x] 2. 목록이 5개로 가득 차 있어도 열기가 비우고 넣는다.
- [x] 3. 다른 수정이 진행 중이면 기다린 뒤 수정한다.
- [x] 4. 주소 형식이 틀리면 목록을 바꾸는 호출을 하지 않는다.
- [x] 5. 열기가 실패했어도 닫기는 성공한다. 실제로 지우지 못하면 닫기가 실패한다.
- [x] 6. 워크플로에서 열기, 배포, 닫기가 이어져 있고 닫기는 `always()`다.
- [ ] 7. 실제 AWS에서 GitHub Actions가 역할을 받아 22번을 열고 닫는다. **미실행.**
- [ ] 8. 실행을 취소해도 목록이 빈다. **미실행.**

1~6번은 가짜 `aws`와 `curl`로 확인한다.

```bash
python3 -m unittest discover -s scripts/ci -p 'test_deploy_ssh_access.py'
```

## 9. 미결정 사항 (Open Questions)

없음.

## 10. 참고

- AWS CLI: [describe-managed-prefix-lists](https://docs.aws.amazon.com/cli/latest/reference/ec2/describe-managed-prefix-lists.html), [get-managed-prefix-list-entries](https://docs.aws.amazon.com/cli/latest/reference/ec2/get-managed-prefix-list-entries.html), [modify-managed-prefix-list](https://docs.aws.amazon.com/cli/latest/reference/ec2/modify-managed-prefix-list.html), [공인 IP 확인 주소](https://docs.aws.amazon.com/cli/latest/userguide/cli-services-ec2-sg.html)
- GitHub: [실행 취소 동작](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-cancellation), [러너 이미지의 AWS CLI](https://github.com/actions/runner-images/blob/main/images/ubuntu/Ubuntu2404-Readme.md), [configure-aws-credentials](https://github.com/aws-actions/configure-aws-credentials)
