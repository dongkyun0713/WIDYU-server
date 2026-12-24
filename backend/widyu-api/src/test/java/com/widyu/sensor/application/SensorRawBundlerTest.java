package com.widyu.sensor.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.error.BusinessException;
import com.widyu.global.error.ErrorCode;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionTaskService;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

@DataJpaTest
@ActiveProfiles("test")
@Import({JpaAuditingConfig.class, SensorRawRepository.class})
@DisplayName("센서 원문 묶음 올리기 테스트")
class SensorRawBundlerTest {

    private static final String IMU = "imu_watch";
    private static final String HR = "hr";

    @Autowired private SensorRawRepository sensorRawRepository;
    @Autowired private SensorBatchRepository sensorBatchRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TestEntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;

    private final Map<String, byte[]> objects = new HashMap<>();
    private final S3Service s3Service = SensorRawFixture.memoryS3(objects);
    private final S3ObjectDeletionTaskService deletionTasks = mock(S3ObjectDeletionTaskService.class);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Map<SensorBatch, byte[]> sent = new HashMap<>();
    private int sequence;
    private Member member;

    @BeforeEach
    void setUp() {
        member = entityManager.persist(Member.createMember(MemberType.SENIOR, "시니어", "01099990002"));
    }

    @Test
    @DisplayName("임시 보관으로 저장하면 S3를 부르지 않고 인덱스 행과 원문을 함께 남긴다")
    void 임시_보관으로_저장하면_S3를_부르지_않는다() {
        // when
        SensorBatch batch = send(member, IMU, null);

        // then
        assertThat(batch.getS3Key()).isEmpty();
        assertThat(sensorRawRepository.findStagedPayloads(List.of(batch.getId())).get(batch.getId()))
                .isEqualTo(sent.get(batch));
        assertThat(meterRegistry.timer(SensorRawStore.STORE_METRIC, "mode", "staged").count()).isEqualTo(1);
        then(s3Service).shouldHaveNoInteractions();
    }

    @Test
    @DisplayName("워치 한 명의 1시간분 1,920건을 5분마다 올리면 PUT은 24번이고 모든 원문이 보낸 바이트로 읽힌다")
    void 워치_한_명의_1시간분을_24번에_올린다() {
        // given
        SensorRawBundler bundler = bundler();

        // when
        for (int cycle = 0; cycle < 12; cycle++) {
            for (int index = 0; index < 60; index++) {
                send(member, IMU, null);
            }
            for (int index = 0; index < 100; index++) {
                send(member, HR, null);
            }
            bundler.runCycle();
        }

        // then
        assertThat(sent).hasSize(1_920);
        then(s3Service).should(times(24)).uploadBytes(anyString(), any(), anyString());
        assertThat(objects.keySet()).allMatch(key -> key.startsWith("sensor/" + member.getId() + "/")
                && key.endsWith(".bin.gz"));
        assertThat(rows("sensor_batch_raw")).isZero();
        assertAllReadable();
        double raw = meterRegistry.counter(SensorRawBundler.BYTES_METRIC, "stage", "raw").count();
        double stored = meterRegistry.counter(SensorRawBundler.BYTES_METRIC, "stage", "stored").count();
        assertThat(raw).isEqualTo(sent.values().stream().mapToInt(payload -> payload.length).sum());
        assertThat(stored).isEqualTo(objects.values().stream().mapToInt(object -> object.length).sum());
        assertThat(meterRegistry.get(SensorRawBundler.STAGED_ROWS_METRIC).gauge().value()).isZero();
        assertThat(meterRegistry.get(SensorRawBundler.OLDEST_AGE_METRIC).gauge().value()).isZero();
    }

    @Test
    @DisplayName("회원, 스트림, 회차가 다른 묶음은 한 객체에 섞이지 않는다")
    void 회원과_스트림과_회차가_다르면_객체를_나눈다() {
        // given
        Member other = entityManager.persist(Member.createMember(MemberType.SENIOR, "시니어", "01099990003"));
        for (int index = 0; index < 2; index++) {
            send(member, IMU, null);
            send(member, IMU, "run-1");
            send(member, IMU, "run-2");
            send(member, HR, null);
            send(other, IMU, null);
        }

        // when
        bundler().runCycle();

        // then
        assertThat(objects).hasSize(5);
        assertThat(jdbc.queryForObject("SELECT MAX(cnt) FROM (SELECT COUNT(DISTINCT CONCAT(member_id, stream,"
                + " COALESCE(run_id, '-'))) AS cnt FROM sensor_batch GROUP BY sensor_object_id) grouped", Long.class))
                .isEqualTo(1);
        assertAllReadable();
    }

