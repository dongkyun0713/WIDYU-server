package com.widyu.global.filter;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("Trace ID 필터 단위 테스트")
class TraceIdFilterTest {

    private static final String TRACE_ID_HEADER = "X-Trace-Id";

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    @Test
    @DisplayName("유효한 요청 traceId를 응답 헤더와 MDC에 전달한다")
    void 유효한_요청_traceId를_응답_헤더와_MDC에_전달한다() throws ServletException, IOException {
        // given
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TRACE_ID_HEADER, "frontend-request_1.2");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain filterChain = (servletRequest, servletResponse) ->
                assertThat(MDC.get("traceId")).isEqualTo("frontend-request_1.2");

        // when
        filter.doFilter(request, response, filterChain);

        // then
        assertThat(response.getHeader(TRACE_ID_HEADER)).isEqualTo("frontend-request_1.2");
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    @DisplayName("요청에 traceId가 없으면 서버 UUID를 만들어 로그와 응답에 같은 값을 쓴다")
    void 요청에_traceId가_없으면_서버_UUID를_만든다() throws ServletException, IOException {
        // given
        TraceIdFilter filter = new TraceIdFilter();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> logged = new AtomicReference<>();

        // when
        filter.doFilter(new MockHttpServletRequest(), response,
                (servletRequest, servletResponse) -> logged.set(MDC.get("traceId")));

        // then
        assertThat(response.getHeader(TRACE_ID_HEADER)).matches("[a-f0-9-]{36}").isEqualTo(logged.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "invalid trace id", "abc\nERROR traceId=forged", "-leading", "추적", "a=b"})
    @DisplayName("형식이 틀린 요청 traceId에는 서버 UUID를 사용한다")
    void 형식이_틀린_요청_traceId에는_서버_UUID를_사용한다(String invalid) throws ServletException, IOException {
        // given & when & then
        assertThat(responseTraceIdFor(invalid)).matches("[a-f0-9-]{36}");
    }

    @Test
    @DisplayName("요청 traceId는 64자까지 받고 65자부터는 서버 UUID를 사용한다")
    void 요청_traceId는_64자까지_받는다() throws ServletException, IOException {
        // given
        String longest = "a".repeat(64);

        // when & then
        assertThat(responseTraceIdFor(longest)).isEqualTo(longest);
        assertThat(responseTraceIdFor(longest + "a")).matches("[a-f0-9-]{36}");
    }

    private static String responseTraceIdFor(String requested) throws ServletException, IOException {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(TRACE_ID_HEADER, requested);
        MockHttpServletResponse response = new MockHttpServletResponse();
        new TraceIdFilter().doFilter(request, response, (servletRequest, servletResponse) -> { });
        return response.getHeader(TRACE_ID_HEADER);
    }
}
