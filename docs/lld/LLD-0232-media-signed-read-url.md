# LLD-0232: 프로필과 앨범을 서명 주소로 내려주어 운영 버킷을 전부 비공개로 둔다

> Low-Level Design. 이 문서는 해당 기능 구현과 PR 본문의 **오라클(ground truth)** 이다.

| 항목 | 값 |
| --- | --- |
| 상태 | Review |
| Issue | #1312 |
| 관련 ADR | ADR-0004(서버 경유 업로드), ADR-0015(직접 업로드). [LLD-0194](LLD-0194-s3-private-prefixes-signed-read-url.md)가 범위 밖으로 둔 `profile/`, `albums/` 비공개 전환을 잇는다. 운영 버킷 정의는 #1307(LLD-0231) |
| 작성자 | Claude |
| 작성일 | 2026-12-26 |

## 1. 목적 / 배경

운영 S3 버킷은 공개 읽기를 모두 막는다(사용자 결정, 2026-12-26). 지금 서버는 프로필 사진과 앨범(사진, 영상, 썸네일)의 주소를 버킷 주소 그대로 내려주므로, 운영을 그대로 열면 앱 화면, 푸시 이미지, 알림센터, 관리자 화면의 사진이 모두 403이 된다.

이 작업은 두 경로의 주소도 서버가 서명 주소로 내려줄 수 있게 하고 운영에서만 켠다. 개발 서버의 동작은 바뀌지 않는다.

## 2. 범위

### In scope
- 변경 모듈: widyu-api. 스키마 변경 없음
- 설정 두 개: `cloud.aws.s3.media-public-read`(기본 `true`), `cloud.aws.s3.media-read-url-ttl`(기본 `48h`)
- 응답, STOMP 메시지, FCM 본문의 주소 필드를 JSON으로 쓸 때 서명(5절)
- 새 필드가 서명을 빠뜨리면 실패하는 테스트(5.3절)
- 운영 compose, 배포 전 검사, 배포 문서

### Out of scope
- 개발 서버 버킷의 비공개 전환. 바꾸려면 `S3_MEDIA_PUBLIC_READ=false`로 배포한 뒤 버킷 정책을 바꾼다(8절)
- CloudFront 서명 쿠키나 서명 주소(5.5절)
- 앱 코드. 앱 저장소는 읽기만 했다(6절)
- 복약 인증 사진. LLD-0194대로 서비스가 서명하고 유효 시간은 10분이다

## 3. 주소가 나가는 곳

저장 값은 `member.profile_image`, `album_media_url.media_url`, `album_thumbnail_url.thumbnail_url`과, 접수 때 프로필 주소를 복사한 `fcm_notification.image`, `fcm_outbox.image`다. 이 값을 꺼내는 코드와 주소처럼 보이는 응답 필드를 모두 찾았다. HTTP 26곳, STOMP 2곳, FCM 1곳이다.

| 나가는 곳 | 필드 |
| --- | --- |
| `GET /api/v1/albums/feed` | `authorProfileImage`, `mediaUrls`, `thumbnailUrls`, 본 사람 `profileImage` |
| `GET /api/v1/albums/media` | `thumbnailUrl` |
| `GET /api/v1/albums/{albumId}` | `mediaUrls`, `thumbnailUrls`, 작성자와 본 사람 `profileImage`, 댓글과 답글의 `profileImage` |
| `PATCH /api/v1/albums/{albumId}` | `mediaUrls` |
| `GET /api/v1/albums/calendar/family` | `mediaUrls`, `thumbnailUrls`, 작성자와 본 사람 `profileImage` |
| `GET /api/v1/home/guardian/cards`, `GET /api/v1/home/senior/cards` | `albums[].thumbnailUrl` |
| `GET /api/v1/home/guardian/seniors` | `profileImage` |
| `GET /api/v1/goals/home/families` | `profileImage` |
| `POST /api/v1/members/guardians/family/join` | 시니어 `profileImage` |
| `GET /api/v1/mypage/guardian`, `/profile`, `/seniors`, `/seniors/{memberId}`, `/family/members` | `profileImage` |
| `GET /api/v1/mypage/senior`, `/profile` | `profileImage` |
| `GET /api/v1/location/realtime/seniors`, `/senior/{memberId}`, `/senior/{memberId}/trail` | `profileImage` |
| `GET /api/v1/notifications` | `imageUrl` |
| `GET /api/v1/fcm` | `image` |
| `GET /api/v1/admin/albums` | `thumbnail` |
| `GET /api/v1/admin/members/{memberId}` | `recentAlbums[].thumbnail` |
| `GET /api/v1/admin/seniors` | `profileImage` |
| `GET /api/v1/admin/seniors/{memberId}/live-status` | `location.profileImage` |
| STOMP `/topic/location/senior/{memberId}` | `profileImage` |
| STOMP `/user/queue/location/ack` | `profileImage` |
| FCM 본문 | `message.notification.image`. 발송 대기 행, DB 장애 중 긴급 알림, 관리자 시험 발송이 모두 `FcmHttpTransport`를 지난다 |