    @Test
    @DisplayName("한 번에 고르는 수보다 많이 밀려도 한 주기에 모두 올린다")
    void 한_번에_고르는_수보다_많이_밀려도_모두_올린다() {
        // given
        for (int index = 0; index < 7; index++) {
            send(member, IMU, null);
        }

        // when
        new SensorRawBundler(sensorRawRepository, s3Service, deletionTasks, transactionManager, meterRegistry, 3)
                .runCycle();

        // then
        assertThat(rows("sensor_batch_raw")).isZero();
        assertThat(objects).hasSize(3);
        assertAllReadable();
    }

    @Test
    @DisplayName("묶음 1,000개나 압축 전 4MB를 넘으면 객체를 나눈다")
    void 상한을_넘으면_객체를_나눈다() {
        // given: 1.5MB 셋은 4MB를 넘고, 작은 묶음 1,001개는 개수를 넘는다
        for (int index = 0; index < 3; index++) {
            send(member, IMU, null, new byte[1_500_000]);
        }
        for (int index = 0; index < 1_001; index++) {
            send(member, HR, null);
        }

        // when
        bundler().runCycle();

        // then
        assertThat(jdbc.queryForList("SELECT COUNT(*) FROM sensor_batch GROUP BY sensor_object_id ORDER BY 1",
                Long.class)).containsExactly(1L, 1L, 2L, 1_000L);
        assertAllReadable();
    }

    @Test
    @DisplayName("PUT이 끝난 직후 죽어도 다음 주기가 새 묶음을 섞지 않고 같은 키에 같은 바이트를 다시 올린다")
    void PUT_직후_죽어도_같은_키에_같은_바이트를_다시_올린다() {
        // given: 객체는 저장됐지만 응답을 받지 못했다
        SensorBatch first = send(member, IMU, null);
        failUploads(1, true);
        SensorRawBundler bundler = bundler();
        bundler.runCycle();
        Map<String, byte[]> afterCrash = new HashMap<>(objects);
        List<byte[]> readBeforeRetry = reader().read(List.of(first), Runnable::run);
        send(member, IMU, null);

        // when
        bundler.runCycle();

        // then
        assertThat(afterCrash).hasSize(1);
        assertThat(readBeforeRetry).containsExactly(sent.get(first));
        String key = afterCrash.keySet().iterator().next();
        assertThat(objects.get(key)).isEqualTo(afterCrash.get(key));
        assertThat(objects).hasSize(2);
        assertThat(rows("sensor_batch_raw")).isZero();
        assertAllReadable();
    }

    @Test
    @DisplayName("S3가 계속 실패하면 세 번 만에 주기를 끝내고 원문을 남기며, 복구되면 모두 올린다")
    void S3가_계속_실패하면_세_번_만에_멈추고_복구되면_모두_올린다() {
        // given
        for (int index = 0; index < 5; index++) {
            send(member, IMU, "run-" + index);
        }
        failUploads(Integer.MAX_VALUE, false);
        SensorRawBundler bundler = bundler();

        // when
        bundler.runCycle();
        bundler.runCycle();
        long stagedWhileDown = rows("sensor_batch_raw");
        double age = meterRegistry.get(SensorRawBundler.OLDEST_AGE_METRIC).gauge().value();
        send(member, IMU, null);
        then(s3Service).should(times(6)).uploadBytes(anyString(), any(), anyString());
        failUploads(0, false);
        bundler.runCycle();

        // then: 객체 행이 남아 있으면 다시 올릴 것이라 키를 지우지 않는다
        then(deletionTasks).shouldHaveNoInteractions();
        assertThat(stagedWhileDown).isEqualTo(5);
        assertThat(age).isPositive();
        assertThat(rows("sensor_batch_raw")).isZero();
        assertThat(objects).hasSize(6);
        assertAllReadable();
    }

