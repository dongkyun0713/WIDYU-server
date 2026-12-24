package com.widyu.sensor.application;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.widyu.decision.application.FallAssessmentService;
import com.widyu.global.config.JpaAuditingConfig;
import com.widyu.global.crypto.AesGcmStringConverter;
import com.widyu.global.error.BusinessException;
import com.widyu.global.infrastructure.s3.S3Service;
import com.widyu.global.infrastructure.s3.deletion.S3ObjectDeletionTaskService;
import com.widyu.heart.application.HeartRateBatchService;
import com.widyu.heart.application.Stage0SampleBuffer;
import com.widyu.member.Member;
import com.widyu.member.MemberType;
import com.widyu.member.repository.MemberRepository;
import com.widyu.run.application.CollectionRunService;
import com.widyu.sensor.SensorBatch;
import com.widyu.sensor.SensorIngestChannel;
import com.widyu.sensor.dto.response.SensorBatchResult;
import com.widyu.sensor.repository.SensorBatchRepository;
import com.widyu.sensor.repository.SensorRawRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Validation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 임시 보관을 켠 수신을 실제 MySQL과 Flyway 스키마에서 확인한다(LLD-0228 인수조건 1, 2, 4).
 * 재시작은 애플리케이션 컨텍스트를 닫고 같은 DB로 새 컨텍스트를 띄워 흉내 낸다. 메모리에 둔 것은 남지 않는다. S3는 메모리 대역이다.
 *
 * <p>실행: {@code SENSOR_RAW_MYSQL_URL=jdbc:mysql://127.0.0.1:<port>/sensor_raw_<name> DB_USERNAME=root DB_PASSWORD=
 * ./gradlew :backend:widyu-api:test --tests 'com.widyu.sensor.application.SensorRawBundleMySqlTest'}
 */
@EnabledIfEnvironmentVariable(named = "SENSOR_RAW_MYSQL_URL", matches = ".+")
@Tag("sensor-raw-mysql")
@DisplayName("센서 원문 임시 보관 MySQL 테스트")
class SensorRawBundleMySqlTest {

    private final Map<String, byte[]> objects = new HashMap<>();
    private final S3Service s3Service = SensorRawFixture.memoryS3(objects);

    @Test
    @DisplayName("STORED를 받은 묶음은 S3로 옮기기 전에 재시작해도 남고, 이어서 올린 뒤에도 보낸 바이트로 읽힌다")
    void STORED를_받은_묶음은_재시작해도_남는다() {
        // given
        List<byte[]> sent = new ArrayList<>();
        Long memberId;
        try (ConfigurableApplicationContext before = start()) {
            memberId = member(before);
            for (int seq = 0; seq < 20; seq++) {
                byte[] payload = imu(seq, "가나다");
                assertThat(service(before).ingest(memberId, payload, SensorIngestChannel.REST).result())
                        .isEqualTo(SensorBatchResult.STORED);
                sent.add(payload);
            }
            byte[] heart = heart();
            assertThat(service(before).ingest(memberId, heart, SensorIngestChannel.REST).result())
                    .isEqualTo(SensorBatchResult.STORED);
            sent.add(heart);
            then(s3Service).should(never()).uploadBytes(anyString(), any(), anyString());
        }

        try (ConfigurableApplicationContext after = start()) {
            // when
            List<byte[]> staged = read(after, memberId);
            bundle(after);
            List<byte[]> bundled = read(after, memberId);
            SensorBatchResult resent = service(after).ingest(memberId, sent.get(0), SensorIngestChannel.REST).result();

            // then
            assertThat(staged).containsExactlyElementsOf(sent);
            assertThat(bundled).containsExactlyElementsOf(sent);
            assertThat(resent).isEqualTo(SensorBatchResult.DUPLICATE);
            assertThat(count(after, "sensor_batch", memberId)).isEqualTo(21);
            assertThat(after.getBean(SensorRawRepository.class).countStaged()).isZero();
            then(s3Service).should(times(2)).uploadBytes(anyString(), any(), anyString());
        }
    }

