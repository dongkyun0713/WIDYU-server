package com.widyu.sensor.application;

import static com.widyu.sensor.application.SensorBatchFixture.ACC;
import static com.widyu.sensor.application.SensorBatchFixture.BATCH_ID;
import static com.widyu.sensor.application.SensorBatchFixture.GYRO;
import static com.widyu.sensor.application.SensorBatchFixture.SEQ;
import static com.widyu.sensor.application.SensorBatchFixture.batch;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.SensorIngestChannel;
import com.widyu.sensor.dto.response.SensorBatchResult;
import com.widyu.sensor.dto.response.SensorBatchResultResponse;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/** IMU 묶음의 기압 축(LLD-0212). 가속도 묶음 테스트와 같은 경로를 탄다. */
@ExtendWith(MockitoExtension.class)
@DisplayName("SensorBatchService 기압 축 단위 테스트")
class SensorBatchBaroTest {

    private static final Long MEMBER_ID = 1L;
    private static final Validator VALIDATOR =
            Validation.buildDefaultValidatorFactory().getValidator();

    /** 10Hz 세 표본. 가속도와 같은 시계 기준이다. */
    private static final String BARO = """
            {
                "fs_hz_requested": 10,
                "n": 3,
                "t0_elapsed_ns": "993847112340001",
                "dt_ns": [100000000, 100000000],
                "hpa": [1013.25, 1013.26, 1013.31]
              }""";

    @Mock private SensorBatchRepository sensorBatchRepository;
    @Mock private ClockMappingService clockMappingService;
    @Mock private com.widyu.heart.application.HeartRateBatchService heartRateBatchService;
    @Mock private com.widyu.decision.application.FallAssessmentService fallAssessmentService;
    @Mock private ActivityStateService activityStateService;
    @Mock private com.widyu.run.application.CollectionRunService collectionRunService;
    @Mock private MemberRepository memberRepository;
    @Mock private S3Service s3Service;
    @Mock private SensorDroppedRangeService sensorDroppedRangeService;
    @Mock private SensorBatchRejectionRecorder rejectionRecorder;

    @Test
    @DisplayName("기압이 실린 묶음을 받으면 저장하고 원문 바이트를 그대로 S3에 올린다")
    void 기압이_실린_묶음을_받으면_원문_그대로_저장한다() {
        // given
        givenMemberExists();
        byte[] payload = withBaro(batch(ACC, GYRO), BARO).getBytes(UTF_8);

        // when
        SensorBatchResultResponse response = service().ingest(MEMBER_ID, payload, SensorIngestChannel.WS);

        // then
        assertThat(response).isEqualTo(SensorBatchResultResponse.of(BATCH_ID, SEQ, SensorBatchResult.STORED));
        ArgumentCaptor<byte[]> uploaded = ArgumentCaptor.forClass(byte[].class);
        then(s3Service).should().uploadBytes(anyString(), uploaded.capture(), eq("application/json"));
        assertThat(uploaded.getValue()).isEqualTo(payload);
        assertThat(savedBatch().getConfigMismatch()).isFalse();
    }

    @Test
    @DisplayName("기압 표본율이 서버 설정과 다르면 저장하되 설정 불일치로 표시한다")
    void 기압_표본율이_설정과_다르면_설정_불일치로_표시한다() {
        // given
        givenMemberExists();
        String baro = BARO.replace("\"fs_hz_requested\": 10", "\"fs_hz_requested\": 5");

        // when
        SensorBatchResultResponse response = service().ingest(
                MEMBER_ID, withBaro(batch(ACC, "null"), baro).getBytes(UTF_8), SensorIngestChannel.REST);

        // then
        assertThat(response.result()).isEqualTo(SensorBatchResult.STORED);
        assertThat(savedBatch().getConfigMismatch()).isTrue();
    }