    @Test
    @DisplayName("앞 주기에 남은 객체와 새로 배정한 객체에 걸쳐 이어서 세 번 실패해도 주기를 끝낸다")
    void 남은_객체와_새_객체에_걸쳐_세_번_실패해도_멈춘다() {
        // given: 앞 주기에서 객체 둘이 실패해 남았다
        send(member, IMU, "run-1");
        send(member, IMU, "run-2");
        failUploads(Integer.MAX_VALUE, false);
        SensorRawBundler bundler = bundler();
        bundler.runCycle();
        for (int index = 0; index < 3; index++) {
            send(member, HR, "run-" + index);
        }

        // when
        bundler.runCycle();

        // then: 첫 주기 2번, 둘째 주기는 남은 둘과 새 객체 하나까지 3번이다
        then(s3Service).should(times(5)).uploadBytes(anyString(), any(), anyString());
        assertThat(rows("sensor_batch_raw")).isEqualTo(5);
    }

    @Test
    @DisplayName("PUT 실패 사이에 묶음이 모두 지워진 객체가 끼어도 이어진 실패로 세어 주기를 끝낸다")
    void PUT_실패_사이에_빈_객체가_끼어도_이어진_실패로_센다() {
        // given: 앞 주기에 객체 셋이 남았고 가운데 객체의 묶음은 그 뒤 지워졌다
        List<SensorBatch> batches = new ArrayList<>();
        for (int index = 0; index < 5; index++) {
            batches.add(send(member, IMU, "run-" + index));
        }
        failUploads(Integer.MAX_VALUE, false);
        SensorRawBundler bundler = bundler();
        bundler.runCycle();
        jdbc.update("DELETE FROM sensor_batch_raw WHERE sensor_batch_id = ?", batches.get(2).getId());
        jdbc.update("DELETE FROM sensor_batch WHERE sensor_batch_id = ?", batches.get(2).getId());

        // when
        bundler.runCycle();

        // then: 두 주기 모두 PUT 세 번에서 멈춘다(빈 객체는 PUT을 하지 않는다)
        then(s3Service).should(times(6)).uploadBytes(anyString(), any(), anyString());
    }

