package com.widyu.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.metrics.export.prometheus.PrometheusMetricsExportAutoConfiguration;
import org.springframework.boot.actuate.metrics.export.prometheus.PrometheusOutputFormat;
import org.springframework.boot.actuate.metrics.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Spring Boot와 레지스트리의 짝이 맞지 않으면 기동은 되면서 {@code /actuator/prometheus}만 404가 된다(LLD-0239).
 * 배포 확인과 운영 알림이 모두 이 주소에 기댄다.
 */
@DisplayName("Prometheus 지표 주소 테스트")
class PrometheusEndpointTest {

    @Test
    @DisplayName("지표 주소가 만들어지고 알림 규칙이 쓰는 이름 규칙으로 내보낸다")
    void 지표_주소가_만들어지고_알림_규칙이_쓰는_이름으로_내보낸다() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        MetricsAutoConfiguration.class, PrometheusMetricsExportAutoConfiguration.class))
                .withPropertyValues("management.endpoints.web.exposure.include=prometheus",
                        "management.metrics.distribution.slo.http.server.requests=500ms")
                .run(context -> {
                    // given
                    MeterRegistry registry = context.getBean(MeterRegistry.class);
                    registry.timer("http.server.requests", "status", "200").record(Duration.ofMillis(10));
                    registry.counter("websocket.work.rejected", "api", "heart").increment();

                    // when
                    byte[] body = context.getBean(PrometheusScrapeEndpoint.class)
                            .scrape(PrometheusOutputFormat.CONTENT_TYPE_004, null).getBody();

                    // then
                    assertThat(new String(body, StandardCharsets.UTF_8))
                            .contains("http_server_requests_seconds_count{status=\"200\"} 1")
                            .contains("http_server_requests_seconds_bucket{status=\"200\",le=\"0.5\"} 1")
                            .contains("websocket_work_rejected_total{api=\"heart\"} 1.0");
                });
    }
}
