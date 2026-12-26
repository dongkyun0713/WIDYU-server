package com.widyu.global.config;

import static com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture.BASE_URL;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.fcm.application.degraded.EmergencyRecipientSnapshot;
import com.widyu.global.infrastructure.s3.S3ReadUrlSigner;
import com.widyu.global.infrastructure.s3.S3ReadUrlSignerFixture;
import com.widyu.global.infrastructure.s3.StoredFileUrl;
import com.widyu.location.realtime.dto.LocationAckResponse;
import com.widyu.location.realtime.dto.LocationFreshness;
import com.widyu.location.realtime.dto.LocationSource;
import com.widyu.location.realtime.dto.LocationUpdateResponse;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class StoredFileUrlJacksonConfigTest {

    private static final String PROFILE = BASE_URL + "/profile/a.jpg";
    private static final String VIDEO = BASE_URL + "/albums/videos/7/a.mp4";

    private record Sample(@StoredFileUrl String profileImage, @StoredFileUrl List<String> mediaUrls, String content) {
    }

    @Test
    @DisplayName("공개 읽기를 끄면 표시한 필드와 목록의 프로필, 앨범 주소를 48시간 서명 주소로 쓴다")
    void 공개_읽기를_끄면_표시한_필드를_서명_주소로_쓴다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.privateMediaSigner());
        Sample sample = new Sample(PROFILE, List.of(VIDEO), "내용");

        // when
        JsonNode json = mapper.valueToTree(sample);

        // then
        assertThat(json.path("profileImage").asText())
                .startsWith(PROFILE + "?").contains("X-Amz-Expires=172800").contains("X-Amz-Signature=");
        assertThat(json.path("mediaUrls").get(0).asText())
                .startsWith(VIDEO + "?").contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("공개 읽기를 켠 기본값이면 표시한 필드를 저장한 주소 그대로 쓴다")
    void 공개_읽기를_켜면_저장한_주소를_그대로_쓴다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.signer());
        Sample sample = new Sample(PROFILE, List.of(VIDEO), "내용");

        // when
        JsonNode json = mapper.valueToTree(sample);

        // then
        assertThat(json).isEqualTo(new ObjectMapper().valueToTree(sample));
    }

    @Test
    @DisplayName("사용자가 글에 버킷 주소를 적으면 서명하지 않고 그대로 쓴다")
    void 사용자가_적은_버킷_주소는_서명하지_않는다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.privateMediaSigner());

        // when
        JsonNode json = mapper.valueToTree(new Sample(null, List.of(), PROFILE));

        // then
        assertThat(json.path("content").asText()).isEqualTo(PROFILE);
    }

    @Test
    @DisplayName("값이 없거나 처리 중인 영상 자리는 null과 빈 문자열 그대로 쓴다")
    void 빈_값은_그대로_쓴다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.privateMediaSigner());

        // when
        JsonNode json = mapper.valueToTree(new Sample(null, Arrays.asList("", null), null));

        // then
        assertThat(json.path("profileImage").isNull()).isTrue();
        assertThat(json.path("mediaUrls").get(0).asText()).isEmpty();
        assertThat(json.path("mediaUrls").get(1).isNull()).isTrue();
    }

    @Test
    @DisplayName("다른 응답에 펼쳐 넣은 위치 응답의 프로필 주소도 서명 주소로 쓴다")
    void 펼쳐_넣은_응답의_주소도_서명한다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.privateMediaSigner());
        LocationUpdateResponse location = LocationUpdateResponse.of(7L, "김위듀", PROFILE, 37.5, 127.0, null, null, null,
                LocationFreshness.of(1L, 1L, LocationSource.LATEST, 1L));

        // when
        JsonNode json = mapper.valueToTree(LocationAckResponse.legacy(location));

        // then
        assertThat(json.path("profileImage").asText()).startsWith(PROFILE + "?").contains("X-Amz-Signature=");
    }

    @Test
    @DisplayName("Redis에 저장하는 긴급 알림 명단은 같은 매퍼로 써도 원래 주소를 유지한다")
    void 저장하는_명단은_원래_주소를_유지한다() {
        // given
        ObjectMapper mapper = mapper(S3ReadUrlSignerFixture.privateMediaSigner());

        // when
        JsonNode json = mapper.valueToTree(new EmergencyRecipientSnapshot("김위듀", PROFILE, List.of()));

        // then
        assertThat(json.path("image").asText()).isEqualTo(PROFILE);
    }

    private static ObjectMapper mapper(S3ReadUrlSigner signer) {
        return new ObjectMapper().findAndRegisterModules()
                .registerModule(new StoredFileUrlJacksonConfig().storedFileUrlModule(signer));
    }
}