- `UnlockedAlbumsResponse`, `SeniorProfileResponse`는 지금 쓰는 컨트롤러가 없지만 필드가 있어 함께 표시했다.
- 연구 회차 내보내기, 기간 내보내기, 알림 기록과 위치 열람 CSV에는 이 주소가 없다.
- 약품 사진(`imageUrl`, `itemImage`)은 공공 약품 API의 외부 주소라 대상이 아니다.
- 요청으로 이 주소를 되돌려 받는 API는 없다.

## 4. 설정

| 설정 | 환경변수 | 기본 | 운영 |
| --- | --- | --- | --- |
| `cloud.aws.s3.media-public-read` | `S3_MEDIA_PUBLIC_READ` | `true`: 저장한 주소를 그대로 준다 | `docker-compose.prod.yml`이 `"false"`로 고정 |
| `cloud.aws.s3.media-read-url-ttl` | `S3_MEDIA_READ_URL_TTL` | `48h` | 기본값. 환경 파일로 바꿀 수 있다 |

- 공개 경로 목록 대신 참, 거짓 하나로 둔다. 목록이면 운영 값이 「빈 문자열」이 되는데, compose의 `:-`는 빈 값을 기본값으로 되돌려 공개로 잘못 돌아간다.
- 운영은 환경 파일이 아니라 compose에 고정한다. 운영 버킷은 항상 비공개라 고를 값이 아니다. `validate-prod.py`가 최종 값이 `false`인지 확인한다.
- 유효 시간은 두 설정 모두 초 단위로 2초 이상 7일 이하여야 하고, 아니면 기동이 실패한다. 7일은 IAM 사용자 키로 만든 SigV4 서명 주소의 상한이다.

응답의 필드 이름과 타입은 그대로다. 운영에서는 값 뒤에 `?X-Amz-...&X-Amz-Signature=...`가 붙는다.

## 5. 처리 흐름

1. 서비스와 DTO는 지금처럼 저장 주소를 다룬다. DB, Redis, 발송 대기 행에 저장하는 값도 원래 주소다.
2. 저장 주소를 담는 응답 필드에 `@StoredFileUrl`을 붙인다(`String`, `List<String>`).
3. `StoredFileUrlJacksonConfig`가 Jackson 모듈을 등록한다. 표시한 필드를 JSON으로 쓸 때 `S3ReadUrlSigner.readableUrl`을 거친다. HTTP 응답, STOMP 메시지, `FcmHttpTransport`가 모두 Spring Boot의 공용 `ObjectMapper`를 쓴다.
4. `readableUrl`은 `media-public-read`가 `true`면 `profile/`, `albums/` 주소를 그대로 돌려주고, `false`면 `media-read-url-ttl`짜리 서명 주소를 만든다. 다른 경로는 두 경우 모두 LLD-0194대로 `private-read-url-ttl`로 서명한다. 외부 주소, 빈 문자열(처리 중인 영상 자리), null은 그대로다.

서명은 로컬 계산이라 트랜잭션, 네트워크와 무관하다.

### 5.1 처리 위치 비교

