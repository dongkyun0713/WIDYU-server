package com.widyu.sensor.application;

import com.widyu.global.error.BusinessException;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionTaskService;
import com.widyu.sensor.repository.SensorRawRepository;
import com.widyu.sensor.repository.SensorRawRepository.AssignedRaw;
import com.widyu.sensor.repository.SensorRawRepository.PendingObject;
import com.widyu.sensor.repository.SensorRawRepository.UnassignedRaw;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 임시 보관한 원문을 5분마다 회원, 스트림, 회차별로 이어 붙이고 gzip으로 압축해 S3 객체 하나로 올린다(LLD-0228 5.2).
 *
 * <p>객체마다 「배정 커밋 → PUT → 마무리 커밋」 순서다. 배정을 먼저 커밋해 객체의 구성과 키를 고정한다. PUT 뒤에 죽어도 다음
 * 주기가 같은 키에 같은 원문을 다시 올리고, 올리다 만 객체도 {@code sensor_object}에 적혀 있어 삭제에서 빠지지 않는다.
 * 원문은 마무리 커밋 전까지 임시 보관에 남는다.
 *
 * <p>전용 스레드 하나를 쓴다. 공유 {@code @Scheduled} 스레드는 CPU 수뿐이고 위급 알림 발송이 1초마다 같은 곳에서 돌아, 객체를
 * 올리는 동안 발송이 밀린다. 임시 보관을 꺼도 돌아 남은 원문을 비운다.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "widyu.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SensorRawBundler {

    static final String BYTES_METRIC = "sensor.raw.bundle.bytes";
    static final String STAGED_ROWS_METRIC = "sensor.raw.staged.rows";
    static final String OLDEST_AGE_METRIC = "sensor.raw.staged.oldest.age";
    static final String IDLE_METRIC = "sensor.raw.bundle.idle";
    /** 객체 하나에 넣는 묶음 수와 바이트(압축 전) 상한. 밀린 자료가 많아도 메모리와 PUT 제한 시간(5초) 안에 끝나게 한다. */
    static final int MAX_BATCHES = 1_000;
    static final int MAX_BYTES = 4 * 1024 * 1024;
    /** 이어서 이만큼 실패하면 S3 장애로 보고 그 주기를 끝낸다. */
    static final int MAX_CONSECUTIVE_FAILURES = 3;
    /** 한 번에 배정할 묶음 수. 워치 100명의 5분치가 약 16,000건이다. */
    private static final int PAGE_SIZE = 20_000;
    private static final long INTERVAL_MS = 300_000L;
    private static final long MILLIS_PER_SECOND = 1_000L;
    private static final String CONTENT_TYPE = "application/gzip";

    private final SensorRawRepository sensorRawRepository;
    private final S3Service s3Service;
    private final S3ObjectDeletionTaskService s3ObjectDeletionTaskService;
    private final TransactionTemplate transaction;
    private final MeterRegistry meterRegistry;
    private final int pageSize;
    private ScheduledExecutorService executor;
    /** 이 주기에서 이어서 실패한 S3 올리기 수. 올리기 스레드만 쓴다. */
    private int consecutiveFailures;
    private volatile long stagedRows;
    private volatile Long oldestStagedAtMs;
    private volatile long finishedAtMs = System.currentTimeMillis();

    @Autowired
    public SensorRawBundler(SensorRawRepository sensorRawRepository, S3Service s3Service,
                            S3ObjectDeletionTaskService s3ObjectDeletionTaskService,
                            PlatformTransactionManager transactionManager, MeterRegistry meterRegistry) {
        this(sensorRawRepository, s3Service, s3ObjectDeletionTaskService, transactionManager, meterRegistry, PAGE_SIZE);
    }

    SensorRawBundler(SensorRawRepository sensorRawRepository, S3Service s3Service,
                     S3ObjectDeletionTaskService s3ObjectDeletionTaskService,
                     PlatformTransactionManager transactionManager, MeterRegistry meterRegistry, int pageSize) {
        this.sensorRawRepository = sensorRawRepository;
        this.s3Service = s3Service;
        this.s3ObjectDeletionTaskService = s3ObjectDeletionTaskService;
        this.transaction = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistry;
        this.pageSize = pageSize;
        Gauge.builder(STAGED_ROWS_METRIC, this, bundler -> bundler.stagedRows).register(meterRegistry);
        Gauge.builder(OLDEST_AGE_METRIC, this, SensorRawBundler::oldestAgeSeconds).baseUnit("seconds")
                .register(meterRegistry);
        Gauge.builder(IDLE_METRIC, this, bundler -> secondsSince(bundler.finishedAtMs)).baseUnit("seconds")
                .register(meterRegistry);
    }

    @PostConstruct
    void start() {
        executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sensor-raw-bundle");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(this::runCycle, INTERVAL_MS, INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** 예외를 밖으로 내지 않는다. 예약 실행기는 작업이 예외로 끝나면 다음 실행을 멈춘다. */
    void runCycle() {
        try {
            consecutiveFailures = 0;
            boolean healthy = uploadAll(sensorRawRepository.findPendingObjects());
            while (healthy) {
                List<UnassignedRaw> page = sensorRawRepository.findUnassigned(pageSize);
                List<PendingObject> assigned = assign(page);
                healthy = uploadAll(assigned);
                if (page.size() < pageSize || assigned.isEmpty()) {
                    break;
                }
            }
            stagedRows = sensorRawRepository.countStaged();
            oldestStagedAtMs = sensorRawRepository.findOldestStagedAtMs().orElse(null);
            finishedAtMs = System.currentTimeMillis();
        } catch (RuntimeException e) {
            log.warn("센서 원문 묶음 올리기 주기 실패: errorType={}", e.getClass().getSimpleName());
        }
    }

    /** 회원, 스트림, 회차로 나누고 상한에서 끊어 객체마다 한 트랜잭션으로 배정한다. */
    private List<PendingObject> assign(List<UnassignedRaw> page) {
        Map<Group, List<UnassignedRaw>> groups = new LinkedHashMap<>();
        for (UnassignedRaw raw : page) {
            groups.computeIfAbsent(new Group(raw.memberId(), raw.stream(), raw.runId()), key -> new ArrayList<>())
                    .add(raw);
        }
        List<PendingObject> assigned = new ArrayList<>();
        groups.forEach((group, batches) -> {
            for (List<UnassignedRaw> part : split(batches)) {
                try {
                    assigned.add(transaction.execute(status -> assignOne(group, part)));
                } catch (RuntimeException e) {
                    // 배정이 롤백돼 원문은 임시 보관에 그대로 있다. 다음 주기에 다시 고른다.
                    log.warn("센서 원문 배정 실패: memberId={}, batches={}, errorType={}",
                            group.memberId(), part.size(), e.getClass().getSimpleName());
                }
            }
        });
        return assigned;
    }

    /** 탈퇴 삭제가 먼저 끝났으면 묶음이 사라져 배정 수가 맞지 않고 롤백된다. */
    private PendingObject assignOne(Group group, List<UnassignedRaw> batches) {
        sensorRawRepository.lockMember(group.memberId());
        String objectKey = "sensor/%d/%s/%s.bin%s".formatted(
                group.memberId(), group.stream(), UUID.randomUUID(), SensorRawReader.COMPRESSED_SUFFIX);
        long objectId = sensorRawRepository.createObject(group.memberId(), objectKey, LocalDateTime.now());
        if (sensorRawRepository.assign(objectId, batches) != batches.size()) {
            throw new IllegalStateException("sensor raw batches changed while assigning");
        }
        return new PendingObject(objectId, group.memberId(), objectKey);
    }

    private static List<List<UnassignedRaw>> split(List<UnassignedRaw> batches) {
        List<List<UnassignedRaw>> parts = new ArrayList<>();
        List<UnassignedRaw> part = new ArrayList<>();
        long bytes = 0;
        for (UnassignedRaw batch : batches) {
            if (!part.isEmpty() && (part.size() == MAX_BATCHES || bytes + batch.byteSize() > MAX_BYTES)) {
                parts.add(part);
                part = new ArrayList<>();
                bytes = 0;
            }
            part.add(batch);
            bytes += batch.byteSize();
        }
        parts.add(part);
        return parts;
    }

    /**
     * 하나씩 올린다. S3 올리기가 이 주기에서 이어서 세 번 실패하면 false다. 실패한 객체는 목록에 남아 다음 주기가 다시 올린다.
     * 원문이 깨져 올리지 못한 객체는 S3 장애로 세지 않는다. 세면 그런 객체 셋이 앞에서 모든 올리기를 막는다.
     */
    private boolean uploadAll(List<PendingObject> objects) {
        for (PendingObject object : objects) {
            try {
                upload(object);
                consecutiveFailures = 0;
            } catch (BusinessException e) {
                consecutiveFailures++;
                log.warn("센서 원문 묶음 S3 올리기 실패: memberId={}, sensorObjectId={}, errorType={}",
                        object.memberId(), object.id(), e.getClass().getSimpleName());
                if (consecutiveFailures == MAX_CONSECUTIVE_FAILURES) {
                    return false;
                }
            } catch (RuntimeException e) {
                log.error("센서 원문 묶음 처리 실패: memberId={}, sensorObjectId={}, errorType={}",
                        object.memberId(), object.id(), e.getClass().getSimpleName());
            }
        }
        return true;
    }

    private void upload(PendingObject object) {
        List<AssignedRaw> batches = sensorRawRepository.findAssigned(object.id());
        if (batches.isEmpty()) {
            // 배정 뒤 보관 기간 정리 등이 묶음을 모두 지웠다. 앞서 올리다 만 객체가 있을 수 있어 키도 지운다.
            transaction.executeWithoutResult(status -> {
                sensorRawRepository.deleteObject(object.id());
                s3ObjectDeletionTaskService.scheduleKeys(object.memberId(), List.of(object.objectKey()));
            });
            return;
        }
        byte[] raw = concatenate(batches);
        byte[] compressed = gzip(raw);
        try {
            s3Service.uploadBytes(object.objectKey(), compressed, CONTENT_TYPE);
        } catch (BusinessException e) {
            // 응답만 놓치고 객체는 저장됐을 수 있다. 객체 행이 이미 지워졌으면 다시 올릴 주기가 없어 여기서 키를 지운다.
            transaction.executeWithoutResult(status -> {
                if (!sensorRawRepository.objectExists(object.id())) {
                    s3ObjectDeletionTaskService.scheduleKeys(object.memberId(), List.of(object.objectKey()));
                }
            });
            throw e;
        }
        transaction.executeWithoutResult(status -> finish(object, batches));
        meterRegistry.counter(BYTES_METRIC, "stage", "raw").increment(raw.length);
        meterRegistry.counter(BYTES_METRIC, "stage", "stored").increment(compressed.length);
    }

    private void finish(PendingObject object, List<AssignedRaw> batches) {
        if (sensorRawRepository.markUploaded(object.id(), System.currentTimeMillis(), LocalDateTime.now()) == 0) {
            // 올리는 사이 탈퇴 삭제가 객체 행을 지웠다. 지운 뒤에 생긴 객체라 다시 지운다.
            s3ObjectDeletionTaskService.scheduleKeys(object.memberId(), List.of(object.objectKey()));
            return;
        }
        sensorRawRepository.deleteStaged(batches.stream().map(AssignedRaw::sensorBatchId).toList());
    }

    /**
     * 배정 때 적은 위치에 원문을 놓는다. 배정 뒤 지워진 묶음의 자리는 0으로 남아 나머지 위치가 어긋나지 않는다.
     * 임시 보관을 지우면 되돌릴 수 없으므로 여기서 받은 원문과 같은지 확인한다.
     */
    private static byte[] concatenate(List<AssignedRaw> batches) {
        AssignedRaw last = batches.get(batches.size() - 1);
        byte[] raw = new byte[last.offset() + last.byteSize()];
        for (AssignedRaw batch : batches) {
            if (batch.payload() == null || batch.payload().length != batch.byteSize()
                    || !SensorBatchService.sha256(batch.payload()).equals(batch.payloadSha256())) {
                throw new IllegalStateException("staged sensor raw is broken: sensorBatchId=" + batch.sensorBatchId());
            }
            System.arraycopy(batch.payload(), 0, raw, batch.offset(), batch.byteSize());
        }
        return raw;
    }

    static byte[] gzip(byte[] raw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private double oldestAgeSeconds() {
        Long oldest = oldestStagedAtMs;
        if (oldest == null) {
            return 0;
        }
        return secondsSince(oldest);
    }

    private static double secondsSince(long epochMs) {
        return (double) (System.currentTimeMillis() - epochMs) / MILLIS_PER_SECOND;
    }

    private record Group(long memberId, String stream, String runId) {}
}
