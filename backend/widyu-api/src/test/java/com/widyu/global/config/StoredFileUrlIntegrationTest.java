package com.widyu.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.auth.application.SmsService;
import com.widyu.fcm.application.FcmTransport;
import com.widyu.fcm.dto.FcmMessageDto;
import com.widyu.goal.home.dto.response.FamilyMemberResponse;
import com.widyu.global.response.ApiResponseTemplate;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.messaging.converter.CompositeMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import software.amazon.awssdk.services.s3.S3Client;

/** 실제 컨텍스트의 HTTP 변환기, STOMP 변환기, FCM 전송기가 쓰는 매퍼에 서명 모듈이 들어가는지 본다(LLD-0232). */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "S3_MEDIA_PUBLIC_READ=false",
        "S3_BUCKET_NAME=test-bucket",
        "S3_BASE_URL=" + StoredFileUrlIntegrationTest.BASE_URL,
        "AWS_REGION=ap-northeast-2",
        "AWS_ACCESS_KEY=test-access-key",
        "AWS_SECRET_KEY=test-secret-key",
        "firebase.config-path=/dev/null",
        "coolsms.api-key=test",
        "coolsms.api-secret=test",
        "coolsms.api-url=https://api.coolsms.co.kr",
        "coolsms.from-phone-number=01000000000",
        "coolsms.verification-code-length=6",
        "coolsms.verification-code-ttl=300",
        "coolsms.message-template=인증번호: {code}"
})
class StoredFileUrlIntegrationTest {

    static final String BASE_URL = "https://test-bucket.s3.ap-northeast-2.amazonaws.com";
    private static final String PROFILE = BASE_URL + "/profile/a.jpg";
    private static final FamilyMemberResponse RESPONSE = new FamilyMemberResponse(1L, "김위듀", PROFILE);

    @MockBean private FcmTransport fcmTransport;
    @MockBean private com.widyu.auth.repository.TemporaryMemberRepository temporaryMemberRepository;
    @MockBean private com.widyu.auth.repository.RefreshTokenRepository refreshTokenRepository;
    @MockBean private com.widyu.auth.infrastructure.AuthLimitStore authLimitStore;
    @MockBean private com.widyu.auth.infrastructure.ClientIpResolver clientIpResolver;
    @MockBean private S3Client s3Client;
    @MockBean private SmsService smsService;
    @MockBean private net.bramp.ffmpeg.FFmpeg ffmpeg;
    @MockBean private net.bramp.ffmpeg.FFprobe ffprobe;

    @Autowired private RequestMappingHandlerAdapter handlerAdapter;
    @Autowired @Qualifier("brokerMessageConverter") private CompositeMessageConverter messageConverter;
    @Autowired private ObjectMapper objectMapper;

    @Test
    @DisplayName("HTTP 응답을 쓰면 프로필 주소가 48시간 서명 주소로 나간다")
    @SuppressWarnings("unchecked")
    void HTTP_응답의_주소를_서명한다() throws Exception {
        // given
        HttpMessageConverter<Object> converter = handlerAdapter.getMessageConverters().stream()
                .filter(candidate -> candidate.canWrite(ApiResponseTemplate.class, MediaType.APPLICATION_JSON))
                .map(candidate -> (HttpMessageConverter<Object>) candidate)
                .findFirst().orElseThrow();
        MockHttpOutputMessage output = new MockHttpOutputMessage();

        // when
        converter.write(Map.of("data", RESPONSE), MediaType.APPLICATION_JSON, output);

        // then
        assertSigned(objectMapper.readTree(output.getBodyAsString(StandardCharsets.UTF_8)).at("/data/profileImage"));
    }

    @Test
    @DisplayName("STOMP 메시지를 만들면 프로필 주소가 48시간 서명 주소로 나간다")
    void STOMP_메시지의_주소를_서명한다() throws Exception {
        // given / when
        byte[] payload = (byte[]) messageConverter.toMessage(RESPONSE, null).getPayload();

        // then
        assertSigned(objectMapper.readTree(payload).path("profileImage"));
    }

    @Test
    @DisplayName("FCM 본문을 만들면 이미지 주소가 48시간 서명 주소로 나간다")
    void FCM_본문의_이미지_주소를_서명한다() {
        // given: FcmHttpTransport는 이 매퍼로 FcmMessageDto를 쓴다
        FcmMessageDto.Notification notification =
                FcmMessageDto.Notification.builder().title("제목").body("본문").image(PROFILE).build();

        // when
        JsonNode body = objectMapper.valueToTree(notification);

        // then
        assertSigned(body.path("image"));
    }

    private static void assertSigned(JsonNode url) {
        assertThat(url.asText()).startsWith(PROFILE + "?")
                .contains("X-Amz-Expires=172800").contains("X-Amz-Signature=");
    }
}