    @Test
    @DisplayName("임시 보관 원문이 해시와 다르면 올리지도 지우지도 않고 다른 객체는 올린다")
    void 원문이_해시와_다르면_올리지_않고_다른_객체는_올린다() {
        // given: 깨진 객체가 S3 장애 기준(3)보다 많다
        for (int index = 0; index < 4; index++) {
            SensorBatch broken = send(member, IMU, "broken-" + index);
            jdbc.update("UPDATE sensor_batch_raw SET payload = X'00' WHERE sensor_batch_id = ?", broken.getId());
        }
        SensorBatch healthy = send(member, HR, null);

        // when
        bundler().runCycle();

        // then
        assertThat(objects).hasSize(1);
        assertThat(rows("sensor_batch_raw")).isEqualTo(4);
        assertThat(reader().read(List.of(healthy), Runnable::run)).containsExactly(sent.get(healthy));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("올리는 사이 탈퇴 삭제가 객체 행을 지웠으면 PUT 응답을 받았든 놓쳤든 그 키를 삭제 작업에 넣는다")
    void 올리는_사이_객체_행이_지워지면_키를_삭제_작업에_넣는다(boolean responseLost) {
        // given
        send(member, IMU, null);
        willAnswer(invocation -> {
            objects.put(invocation.getArgument(0), invocation.getArgument(1));
            jdbc.update("DELETE FROM sensor_batch_raw");
            jdbc.update("DELETE FROM sensor_batch");
            jdbc.update("DELETE FROM sensor_object");
            if (responseLost) {
                throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
            }
            return null;
        }).given(s3Service).uploadBytes(anyString(), any(), anyString());

        // when
        bundler().runCycle();

        // then
        then(deletionTasks).should().scheduleKeys(member.getId(), List.copyOf(objects.keySet()));
    }

    @Test
    @DisplayName("배정 뒤 묶음 일부가 지워지면 남은 묶음만 올리고, 모두 지워지면 객체 행과 키를 지운다")
    void 배정_뒤_묶음이_지워지면_남은_것만_올린다() {
        // given: 배정까지만 끝난 객체 둘
        SensorBatch removed = send(member, IMU, null);
        SensorBatch kept = send(member, IMU, null);
        SensorBatch alone = send(member, HR, null);
        failUploads(2, false);
        SensorRawBundler bundler = bundler();
        bundler.runCycle();
        for (SensorBatch batch : List.of(removed, alone)) {
            jdbc.update("DELETE FROM sensor_batch_raw WHERE sensor_batch_id = ?", batch.getId());
            jdbc.update("DELETE FROM sensor_batch WHERE sensor_batch_id = ?", batch.getId());
        }

        // when
        bundler.runCycle();

        // then: 지운 묶음의 원문은 객체에 들어가지 않는다
        assertThat(objects).hasSize(1);
        assertThat(reader().read(List.of(kept), Runnable::run)).containsExactly(sent.get(kept));
        assertThat(rows("sensor_object")).isEqualTo(1);
        then(deletionTasks).should(times(1)).scheduleKeys(anyLong(), any());
    }

    @Test
    @DisplayName("임시 보관을 끄면 새 묶음은 전용 객체로 저장하고 남은 임시 보관분은 다음 주기에 올린다")
    void 임시_보관을_끄면_전용_객체로_저장하고_남은_것은_올린다() {
        // given
        send(member, IMU, null);

        // when
        byte[] payload = "{\"off\":true}".getBytes(UTF_8);
        SensorRawStore off = store(false);
        SensorRawStore.Uploaded uploaded = off.upload(member.getId(), "watch-1", IMU, "off", "sha", payload);
        bundler().runCycle();

        // then
        assertThat(uploaded.objectKey()).isEqualTo("sensor/%d/watch-1/imu_watch/off-sha.json".formatted(member.getId()));
        assertThat(objects.get(uploaded.objectKey())).isEqualTo(payload);
        assertThat(rows("sensor_batch_raw")).isZero();
        assertAllReadable();
    }

    @Test
    @DisplayName("올릴 것이 없으면 S3를 부르지 않고 객체 행도 만들지 않는다")
    void 올릴_것이_없으면_아무것도_하지_않는다() {
        // when
        bundler().runCycle();

        // then
        then(s3Service).should(never()).uploadBytes(anyString(), any(), anyString());
        assertThat(rows("sensor_object")).isZero();
    }

    /** 처음 {@code count}번의 PUT을 실패시킨다. {@code stored}면 객체는 저장된 뒤 실패로 끝난다. */
    private void failUploads(int count, boolean stored) {
        int[] left = {count};
        willAnswer(invocation -> {
            boolean fail = left[0] > 0;
            if (fail) {
                left[0]--;
            }
            if (!fail || stored) {
                objects.put(invocation.getArgument(0), invocation.getArgument(1));
            }
            if (fail) {
                throw new BusinessException(ErrorCode.FILE_UPLOAD_FAILED);
            }
            return null;
        }).given(s3Service).uploadBytes(anyString(), any(), anyString());
    }

    private void assertAllReadable() {
        List<SensorBatch> batches = new ArrayList<>(sent.keySet());
        List<byte[]> payloads = reader().read(batches, Runnable::run);
        for (int index = 0; index < batches.size(); index++) {
            assertThat(payloads.get(index)).isEqualTo(sent.get(batches.get(index)));
        }
    }

    /** 공백, 한글, 모르는 필드가 든 서로 다른 원문을 보낸다. */
    private SensorBatch send(Member owner, String stream, String runId) {
        return send(owner, stream, runId,
                "{ \"seq\" : %d,\n\"unknown\":\"가나다\",  \"stream\":\"%s\"}\n".formatted(sequence, stream).getBytes(UTF_8));
    }

    private SensorBatch send(Member owner, String stream, String runId, byte[] payload) {
        String batchId = "01KCCCCC%018d".formatted(sequence++);
        SensorBatch batch = SensorRawFixture.batch(owner, batchId, stream, runId, payload);
        SensorRawStore store = store(true);
        store.save(batch, payload, store.upload(owner.getId(), "watch-1", stream, batchId, "sha", payload));
        sent.put(batch, payload);
        return batch;
    }

    private SensorRawStore store(boolean bundleEnabled) {
        return new SensorRawStore(s3Service, sensorBatchRepository, sensorRawRepository, transactionManager,
                meterRegistry, bundleEnabled);
    }

    private SensorRawBundler bundler() {
        return new SensorRawBundler(sensorRawRepository, s3Service, deletionTasks, transactionManager, meterRegistry);
    }

    private SensorRawReader reader() {
        return new SensorRawReader(s3Service, sensorRawRepository);
    }

    private long rows(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }
}
