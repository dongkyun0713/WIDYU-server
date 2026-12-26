package com.widyu.global.infrastructure.s3;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;

import com.widyu.global.infrastructure.s3.S3DirectUploadService.DownloadedObject;
import com.widyu.global.infrastructure.s3.S3DirectUploadService.StoredHeaders;
import com.widyu.global.properties.S3Properties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

@DisplayName("S3DirectUploadServiceImpl 본문 교체 단위 테스트")
class S3DirectUploadServiceImplTest {

    private static final S3Properties PROPERTIES = new S3Properties(
            null, null, new S3Properties.S3("bucket", "https://cdn", null, true, null));
    private static final String KEY = "albums/photos/1/a.heic";
    private static final StoredHeaders HEADERS =
            new StoredHeaders("image/heic", "max-age=31536000", null, null, null, Map.of("k", "v"));

    @Test
    @DisplayName("객체를 읽으면 본문, ETag, 같은 응답의 헤더를 함께 돌려준다")
    void 객체를_읽으면_본문과_ETag와_헤더를_함께_돌려준다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        GetObjectResponse response = GetObjectResponse.builder().eTag("\"etag-a\"").contentType("image/heic")
                .cacheControl("max-age=31536000").metadata(Map.of("k", "v")).build();
        given(s3Client.getObjectAsBytes(any(GetObjectRequest.class)))
                .willReturn(ResponseBytes.fromByteArray(response, new byte[] {1, 2, 3}));

        // when
        DownloadedObject object = service.getObject(KEY);

        // then
        assertThat(object.bytes()).containsExactly(1, 2, 3);
        assertThat(object.eTag()).isEqualTo("\"etag-a\"");
        assertThat(object.headers()).isEqualTo(HEADERS);
    }

    @Test
    @DisplayName("덮어쓰면 읽은 본문의 ETag를 If-Match로 보내고 읽은 헤더를 그대로 싣는다")
    void 덮어쓰면_If_Match와_읽은_헤더를_싣는다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        DownloadedObject source = new DownloadedObject(new byte[] {9}, "\"etag-a\"", HEADERS);

        // when
        boolean written = service.overwriteIfUnchanged(KEY, source, new byte[] {1, 2, 3});

        // then
        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        then(s3Client).should().putObject(request.capture(), any(RequestBody.class));
        assertThat(written).isTrue();
        assertThat(request.getValue().contentType()).isEqualTo("image/heic");
        assertThat(request.getValue().cacheControl()).isEqualTo("max-age=31536000");
        assertThat(request.getValue().metadata()).containsEntry("k", "v");
        assertThat(request.getValue().overrideConfiguration().orElseThrow().headers())
                .containsEntry("If-Match", List.of("\"etag-a\""));
    }

    @Test
    @DisplayName("그 사이 바뀌어 412, 지워져 404로 거절되면 false를 돌려준다")
    void 바뀌었거나_지워졌으면_false를_돌려준다() {
        // given
        S3Client s3Client = Mockito.mock(S3Client.class);
        S3DirectUploadServiceImpl service = new S3DirectUploadServiceImpl(s3Client, null, PROPERTIES);
        DownloadedObject source = new DownloadedObject(new byte[] {9}, "\"etag-a\"", HEADERS);
        willThrow(S3Exception.builder().statusCode(412).build(), S3Exception.builder().statusCode(404).build())
                .given(s3Client).putObject(any(PutObjectRequest.class), any(RequestBody.class));

        // when
        boolean changed = service.overwriteIfUnchanged(KEY, source, new byte[] {1, 2, 3});
        boolean deleted = service.overwriteIfUnchanged(KEY, source, new byte[] {1, 2, 3});

        // then
        assertThat(changed).isFalse();
        assertThat(deleted).isFalse();
    }
}