    @Test
    @DisplayName("기압 값 개수가 n과 다르면 표본 오류로 거절하고 아무것도 저장하지 않는다")
    void 기압_값_개수가_n과_다르면_표본_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("1013.25, ", "")),
                ErrorCode.SENSOR_SAMPLE_INVALID);
    }

    @Test
    @DisplayName("기압 간격이 0이면 표본 오류로 거절한다")
    void 기압_간격이_0이면_표본_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("[100000000, 100000000]", "[100000000, 0]")),
                ErrorCode.SENSOR_SAMPLE_INVALID);
    }

    @Test
    @DisplayName("기압 시작 시각을 숫자로 보내면 형식 오류로 거절한다")
    void 기압_시작_시각을_숫자로_보내면_형식_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"),
                        BARO.replace("\"993847112340001\"", "993847112340001")),
                ErrorCode.SENSOR_PAYLOAD_INVALID);
    }

    @Test
    @DisplayName("자이로 보강 묶음에 기압이 실리면 형식 오류로 거절한다")
    void 자이로_보강_묶음에_기압이_실리면_거절한다() {
        String backfill = batch("null", GYRO, "null", "true", "\"01j8y000000000000000000000\"", "null");

        assertRejected(withBaro(backfill, BARO), ErrorCode.SENSOR_BATCH_INVALID);
    }

    @Test
    @DisplayName("기압 표본이 가속도보다 늦게 끝나도 묶음 측정 범위는 가속도 기준으로 남는다")
    void 기압_표본이_가속도보다_늦게_끝나도_측정_범위는_가속도_기준이다() {
        // given: 가속도는 기준점 뒤 12~52ms, 기압은 12~212ms(100ms 간격 세 표본)
        givenMemberExists();

        // when
        service().ingest(MEMBER_ID, withBaro(batch(ACC, "null"), BARO).getBytes(UTF_8), SensorIngestChannel.REST);

        // then: 낙상 판정 창, 회차 귀속이 이 범위를 쓰므로 보조 센서가 넓히지 않는다
        SensorBatch saved = savedBatch();
        assertThat(saved.getMeasuredAtStartMs()).isEqualTo(1_760_000_000_012L);
        assertThat(saved.getMeasuredAtEndMs()).isEqualTo(1_760_000_000_052L);
    }

    @Test
    @DisplayName("기압 마지막 시각이 64비트를 넘으면 표본 오류로 거절한다")
    void 기압_마지막_시각이_넘치면_표본_오류로_거절한다() {
        String baro = """
                {"fs_hz_requested": 10, "n": 2, "t0_elapsed_ns": "9223372036854775807", "dt_ns": [1],
                 "hpa": [1013.25, 1013.26]}""";

        assertRejected(withBaro(batch(ACC, "null"), baro), ErrorCode.SENSOR_SAMPLE_INVALID);
    }

    @Test
    @DisplayName("기압 개수가 소수이면 잘라 받지 않고 형식 오류로 거절한다")
    void 기압_개수가_소수이면_형식_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("\"n\": 3", "\"n\": 3.9")),
                ErrorCode.SENSOR_PAYLOAD_INVALID);
    }

    @Test
    @DisplayName("기압 값을 숫자로 바뀌는 문자열로 보내도 숫자로 바꿔 받지 않고 형식 오류로 거절한다")
    void 기압_값을_숫자_문자열로_보내면_형식_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("1013.25", "\"1013.25\"")),
                ErrorCode.SENSOR_PAYLOAD_INVALID);
    }

    @Test
    @DisplayName("기압 값을 숫자가 아닌 문자열로 보내면 형식 오류로 거절한다")
    void 기압_값을_숫자가_아닌_문자열로_보내면_형식_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("1013.25", "\"unknown\"")),
                ErrorCode.SENSOR_PAYLOAD_INVALID);
    }

    @Test
    @DisplayName("기압 값에 null이 있으면 형식 오류가 아니라 표본 오류로 거절한다")
    void 기압_값에_null이_있으면_표본_오류로_거절한다() {
        assertRejected(withBaro(batch(ACC, "null"), BARO.replace("1013.25", "null")),
                ErrorCode.SENSOR_SAMPLE_INVALID);
    }

    /** 원문 표기를 그대로 검증하려고 문자열에 끼운다. */
    private String withBaro(String batchJson, String baro) {
        return batchJson.replace("\"trigger\":", "\"baro\": " + baro + ",\n  \"trigger\":");
    }

    private void assertRejected(String json, ErrorCode expected) {
        givenMemberExists();
        assertThatThrownBy(() -> service().ingest(MEMBER_ID, json.getBytes(UTF_8), SensorIngestChannel.REST))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", expected);
        then(s3Service).should(never()).uploadBytes(anyString(), any(), anyString());
        then(sensorBatchRepository).should(never()).save(any());
    }

    private void givenMemberExists() {
        given(memberRepository.findById(MEMBER_ID))
                .willReturn(Optional.of(Member.createMember(MemberType.SENIOR, "시니어", "01012345678")));
    }

    private SensorBatch savedBatch() {
        ArgumentCaptor<SensorBatch> saved = ArgumentCaptor.forClass(SensorBatch.class);
        then(sensorBatchRepository).should().save(saved.capture());
        return saved.getValue();
    }

    private SensorBatchService service() {
        return new SensorBatchService(
                sensorBatchRepository,
                clockMappingService,
                heartRateBatchService,
                fallAssessmentService,
                activityStateService,
                collectionRunService,
                memberRepository,
                new SensorRawStore(s3Service, sensorBatchRepository, org.mockito.Mockito.mock(SensorRawRepository.class),
                        org.mockito.Mockito.mock(PlatformTransactionManager.class), new SimpleMeterRegistry(), false),
                VALIDATOR,
                SensorConfigFixture.properties(),
                new ObjectMapper(),
                sensorDroppedRangeService,
                rejectionRecorder,
                new SimpleMeterRegistry(),
                new com.widyu.heart.application.Stage0SampleBuffer(
                        new com.widyu.global.properties.Stage0Properties(null, null, null), new SimpleMeterRegistry()));
    }
}
