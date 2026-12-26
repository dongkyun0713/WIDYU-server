package com.widyu.global.infrastructure.s3;

import static com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture.BASE_URL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import com.widyu.global.properties.S3Properties;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class S3ReadUrlSignerTest {

    @Test
    @DisplayName("공개 읽기가 아닌 경로의 저장 주소를 주면 같은 객체의 서명 주소를 반환한다")
    void 복약_인증_사진_주소를_서명_주소로_바꾼다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String storedUrl = BASE_URL + "/medication-proof/7/20261129_101500_ab12cd34.jpg";

        // when
        String readableUrl = signer.readableUrl(storedUrl);

        // then
        assertThat(readableUrl)
                .startsWith(storedUrl + "?")
                .contains("X-Amz-Algorithm=AWS4-HMAC-SHA256")
                .contains("X-Amz-Expires=600")
                .contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("서명 주소의 유효 시간은 설정값을 따른다")
    void 서명_주소_유효_시간은_설정값이다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer(Duration.ofMinutes(3));

        // when
        String readableUrl = signer.readableUrl(BASE_URL + "/medication-proof/7/a.png");

        // then
        assertThat(readableUrl).contains("X-Amz-Expires=180");
    }

    @Test
    @DisplayName("프로필과 앨범 경로의 저장 주소를 주면 서명하지 않고 그대로 반환한다")
    void 공개_경로는_그대로_둔다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String profileUrl = BASE_URL + "/profile/20261129_101500_ab12cd34.jpg";
        String albumUrl = BASE_URL + "/albums/photos/7/20261129_101500_ab12cd34.jpg";

        // when
        String readableProfileUrl = signer.readableUrl(profileUrl);
        String readableAlbumUrl = signer.readableUrl(albumUrl);

        // then
        assertThat(readableProfileUrl).isEqualTo(profileUrl);
        assertThat(readableAlbumUrl).isEqualTo(albumUrl);
    }

    @Test
    @DisplayName("공개 읽기를 끄면 프로필과 앨범은 미디어 유효 시간으로, 복약 인증 사진은 짧은 유효 시간으로 서명한다")
    void 공개_읽기를_끄면_프로필과_앨범도_서명한다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.privateMediaSigner();

        // when
        String profile = signer.readableUrl(BASE_URL + "/profile/a.jpg");
        String album = signer.readableUrl(BASE_URL + "/albums/videos/7/a.mp4");
        String proof = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");

        // then
        assertThat(profile).contains("X-Amz-Expires=172800").contains("X-Amz-Signature=");
        assertThat(album).contains("X-Amz-Expires=172800").contains("X-Amz-Signature=");
        assertThat(proof).contains("X-Amz-Expires=600");
    }

    @Test
    @DisplayName("공개 읽기를 끄면 앨범 주소를 24시간 동안 재사용하고 그 뒤 새로 서명한다")
    void 앨범_주소는_미디어_유효_시간의_절반_동안_재사용한다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        Duration ttl = Duration.ofHours(48);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService,
                S3ReadUrlSignerFixture.properties(Duration.ofMinutes(10), false, ttl), clock);
        given(clock.millis()).willReturn(0L, Duration.ofHours(24).toMillis() - 1, Duration.ofHours(24).toMillis());
        given(uploadService.presignGet("albums/photos/7/a.jpg", ttl)).willReturn("signed-1", "signed-2");
        String storedUrl = BASE_URL + "/albums/photos/7/a.jpg";

        // when
        String first = signer.readableUrl(storedUrl);
        String beforeReuseEnd = signer.readableUrl(storedUrl);
        String afterReuseEnd = signer.readableUrl(storedUrl);

        // then
        assertThat(first).isEqualTo("signed-1");
        assertThat(beforeReuseEnd).isEqualTo("signed-1");
        assertThat(afterReuseEnd).isEqualTo("signed-2");
    }

    @Test
    @DisplayName("미디어 유효 시간이 없거나 7일을 넘으면 서명기를 만들 때 예외가 발생한다")
    void 미디어_유효_시간이_범위를_벗어나면_예외가_발생한다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        S3Properties missing = S3ReadUrlSignerFixture.properties(Duration.ofMinutes(10), false, null);
        S3Properties tooLong = S3ReadUrlSignerFixture.properties(Duration.ofMinutes(10), false, Duration.ofDays(8));

        // when / then
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, missing, Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("media-read-url-ttl");
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, tooLong, Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("media-read-url-ttl");
    }

    @Test
    @DisplayName("이름만 공개 경로와 비슷한 경로를 주면 서명 주소를 반환한다")
    void 공개_경로와_접두어만_비슷한_경로는_서명한다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String storedUrl = BASE_URL + "/profile-backup/a.jpg";

        // when
        String readableUrl = signer.readableUrl(storedUrl);

        // then
        assertThat(readableUrl).contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("재사용 시간(유효 시간의 절반) 안에 같은 키를 다시 주면 처음 서명한 주소를 반환한다")
    void 재사용_시간_안에는_같은_서명_주소를_반환한다() {
        // given: 유효 10분이면 재사용 5분이다
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService, properties(Duration.ofMinutes(10)), clock);
        given(clock.millis()).willReturn(0L, Duration.ofMinutes(5).toMillis() - 1);
        given(uploadService.presignGet("medication-proof/7/a.jpg", Duration.ofMinutes(10)))
                .willReturn("signed-1", "signed-2");

        // when
        String first = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");
        String second = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");

        // then
        assertThat(first).isEqualTo("signed-1");
        assertThat(second).isEqualTo("signed-1");
    }

    @Test
    @DisplayName("재사용 시간이 지나면 새로 서명한 주소를 반환한다")
    void 재사용_시간이_지나면_새_서명_주소를_반환한다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService, properties(Duration.ofMinutes(10)), clock);
        given(clock.millis()).willReturn(0L, Duration.ofMinutes(5).toMillis());
        given(uploadService.presignGet("medication-proof/7/a.jpg", Duration.ofMinutes(10)))
                .willReturn("signed-1", "signed-2");

        // when
        String first = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");
        String second = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");

        // then
        assertThat(first).isEqualTo("signed-1");
        assertThat(second).isEqualTo("signed-2");
    }

    @Test
    @DisplayName("초 중간에 서명했으면 재사용 기한은 초 단위로 내린 서명 시각부터 센다")
    void 재사용_기한은_초_단위_서명_시각부터_센다() {
        // given: 유효 2초면 재사용 1초다. 0.9초에 서명한 주소의 서명 시각은 0초, 만료는 2초다
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService, properties(Duration.ofSeconds(2)), clock);
        given(clock.millis()).willReturn(900L, 1_800L);
        given(uploadService.presignGet("medication-proof/7/a.jpg", Duration.ofSeconds(2)))
                .willReturn("signed-1", "signed-2");

        // when
        String first = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");
        String second = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");

        // then: 1.8초에 0.2초 남은 주소를 돌려주지 않는다
        assertThat(first).isEqualTo("signed-1");
        assertThat(second).isEqualTo("signed-2");
    }

    @Test
    @DisplayName("키가 다르면 재사용 시간 안이어도 각자 서명한 주소를 반환한다")
    void 다른_키는_다른_서명_주소를_반환한다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService, properties(Duration.ofMinutes(10)), clock);
        given(clock.millis()).willReturn(0L);
        given(uploadService.presignGet("medication-proof/7/a.jpg", Duration.ofMinutes(10))).willReturn("signed-a");
        given(uploadService.presignGet("medication-proof/7/b.jpg", Duration.ofMinutes(10))).willReturn("signed-b");

        // when
        String a = signer.readableUrl(BASE_URL + "/medication-proof/7/a.jpg");
        String b = signer.readableUrl(BASE_URL + "/medication-proof/7/b.jpg");

        // then
        assertThat(a).isEqualTo("signed-a");
        assertThat(b).isEqualTo("signed-b");
    }

    @Test
    @DisplayName("공개 경로와 외부 주소는 서명하지 않고 기억해 두지도 않는다")
    void 공개_경로와_외부_주소는_캐시와_무관하게_그대로_둔다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(
                uploadService, properties(Duration.ofMinutes(10)), mock(Clock.class));
        String profileUrl = BASE_URL + "/profile/a.jpg";
        String externalUrl = "https://images.pexels.com/photos/1/pexels-photo-1.jpeg";

        // when
        String readableProfileUrl = signer.readableUrl(profileUrl);
        String readableExternalUrl = signer.readableUrl(externalUrl);

        // then
        assertThat(readableProfileUrl).isEqualTo(profileUrl);
        assertThat(readableExternalUrl).isEqualTo(externalUrl);
        assertThat(signer.cachedUrlCount()).isZero();
    }

    @Test
    @DisplayName("기억한 주소가 상한을 넘으면 재사용 시간이 지난 항목을 지운다")
    void 상한을_넘으면_만료된_항목을_지운다() {
        // given: 상한만큼 0초에 서명해 두고, 재사용 시간이 지난 뒤 새 키 하나를 더 서명한다
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);
        Clock clock = mock(Clock.class);
        S3ReadUrlSigner signer = new S3ReadUrlSigner(uploadService, properties(Duration.ofMinutes(10)), clock);
        given(uploadService.presignGet(anyString(), any())).willReturn("signed");
        given(clock.millis()).willReturn(0L);
        for (int i = 0; i < S3ReadUrlSigner.MAX_CACHED_URLS; i++) {
            signer.readableUrl(BASE_URL + "/medication-proof/7/" + i + ".jpg");
        }
        given(clock.millis()).willReturn(Duration.ofMinutes(5).toMillis());

        // when
        signer.readableUrl(BASE_URL + "/medication-proof/7/new.jpg");

        // then
        assertThat(signer.cachedUrlCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("유효 시간이 2초 미만이거나 7일을 넘거나 초 단위가 아니면 서명기를 만들 때 예외가 발생한다")
    void 유효_시간이_범위를_벗어나면_예외가_발생한다() {
        // given
        S3DirectUploadService uploadService = mock(S3DirectUploadService.class);

        // when / then
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, properties(Duration.ofSeconds(1)), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, properties(Duration.ofDays(8)), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, properties(null), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new S3ReadUrlSigner(uploadService, properties(Duration.ofMillis(2_500)), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new S3ReadUrlSigner(
                uploadService, properties(Duration.ofSeconds(2).plusNanos(1)), Clock.systemUTC()))
                .isInstanceOf(IllegalStateException.class);
    }

    private static S3Properties properties(Duration ttl) {
        return S3ReadUrlSignerFixture.properties(ttl);
    }

    @Test
    @DisplayName("값이 없거나 이 버킷 밖의 주소를 주면 그대로 반환한다")
    void 빈_값과_외부_주소는_그대로_둔다() {
        // given
        S3ReadUrlSigner signer = S3ReadUrlSignerFixture.signer();
        String externalUrl = "https://images.pexels.com/photos/1/pexels-photo-1.jpeg";
        String lookalikeHostUrl = BASE_URL + ".evil.example/medication-proof/7/a.jpg";

        // when
        String fromNull = signer.readableUrl(null);
        String fromExternal = signer.readableUrl(externalUrl);
        String fromLookalikeHost = signer.readableUrl(lookalikeHostUrl);

        // then
        assertThat(fromNull).isNull();
        assertThat(fromExternal).isEqualTo(externalUrl);
        assertThat(fromLookalikeHost).isEqualTo(lookalikeHostUrl);
    }
}
