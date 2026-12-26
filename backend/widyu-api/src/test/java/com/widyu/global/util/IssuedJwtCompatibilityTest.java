package com.widyu.global.util;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.auth.dto.AccessTokenDto;
import com.widyu.auth.dto.SocialTemporaryTokenDto;
import com.widyu.global.properties.JwtProperties;
import com.widyu.member.MemberRole;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * jjwt를 올려도 이미 발급된 토큰이 살아 있는지 확인한다(LLD-0239). 헤더, 본문, 서명은 jjwt 0.11.5를 쓰던 서버 코드가 2026-12-27에
 * 만든 값이다(만료 2126년). 서명 알고리즘은 비밀값 길이로 정해지므로 길이별로 본다. 비밀값은 테스트 전용이다.
 */
@DisplayName("이전 라이브러리로 발급한 토큰 호환 테스트")
class IssuedJwtCompatibilityTest {

    private static final String ACCESS_SECRET = "test-access-token-secret-key-for-testing";
    private static final String REFRESH_SECRET = "test-refresh-token-secret-key-for-testing";
    private static final String TEMPORARY_SECRET = "test-temporary-token-secret-key-for-testing";
    private static final long ACCESS_SECONDS = 3_600L;
    private static final long REFRESH_SECONDS = 1_209_600L;
    private static final long TEMPORARY_MILLIS = 1_800_000L;

    @ParameterizedTest(name = "비밀값 {0}바이트({1})")
    @CsvSource({
            "40, HS256, 1798311696319, PX8xEe5z9rCwtqq8T9UHAzamaJQ7BPZEg4jN8eggZdc",
            "48, HS384, 1798311696413, fEDpYJXbA0Ndt0hn18tW2ui7uWb7Ny_YeDX5S7ZWu0JUS21whTMm-c8izECJeoxg",
            "64, HS512, 1798311696417, _A2nmoeXFGKHd3mgD-x_nwtnQ1EG5aX6kw2Wbo0qUnjtn3utltjYOPVAlw79mRF0tQE0M0tQsDajSDJkTkUC4g"
    })
    @DisplayName("이전에 발급한 액세스 토큰을 검증하고, 새 토큰도 같은 알고리즘으로 서명한다")
    void 이전에_발급한_액세스_토큰을_검증하고_같은_알고리즘으로_서명한다(
            int secretBytes, String algorithm, long regDate, String signature) throws Exception {
        // given
        String secret = "a".repeat(secretBytes);
        if (secretBytes == ACCESS_SECRET.length()) {
            secret = ACCESS_SECRET;
        }
        JwtUtil jwtUtil = jwtUtil(secret);
        String issued = token("access", algorithm, regDate,
                "{\"sub\":\"7\",\"iat\":1798311696,\"exp\":4951911696,\"role\":\"USER\",\"loginType\":\"LOCAL\"}", signature);

        // when
        AccessTokenDto parsed = jwtUtil.parseAccessToken(issued);
        String fresh = jwtUtil.generateAccessToken(7L, MemberRole.USER, "LOCAL");

        // then
        assertThat(parsed).isEqualTo(new AccessTokenDto(7L, MemberRole.USER, "LOCAL", issued));
        assertThat(decode(fresh, 0).get("alg").asText()).isEqualTo(algorithm);
    }

    @Test
    @DisplayName("이전에 발급한 리프레시, 임시, 소셜 임시 토큰을 검증한다")
    void 이전에_발급한_리프레시와_임시_토큰을_검증한다() {
        // given
        JwtUtil jwtUtil = jwtUtil(ACCESS_SECRET);
        String refresh = token("refresh", "HS256", 1798311696411L,
                "{\"sub\":\"7\",\"iat\":1798311696,\"exp\":4951911696}",
                "70Dt_IjCAAJ4Q6TdfjRT8RLvSKlR8lGfZW6HzZrd3Xs");
        String temporary = token("temporary", "HS256", 1798311696412L,
                "{\"sub\":\"temp-member\",\"iat\":1798311696,\"exp\":4951911696,\"role\":\"TEMPORARY\"}",
                "Z2Wu4Ou9iYf3iPAXklKlVABKFPM4PZRo05aHfAtUkQ4");
        String social = token("temporary", "HS256", 1798311696413L,
                "{\"sub\":\"7\",\"iat\":1798311696,\"exp\":4951911696,\"role\":\"USER\",\"email\":\"a@b.c\","
                        + "\"oauthId\":\"oauth-id\",\"provider\":\"KAKAO\"}",
                "3kndLgsi9thfUtGSuMVNVjQrNJDzyPeB8qtoPkJu39s");

        // when & then
        assertThat(jwtUtil.parseRefreshToken(refresh).memberId()).isEqualTo(7L);
        assertThat(jwtUtil.parseTemporaryToken(temporary).temporaryMemberId()).isEqualTo("temp-member");
        assertThat(jwtUtil.parseSocialTemporaryToken(social))
                .isEqualTo(new SocialTemporaryTokenDto(7L, "KAKAO", "oauth-id", "a@b.c"));
    }

    @Test
    @DisplayName("만료 설정을 액세스와 리프레시는 초, 임시 토큰은 밀리초로 읽는다")
    void 만료_설정을_액세스와_리프레시는_초_임시_토큰은_밀리초로_읽는다() throws Exception {
        // given
        JwtUtil jwtUtil = jwtUtil(ACCESS_SECRET);

        // when & then
        assertThat(lifetimeSeconds(jwtUtil.generateAccessToken(7L, MemberRole.USER, "LOCAL"))).isEqualTo(ACCESS_SECONDS);
        assertThat(lifetimeSeconds(jwtUtil.generateRefreshTokenDto(7L).tokenValue())).isEqualTo(REFRESH_SECONDS);
        assertThat(lifetimeSeconds(jwtUtil.generateTemporaryToken("temp-member"))).isEqualTo(TEMPORARY_MILLIS / 1_000);
    }

    private static JwtUtil jwtUtil(String accessSecret) {
        return new JwtUtil(new JwtProperties(accessSecret, ACCESS_SECONDS, REFRESH_SECRET, REFRESH_SECONDS,
                TEMPORARY_SECRET, TEMPORARY_MILLIS));
    }

    private static String token(String type, String algorithm, long regDate, String payload, String signature) {
        String header = "{\"type\":\"%s\",\"alg\":\"%s\",\"typ\":\"JWT\",\"regDate\":%d}".formatted(type, algorithm, regDate);
        return encode(header) + "." + encode(payload) + "." + signature;
    }

    private static String encode(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static JsonNode decode(String token, int part) throws Exception {
        return new ObjectMapper().readTree(Base64.getUrlDecoder().decode(token.split("\\.")[part]));
    }

    private static long lifetimeSeconds(String token) throws Exception {
        JsonNode payload = decode(token, 1);
        return payload.get("exp").asLong() - payload.get("iat").asLong();
    }
}