| 방식 | 빠뜨릴 위험 | 다른 문제 | 판단 |
| --- | --- | --- | --- |
| 서비스마다 `readableUrl` 호출(LLD-0194 방식) | 큼. 서비스와 팩토리 수십 곳을 고치고 새 응답마다 기억해야 한다 | DTO 팩토리 인자가 모두 바뀐다 | 채택 안 함 |
| 모든 문자열을 직렬화 단계에서 검사 | 없음 | 사용자가 댓글이나 약 등록 요청에 적은 버킷 주소도 서명해 준다. 만료된 주소를 가진 사람이 새 주소를 받아 갈 수 있다 | 채택 안 함 |
| 표시한 필드만 직렬화 단계에서 서명 | 표시를 빠뜨릴 수 있다. 5.3절 테스트로 막는다 | 응답 필드에 애너테이션이 붙는다 | **채택** |

### 5.2 저장 값

- `fcm_notification.image`, `fcm_outbox.image`에는 접수 시점의 원래 프로필 주소가 있다(`FcmOutboxService`). 이미 쌓인 알림 이력도 목록을 열 때 새로 서명되므로 이관이 필요 없다. 두 열은 `varchar(255)`라 367자인 서명 주소는 들어가지도 않는다.
- Redis의 긴급 알림 명단은 같은 매퍼로 쓰지만 필드에 표시가 없어 원래 주소로 남는다. 테스트로 확인한다.
- 프로필을 바꾸면 옛 객체를 지우므로, 예전 알림의 사진이 비는 것은 지금과 같다.

### 5.3 누락 방지

`StoredFileUrlCoverageTest`가 두 가지를 본다.

1. 이름: DTO 패키지에서 이름이 `image`, `thumbnail`, `photo`, `video`, `picture`, `avatar`, `media`, `url`(복수 포함)로 끝나는 문자열 필드는 표시가 있거나 예외 목록에 있어야 한다.
2. 출처: 프로필, 앨범, 알림 이미지 값을 꺼내는 소스 파일은 표시를 쓰거나 검토 목록에 있어야 한다. 이름이 낯선 필드도 여기서 걸린다.

목록에만 남은 항목도 실패로 본다. 네이티브 SQL로 주소를 직접 읽는 코드와, 이미 표시를 쓰는 파일에 낯선 이름으로 더한 필드는 이 테스트로 잡지 못한다.

### 5.4 유효 시간과 캐시

운영 기본값으로 48시간을 제안한다. 같은 객체의 주소는 유효 시간의 절반인 24시간 동안 재사용하므로, 서버가 내주는 주소는 항상 24시간 이상 남아 있다.

| 쓰임 | 필요한 시간 | 48시간일 때 |
| --- | --- | --- |
| 푸시 이미지 | 일반 푸시는 최대 24시간(`FCM_DELIVERY_NORMAL_TTL`) 뒤에 도착하고 기기가 그때 이미지를 받는다 | 보낼 때 24시간 이상 남아 있어 기한 안에 도착한 푸시의 이미지가 열린다 |
| 알림센터 | 없음. 목록을 열 때마다 서명한다 | 문제없음 |
| 영상 재생 | S3는 요청을 받을 때 만료를 본다. 이미 시작한 응답은 이어지지만, 만료 뒤 탐색이나 반복 재생의 새 범위 요청은 403이다 | 화면을 24시간 넘게 열어 둔 경우에만 걸린다 |
| 이미지 캐시 | 두 앱이 주소 전체를 캐시 키로 쓴다. 주소가 바뀌면 다시 받는다 | 같은 사진을 하루 한 번쯤 다시 받는다 |

| 유효 시간 | 다시 받는 간격 | 새어 나간 주소가 열리는 기간 | 푸시 이미지 |
| --- | --- | --- | --- |
| 10분(LLD-0194 값) | 5분 | 최대 10분 | 늦게 온 푸시는 빈다 |
| 24시간 | 12시간 | 최대 24시간 | 12시간 넘게 늦으면 빌 수 있다 |
| **48시간** | 24시간 | 최대 48시간 | 기한 안이면 열린다 |
| 7일(상한) | 3.5일 | 최대 7일 | 열린다 |

