package com.widyu.global.config;

import java.io.IOException;
import java.net.HttpURLConnection;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.OkHttp3ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestClientConfig {

    @Value("${ai.server.connect-timeout:5000}")
    private int aiConnectTimeout;

    @Value("${ai.server.read-timeout:10000}")
    private int aiReadTimeout;

    @Bean
    public RestClient restClient() {
        return RestClient.create(okHttpRestTemplate(new RestTemplateBuilder(), 10_000, 5_000));
    }

    @Bean(name = "aiRestTemplate")
    public RestTemplate aiRestTemplate(RestTemplateBuilder restTemplateBuilder) {
        return okHttpRestTemplate(restTemplateBuilder, aiConnectTimeout, aiReadTimeout);
    }

    /**
     * 소셜 로그인과 심박 AI 호출을 OkHttp로 고정한다(LLD-0239). Spring Boot 3.4부터 OkHttp를 자동으로 고르지 않아, 지정하지 않으면
     * JDK HttpClient로 바뀐다. 그러면 본문을 받다 시간이 초과됐을 때 {@code SocketTimeoutException}이 아니라
     * {@code IOException: closed}가 나와 심박 AI 지표에서 timeout이 error로 세어진다. 이 팩토리는 Spring Framework 7에서 없어지므로 Spring Boot 4로 올릴 때 바꿔야 한다.
     */
    @SuppressWarnings("removal")
    static RestTemplate okHttpRestTemplate(RestTemplateBuilder builder, int connectTimeoutMs, int readTimeoutMs) {
        OkHttp3ClientHttpRequestFactory requestFactory = new OkHttp3ClientHttpRequestFactory();
        requestFactory.setConnectTimeout(connectTimeoutMs);
        requestFactory.setReadTimeout(readTimeoutMs);
        return builder.requestFactory(() -> requestFactory).build();
    }

    /** ver3(0단계) 전송 전용(LLD-0220 5.4). 시간 제한은 ver2와 같은 {@code ai.server.*} 값을 쓴다. */
    @Bean(name = "stage0RestTemplate")
    public RestTemplate stage0RestTemplate(RestTemplateBuilder restTemplateBuilder) {
        return stage0RestTemplate(restTemplateBuilder, aiConnectTimeout, aiReadTimeout);
    }

    /**
     * 넘어짐 판정 호출 전용(LLD-0221 3.4). 판정 결과로 사건을 열고 어르신에게 확인 푸시를 보내므로, ver3 전송과 같이 리다이렉트를
     * 따라가지 않고 본문 읽기에도 시간 제한이 걸리는 요청 팩토리를 쓴다. 시간 제한은 {@code ai.server.*} 값이다.
     */
    @Bean(name = "fallAiRestTemplate")
    public RestTemplate fallAiRestTemplate(RestTemplateBuilder restTemplateBuilder) {
        return stage0RestTemplate(restTemplateBuilder, aiConnectTimeout, aiReadTimeout);
    }

    /**
     * JDK {@code HttpURLConnection}({@link SimpleClientHttpRequestFactory})으로 만든다. 자동 감지되는 OkHttp는 리다이렉트를
     * 따라가, 옮겨 간 곳의 200이나 400을 ver3 응답으로 보고 표본을 지울 수 있었다. 이 팩토리는 POST에서 리다이렉트를 따라가지
     * 않고(판이 바뀌어도 유지되게 명시한다) 3xx를 예외 없이 상태 코드로 돌려줘 송신기가 표본을 남긴다. 읽기 시간 제한은 소켓
     * 읽기마다 걸려 본문을 읽는 동안에도 적용되고 {@code SocketTimeoutException}으로 온다. 앞서 쓴 JDK HttpClient
     * ({@code JdkClientHttpRequestFactory})는 시간 제한이 응답 헤더까지만 걸려, 본문 전송이 멈추면 단일 송신 스레드가 끝없이
     * 기다렸다. 주입된 빌더에 요청 팩토리만 바꿔 넣어 메시지 컨버터와 관측 설정은 다른 빈과 같다. 테스트도 이 메서드를 쓴다.
     */
    public static RestTemplate stage0RestTemplate(RestTemplateBuilder builder, int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        requestFactory.setConnectTimeout(connectTimeoutMs);
        requestFactory.setReadTimeout(readTimeoutMs);
        return builder.requestFactory(() -> requestFactory).build();
    }
}
