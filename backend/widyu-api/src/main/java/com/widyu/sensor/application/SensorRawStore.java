package com.widyu.sensor.application;

import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 받은 센서 원문과 인덱스 행의 저장(LLD-0228 5.1). IMU와 심박 묶음이 함께 쓴다.
 *
 * <p>{@code sensor.raw-bundle.enabled}가 켜져 있으면 S3를 부르지 않고 원문을 인덱스 행과 한 트랜잭션으로 DB에 임시
 * 보관한다. 커밋이 끝나야 돌아오므로 그 뒤의 {@code STORED}는 재시작에도 남는 저장이다. {@link SensorRawBundler}가 S3로 옮긴다.
 * 꺼져 있으면 묶음마다 객체 하나를 올린다.
 *
 * <p>심박은 원문을 올린 뒤 샘플 저장과 판정을 하고 나서 인덱스 행을 넣으므로(ADR-0031 결정 4) 두 단계로 나눈다.
 * 저장 구간 시간은 두 단계의 합이고 그 사이의 판정 시간은 들어가지 않는다.
 */
@Component
public class SensorRawStore {

    /** 원문과 인덱스 행을 저장하는 데 걸린 시간. 태그 {@code mode}는 원문이 놓인 곳이다. */
    static final String STORE_METRIC = "sensor.raw.store";
    static final String MODE_OBJECT = "object";
    static final String MODE_STAGED = "staged";
    private static final String CONTENT_TYPE = "application/json";
    private static final Uploaded STAGED = new Uploaded("", 0L);

    private final S3Service s3Service;
    private final SensorBatchRepository sensorBatchRepository;
    private final SensorRawRepository sensorRawRepository;
    private final TransactionTemplate transaction;
    private final MeterRegistry meterRegistry;
    private final boolean bundleEnabled;

    public SensorRawStore(S3Service s3Service, SensorBatchRepository sensorBatchRepository,
                          SensorRawRepository sensorRawRepository, PlatformTransactionManager transactionManager,
                          MeterRegistry meterRegistry,
                          @Value("${sensor.raw-bundle.enabled:false}") boolean bundleEnabled) {
        this.s3Service = s3Service;
        this.sensorBatchRepository = sensorBatchRepository;
        this.sensorRawRepository = sensorRawRepository;
        this.transaction = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistry;
        this.bundleEnabled = bundleEnabled;
    }

    /** 인덱스 행에 적을 객체 키와 올리는 데 걸린 시간. 키가 비어 있으면 임시 보관할 묶음이다. */
    record Uploaded(String objectKey, long elapsedNanos) {}

    /** 원문을 받은 바이트 그대로 올린다. 실패하면 예외이고 인덱스 행을 만들지 않는다. 임시 보관이면 올리지 않는다. */
    Uploaded upload(Long memberId, String deviceId, String stream, String batchId, String payloadSha256,
                    byte[] payload) {
        if (bundleEnabled) {
            return STAGED;
        }
        long startedAt = System.nanoTime();
        String objectKey = "sensor/%d/%s/%s/%s-%s.json".formatted(memberId, deviceId, stream, batchId, payloadSha256);
        s3Service.uploadBytes(objectKey, payload, CONTENT_TYPE);
        return new Uploaded(objectKey, System.nanoTime() - startedAt);
    }

    /** 인덱스 행을 저장한다. 임시 보관이면 원문도 함께 커밋한다. 무결성 예외는 둘 다 롤백된 뒤 호출자가 중복인지 가린다. */
    void save(SensorBatch batch, byte[] payload, Uploaded uploaded) {
        long startedAt = System.nanoTime();
        String mode = MODE_OBJECT;
        if (uploaded.objectKey().isEmpty()) {
            mode = MODE_STAGED;
            transaction.executeWithoutResult(status -> {
                SensorBatch saved = sensorBatchRepository.save(batch);
                sensorRawRepository.stage(saved.getId(), payload);
            });
        } else {
            sensorBatchRepository.save(batch);
        }
        meterRegistry.timer(STORE_METRIC, "mode", mode)
                .record(Duration.ofNanos(uploaded.elapsedNanos() + System.nanoTime() - startedAt));
    }
}