사진은 원본이 곧 썸네일이라 다시 받는 비용이 크고, 푸시가 24시간을 요구하므로 이를 만족하는 가장 짧은 값을 골랐다. 푸시, 프로필, 앨범을 나누면 앨범을 더 짧게 둘 수 있지만 이미지 재수신이 늘고 설정이 많아져 나누지 않았다. 복약 인증 사진은 10분 그대로다.

- **캐시 상한을 10,000에서 50,000으로 올린다.** 상한을 넘고 만료 항목도 없으면 캐시를 비우고, 그러면 앱이 사진을 한 번씩 다시 받는다. 재사용 시간이 5분에서 24시간으로 늘어 하루에 조회한 서로 다른 객체가 모두 남으므로 10,000은 사용자 100명이 하루 100장씩만 봐도 찬다. 개발 PC에서 9,000건을 넣어 잰 값은 항목당 560바이트라 50,000건이면 약 28MB, 운영 힙 768MB의 4% 이하다.
- 새로 서명하는 데 건당 84~91마이크로초, 재사용은 1~3마이크로초였다(개발 PC, 3회). 서명은 객체마다 하루 한 번쯤이다.
- 서버를 다시 띄우면 캐시가 비어 앱이 사진을 한 번 다시 받는다. 이미 내준 주소는 만료까지 유효하다.
- 운영 AWS 키를 바꾸고 옛 키를 끄면 그 키로 서명한 주소가 바로 막힌다. 새 키로 배포하고 48시간 뒤에 옛 키를 끄면 영향이 없다.

### 5.5 감수하는 단점과 대안

- 서명 주소는 가진 사람이 만료까지 누구나 열 수 있다. 가족에서 나간 보호자도 이미 받은 주소를 최대 48시간 연다. 지금의 공개 주소는 기한이 없다.
- 응답이 주소마다 약 270자 길어진다. FCM 본문도 그만큼 는다. 한도는 4KB인데, 가장 긴 제목, 본문, `data`를 합친 크기는 재지 않았다.
- CloudFront 서명 쿠키를 쓰면 주소가 고정돼 캐시가 유지되지만, 두 앱의 이미지, 영상 요청에 쿠키를 붙여야 하고 자원이 는다. 지금은 앱 수정 없이 되는 방법을 택했다.

## 6. 앱 대응

위듀(`WIDYU-widyu` `38507a6d`)와 위듀케어(`WIDYU-care` `3b6dff31`)의 2026-12-26 기준 기본 브랜치 코드를 읽었다. **앱 수정 없이 동작한다고 본다.** 실기기로는 확인하지 않았다.

확인한 사실:

- 두 앱 모두 받은 주소를 그대로 연다. 사진은 `CachedNetworkImage`와 `Image.network`, 영상은 `VideoPlayerController.networkUrl(Uri.parse(url))`, 위듀케어 지도의 프로필은 Dio GET이다. S3 주소를 조립하거나 쿼리를 떼는 코드는 없다.
- 영상인지는 응답의 `mediaTypes`로 판단한다. 주소 끝 확장자를 보는 코드가 없어 쿼리가 붙어도 된다.
- 주소를 기기 저장소(SharedPreferences, SecureStorage, SQLite)에 저장하는 코드는 없다. 이미지 라이브러리의 디스크 캐시만 주소를 키로 쓴다.
- 사진이 403이면 두 앱 모두 자리표시를 보여 주고 앱은 멈추지 않는다.
- 두 앱의 iOS 프로젝트에 알림 확장(Notification Service Extension)이 없어 iOS는 지금도 푸시 이미지를 표시하지 않는다. 위듀케어는 앱을 보고 있을 때 띄우는 알림에 이미지를 넣지 않는다.
- 위듀케어는 응답 본문을 `debugPrint`로 남기는 인터셉터를 조건 없이 붙인다. 서명 주소도 기기 로그에 남는다.

추정:

- Android는 앱이 꺼져 있을 때 Firebase SDK가 푸시 수신 시점에 이미지를 받는다. 24시간 안에 받으면 열린다.
- 앱을 메모리에 24시간 넘게 둔 채 다시 열면 옛 주소의 사진과 영상이 비어 보일 수 있고, 화면을 새로 고치면 돌아온다.

