package com.widyu.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;

@DisplayName("소셜 로그인, 심박 AI HTTP 클라이언트 테스트(LLD-0239)")
class RestClientConfigTest {

    // Spring Boot가 고르는 JDK HttpClient로 바뀌면 같은 상황에서 IOException: closed가 나와 이 테스트가 실패한다.
    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("상대가 본문 전송을 멈추면 읽기 제한 뒤 SocketTimeoutException으로 끝난다")
    void 본문_전송이_멈추면_읽기_제한_뒤_SocketTimeoutException으로_끝난다() throws Exception {
        // given
        CountDownLatch finished = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write("{".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            try {
                finished.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        try {
            RestTemplate restTemplate = RestClientConfig.okHttpRestTemplate(new RestTemplateBuilder(), 300, 300);

            // when
            Throwable thrown = catchThrowable(() -> restTemplate.postForObject(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/", "{}", String.class));

            // then
            // OkHttp는 소켓이 닫힌 예외를 시간 초과 예외로 감싸기도 해 원인 사슬 전체에서 찾는다. 지표 분류도 같은 방식이다.
            assertThat(thrown).hasStackTraceContaining(SocketTimeoutException.class.getName());
        } finally {
            finished.countDown();
            server.stop(0);
        }
    }
}
