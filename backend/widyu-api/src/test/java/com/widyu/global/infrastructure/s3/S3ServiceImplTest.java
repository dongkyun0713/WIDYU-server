package com.widyu.global.infrastructure.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

import com.widyu.global.error.BusinessException;
import com.widyu.global.properties.S3Properties;
import com.widyu.global.util.PhotoFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.mock.web.MockMultipartFile;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Error;

@DisplayName("S3ServiceImpl 업로드와 묶음 삭제 단위 테스트")
class S3ServiceImplTest {

    private static final S3Properties PROPERTIES = new S3Properties(
            null, null, new S3Properties.S3("bucket", "https://cdn", null, true, null));
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    @Test
    @DisplayName("사진을 올리면 촬영 위치를 지운 바이트로 저장한다")
    void 사진을_올리면_촬영_위치를_지운_바이트로_저장한다() throws IOException {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES, meterRegistry);
        byte[] withGps = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null);
        MockMultipartFile image = new MockMultipartFile("image", "proof.jpg", "image/jpeg", withGps);

        // when
        String url = s3Service.uploadFile(image, "medication-proof/1/a.jpg", "image/jpeg");

        // then
        byte[] stored = storedBody(s3Client);
        assertThat(url).isEqualTo("https://cdn/medication-proof/1/a.jpg");
        assertThat(stored).hasSameSizeAs(withGps);
        assertThat(PhotoFixture.ifd0(stored, PhotoFixture.jpegTiffStart())).doesNotContainKey(0x8825);
    }

    @Test
    @DisplayName("사진이 아닌 파일은 받은 바이트 그대로 저장한다")
    void 사진이_아닌_파일은_그대로_저장한다() throws IOException {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES, meterRegistry);
        byte[] bytes = PhotoFixture.jpeg(PhotoFixture.tiff(true, ByteOrder.BIG_ENDIAN), null);
        MockMultipartFile video = new MockMultipartFile("file", "a.mp4", "video/mp4", bytes);

        // when
        s3Service.uploadFile(video, "albums/videos/1/a.mp4");

        // then
        assertThat(storedBody(s3Client)).isEqualTo(bytes);
    }

    @Test
    @DisplayName("여러 키를 지우면 DeleteObjects 한 번을 조용한 모드로 보내고 지우지 못한 키만 돌려준다")
    void 여러_키를_지우면_DeleteObjects_한_번을_보내고_지우지_못한_키만_돌려준다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES, meterRegistry);
        given(s3Client.deleteObjects(any(DeleteObjectsRequest.class))).willReturn(DeleteObjectsResponse.builder()
                .errors(S3Error.builder().key("sensor/b").code("AccessDenied").build())
                .build());

        // when
        List<String> failed = s3Service.deleteFilesByKeys(List.of("sensor/a", "sensor/b"));

        // then
        ArgumentCaptor<DeleteObjectsRequest> request = ArgumentCaptor.forClass(DeleteObjectsRequest.class);
        then(s3Client).should().deleteObjects(request.capture());
        assertThat(failed).containsExactly("sensor/b");
        assertThat(request.getValue().bucket()).isEqualTo("bucket");
        assertThat(request.getValue().delete().quiet()).isTrue();
        assertThat(request.getValue().delete().objects()).extracting(ObjectIdentifier::key)
                .containsExactly("sensor/a", "sensor/b");
    }

    @Test
    @DisplayName("지울 키가 없으면 S3를 부르지 않는다")
    void 지울_키가_없으면_S3를_부르지_않는다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES, meterRegistry);

        // when
        List<String> failed = s3Service.deleteFilesByKeys(List.of());

        // then
        assertThat(failed).isEmpty();
        then(s3Client).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("바이트를 올리고 읽으면 호출 종류와 성공 여부로 나눠 센다")
    void 바이트를_올리고_읽으면_호출_종류와_성공_여부로_나눠_센다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3ServiceImpl s3Service = new S3ServiceImpl(s3Client, PROPERTIES, meterRegistry);
        given(s3Client.getObjectAsBytes(any(GetObjectRequest.class))).willThrow(SdkClientException.create("timeout"));

        // when
        s3Service.uploadBytes("sensor/a", new byte[] {1}, "application/json");
        assertThatThrownBy(() -> s3Service.downloadBytes("sensor/a")).isInstanceOf(BusinessException.class);

        // then
        assertThat(meterRegistry.timer(S3ServiceImpl.REQUEST_METRIC, "op", "put", "result", "ok").count()).isEqualTo(1);
        assertThat(meterRegistry.timer(S3ServiceImpl.REQUEST_METRIC, "op", "get", "result", "error").count())
                .isEqualTo(1);
    }

    private byte[] storedBody(S3Client s3Client) throws IOException {
        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        then(s3Client).should().putObject(any(PutObjectRequest.class), body.capture());
        try (InputStream in = body.getValue().contentStreamProvider().newStream()) {
            return in.readAllBytes();
        }
    }
}