앱에서 하면 좋은 것(필수 아님): 캐시 키를 쿼리를 뺀 주소로 두면(`CachedNetworkImage`의 `cacheKey`) 하루 한 번의 재수신도 없어진다. 위듀케어의 응답 로그를 디버그 빌드로 한정하면 서명 주소가 기기 로그에 남지 않는다.

## 7. 업로드

비공개 버킷에서도 업로드 코드는 그대로다. 객체 ACL을 지정하는 코드가 없어(`PutObject`, `CopyObject`, 분할 업로드, 서명 PUT 모두 확인) 공개 차단이 켜진 버킷이 거절할 요청이 없다. 서명 PUT, 복사, HEAD, 삭제는 서버 IAM 사용자의 권한으로 동작하고, 필요한 권한은 #1307 템플릿의 앱 사용자 정책(객체 읽기, 쓰기, 삭제, 분할 업로드 중단, 목록)에 들어 있다. 실제 비공개 버킷에서는 확인하지 않았다.

## 8. 영향 범위 / 마이그레이션

- **개발 서버**: 새 환경변수가 없으면 `true`라 응답과 푸시가 지금과 같다.
- **개발 서버를 비공개로 바꿀 때**: `S3_MEDIA_PUBLIC_READ=false`로 배포하고, 사진이 보이는지 확인한 뒤 버킷 정책의 공개 읽기를 지운다. 되돌릴 때는 정책을 먼저 되돌린다. `S3_BASE_URL`로 시작하지 않는 옛 저장 주소는 서명되지 않으므로 먼저 찾아 정리한다.
- **운영**: 환경 파일에 넣을 값이 없다. `S3_BASE_URL`은 버킷 주소와 같아야 한다.
- **DB**: 변경 없음.
- **롤백**: 운영에서 이 변경만 되돌리면 비공개 버킷이라 사진이 403이 된다.

## 9. 인수조건 (Acceptance Criteria)

- [x] AC1. `media-public-read=false`면 `profile/`, `albums/` 저장 주소가 `media-read-url-ttl`짜리 서명 주소로 바뀐다. 기본 `X-Amz-Expires=172800`
- [x] AC2. 기본값(`true`)이면 두 경로의 주소가 저장한 값 그대로다. 복약 인증 사진은 두 경우 모두 10분 서명 주소다
- [x] AC3. HTTP 응답, STOMP 메시지, FCM 본문이 모두 서명 주소를 싣는다
- [x] AC4. 3절의 필드가 모두 표시돼 있고, 새 주소 필드나 새 사용처가 표시와 검토 없이 들어오면 테스트가 실패한다
- [x] AC5. 표시하지 않은 필드의 버킷 주소(사용자가 적은 글, Redis에 저장하는 명단)는 바뀌지 않는다
- [x] AC6. null, 빈 문자열, 목록 안의 null은 그대로다
- [x] AC7. 앨범 주소는 유효 시간의 절반 동안 같은 주소다. 유효 시간이 범위를 벗어나면 기동이 실패한다
- [x] AC8. 운영 compose는 환경 파일 값과 무관하게 `S3_MEDIA_PUBLIC_READ=false`이고, 아니면 배포 전 검사가 막는다
- [ ] AC9. 비공개 버킷에서 두 앱의 사진, 영상, 푸시 이미지와 관리자 화면이 보인다(운영 구축 때 사람이 확인)
- [ ] AC10. 비공개 버킷에서 프로필, 앨범 업로드가 된다(운영 구축 때 사람이 확인)

## 10. 미결정 사항 (Open Questions)

- [ ] 운영 유효 시간 48시간 확정
- [ ] 개발 서버 버킷도 비공개로 바꿀지와 시점. 운영 전에 바꾸면 AC9, AC10을 미리 확인할 수 있다
- [ ] 앱 캐시 키 변경(6절)을 앱 팀에 요청할지

## 11. 참고

- AWS 문서: Sharing objects with presigned URLs(만료 뒤 요청과 진행 중인 전송), Blocking public access to your Amazon S3 storage
- #1184, #1307