    @Test
    @DisplayName("같은 묶음이 동시에 와도 한 건만 저장하고 나머지는 DUPLICATE이며, 원문이 다르면 거부한다")
    void 같은_묶음이_동시에_와도_한_건만_저장한다() throws Exception {
        try (ConfigurableApplicationContext context = start()) {
            // given
            Long memberId = member(context);
            SensorBatchService service = service(context);
            ExecutorService executor = Executors.newFixedThreadPool(8);
            Map<SensorBatchResult, Integer> results = new HashMap<>();

            // when
            try {
                for (int round = 100; round < 120; round++) {
                    byte[] payload = imu(round, "동시");
                    CountDownLatch start = new CountDownLatch(1);
                    List<Future<SensorBatchResult>> futures = new ArrayList<>();
                    for (int index = 0; index < 8; index++) {
                        futures.add(executor.submit(() -> {
                            start.await();
                            return service.ingest(memberId, payload, SensorIngestChannel.REST).result();
                        }));
                    }
                    start.countDown();
                    for (Future<SensorBatchResult> future : futures) {
                        results.merge(future.get(), 1, Integer::sum);
                    }
                }
            } finally {
                executor.shutdownNow();
            }

            // then
            assertThat(results).isEqualTo(Map.of(SensorBatchResult.STORED, 20, SensorBatchResult.DUPLICATE, 140));
            assertThat(count(context, "sensor_batch", memberId)).isEqualTo(20);
            assertThat(read(context, memberId)).hasSize(20);
            assertThatThrownBy(() -> service.ingest(memberId, imu(100, "다른 원문"), SensorIngestChannel.REST))
                    .isInstanceOf(BusinessException.class);
            bundle(context);
        }
    }

    @Test
    @DisplayName("탈퇴 삭제가 객체 키를 읽은 뒤에는 그 회원의 새 객체가 배정되지 않고, 삭제가 끝나면 아무 원문도 남지 않는다")
    void 탈퇴_삭제와_배정은_줄을_선다() throws Exception {
        try (ConfigurableApplicationContext context = start()) {
            // given
            Long memberId = member(context);
            service(context).ingest(memberId, imu(200, "탈퇴"), SensorIngestChannel.REST);
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            TransactionTemplate withdrawal =
                    new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            ExecutorService executor = Executors.newSingleThreadExecutor();

            // when: 탈퇴 삭제가 회원을 잠그고 키를 읽은 사이에 올리기 주기가 돈다
            try {
                Future<?> cycle = withdrawal.execute(status -> {
                    jdbc.queryForList("SELECT id FROM member WHERE id = ? FOR UPDATE", Long.class, memberId);
                    assertThat(count(context, "sensor_object", memberId)).isZero();
                    Future<?> running = executor.submit(() -> bundle(context));
                    assertThatThrownBy(() -> running.get(2, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                    jdbc.update("DELETE FROM sensor_batch_raw WHERE sensor_batch_id IN"
                            + " (SELECT sensor_batch_id FROM sensor_batch WHERE member_id = ?)", memberId);
                    jdbc.update("DELETE FROM sensor_batch WHERE member_id = ?", memberId);
                    jdbc.update("DELETE FROM sensor_object WHERE member_id = ?", memberId);
                    return running;
                });
                cycle.get(30, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }

            // then
            assertThat(objects).isEmpty();
            assertThat(count(context, "sensor_object", memberId)).isZero();
        }
    }

    private static ConfigurableApplicationContext start() {
        String url = System.getenv("SENSOR_RAW_MYSQL_URL");
        if (url == null || !url.matches("jdbc:mysql://127\\.0\\.0\\.1:[0-9]+/sensor_raw_[a-zA-Z0-9_]+")) {
            throw new IllegalArgumentException("루프백의 일회용 sensor_raw_ 데이터베이스만 허용합니다.");
        }
        return new SpringApplicationBuilder(Config.class).web(WebApplicationType.NONE).properties(
                "spring.config.location=optional:classpath:/sensor-raw-empty.properties",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
                "spring.datasource.url=" + url,
                "spring.datasource.username=" + System.getenv().getOrDefault("DB_USERNAME", "root"),
                "spring.datasource.password=" + System.getenv().getOrDefault("DB_PASSWORD", ""),
                "widyu.encryption.aes-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=").run();
    }

    private static Long member(ConfigurableApplicationContext context) {
        return context.getBean(MemberRepository.class).save(Member.createMember(
                MemberType.SENIOR, "시니어", "019" + (System.nanoTime() % 100_000_000L))).getId();
    }

    private SensorBatchService service(ConfigurableApplicationContext context) {
        SensorRawStore store = new SensorRawStore(s3Service, context.getBean(SensorBatchRepository.class),
                context.getBean(SensorRawRepository.class), context.getBean(PlatformTransactionManager.class),
                new SimpleMeterRegistry(), true);
        HeartRateBatchService heartRateBatchService = mock(HeartRateBatchService.class);
        willReturn(new HeartRateBatchService.BatchOutcome(1, 0, 0)).given(heartRateBatchService)
                .storeAndAssess(any(), any(), any(), any(), any(), any(), anyLong());
        return new SensorBatchService(context.getBean(SensorBatchRepository.class), mock(ClockMappingService.class),
                heartRateBatchService, mock(FallAssessmentService.class),
                mock(ActivityStateService.class), mock(CollectionRunService.class),
                context.getBean(MemberRepository.class), store,
                Validation.buildDefaultValidatorFactory().getValidator(),
                SensorConfigFixture.properties(), new ObjectMapper(), mock(SensorDroppedRangeService.class),
                mock(SensorBatchRejectionRecorder.class), new SimpleMeterRegistry(), mock(Stage0SampleBuffer.class));
    }

    private List<byte[]> read(ConfigurableApplicationContext context, Long memberId) {
        List<SensorBatch> batches = context.getBean(SensorBatchRepository.class)
                .findMemberWindowBatches(memberId, 0L, Long.MAX_VALUE);
        return new SensorRawReader(s3Service, context.getBean(SensorRawRepository.class)).read(batches, Runnable::run);
    }

    private static long count(ConfigurableApplicationContext context, String table, Long memberId) {
        return context.getBean(JdbcTemplate.class).queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE member_id = ?", Long.class, memberId);
    }

    private void bundle(ConfigurableApplicationContext context) {
        new SensorRawBundler(context.getBean(SensorRawRepository.class), s3Service,
                mock(S3ObjectDeletionTaskService.class), context.getBean(PlatformTransactionManager.class),
                new SimpleMeterRegistry()).runCycle();
    }

    /** IMU보다 뒤에 잰 심박 묶음. */
    private static byte[] heart() {
        return """
                {"v":2, "stream":"hr", "batch_id":"01kehr00000000000000000001", "device_id":"gw-3f2a", "session_id":"s-1",
                 "seq":1, "clock":{"boot_id":"b7c1","clock_mapping_id":"cm-01","anchor_elapsed_ns":"1","anchor_epoch_ms":1,
                 "uncertainty_ms":2.0}, "samples":[{"bpm":72,"ts_ms":1760000900000,"accuracy":"HIGH"}], "on_body":true}
                """.getBytes(UTF_8);
    }

    /** 공백과 모르는 필드를 섞은 본문. {@code seq}마다 측정 시각이 뒤라 읽는 순서가 보낸 순서와 같다. */
    private static byte[] imu(int seq, String note) {
        return SensorBatchFixture.batch(SensorBatchFixture.ACC, "null")
                .replace(SensorBatchFixture.BATCH_ID, "01kd%022d".formatted(seq))
                .replace("\"seq\": 88213", "\"seq\": " + seq)
                .replace("\"anchor_epoch_ms\": 1760000000000", "\"anchor_epoch_ms\": " + (1_760_000_000_000L + seq * 1_000L))
                .replace("\"v\": 2,", "\"v\": 2,   \"note\":\"" + note + "\",").getBytes(UTF_8);
    }

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class, JdbcTemplateAutoConfiguration.class})
    @EntityScan("com.widyu")
    @EnableJpaRepositories(basePackages = {"com.widyu.member.repository", "com.widyu.sensor.repository"})
    @Import({AesGcmStringConverter.class, JpaAuditingConfig.class, SensorRawRepository.class})
    static class Config {
    }
}
