package com.wizlit.starter;

import com.wizlit.starter.config.WizlitStarterAutoConfiguration;
import com.wizlit.starter.constant.WizlitTraceConstants;
import com.wizlit.starter.context.MdcThreadLocalAccessor;
import com.wizlit.starter.error.DownstreamProblemException;
import com.wizlit.starter.error.ErrorTraceIdGenerator;
import com.wizlit.starter.error.ProblemDetailFactory;
import com.wizlit.starter.error.ReactiveGlobalExceptionHandler;
import com.wizlit.starter.error.ServletGlobalExceptionHandler;
import com.wizlit.starter.error.WizlitBusinessException;
import com.wizlit.starter.error.WizlitErrorCode;
import com.wizlit.starter.error.WizlitWebClientFilter;
import com.wizlit.starter.filter.ReactiveMdcInboundFilter;
import com.wizlit.starter.filter.ServletMdcInboundFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class WizlitStarterTest {

    private static final Pattern TRACE_ID_PATTERN = Pattern.compile("^ERR-[0123456789ABCDEFGHJKMNPQRSTVWXYZ]{6}$");

    private final ProblemDetailFactory factory = new ProblemDetailFactory("test-service");

    @AfterEach
    void tearDown() {
        MDC.clear();
    }

    enum SampleErrorCode implements WizlitErrorCode {
        USER_NOT_FOUND("USER_NOT_FOUND", HttpStatus.NOT_FOUND, "User Not Found", "요청한 사용자를 찾을 수 없습니다.");

        private final String code;
        private final HttpStatusCode status;
        private final String title;
        private final String defaultDetail;

        SampleErrorCode(String code, HttpStatusCode status, String title, String defaultDetail) {
            this.code = code;
            this.status = status;
            this.title = title;
            this.defaultDetail = defaultDetail;
        }

        @Override public String getCode() { return code; }
        @Override public HttpStatusCode getStatus() { return status; }
        @Override public String getTitle() { return title; }
        @Override public String getDefaultDetail() { return defaultDetail; }
    }

    @Test
    void shouldGenerateCrockfordBase32TraceId() {
        for (int i = 0; i < 100; i++) {
            String id = ErrorTraceIdGenerator.generate();
            assertThat(id).matches(TRACE_ID_PATTERN);
        }
    }

    @Test
    void shouldBuildBusinessExceptionProblemAndCleanMdc() {
        WizlitBusinessException ex = new WizlitBusinessException(SampleErrorCode.USER_NOT_FOUND);
        ProblemDetail problem = factory.buildAndLog(ex, "/api/v1/users/42");

        assertThat(problem.getStatus()).isEqualTo(404);
        assertThat(problem.getTitle()).isEqualTo("User Not Found");
        assertThat(problem.getDetail()).isEqualTo("요청한 사용자를 찾을 수 없습니다.");
        assertThat(problem.getType()).isEqualTo(URI.create("urn:wizlit:error:user-not-found"));
        assertThat(problem.getInstance()).isEqualTo(URI.create("/api/v1/users/42"));
        assertThat(problem.getProperties()).containsEntry("code", "USER_NOT_FOUND");
        assertThat(problem.getProperties()).containsEntry("service", "test-service");
        assertThat(String.valueOf(problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID)))
                .matches(TRACE_ID_PATTERN);

        // Verify try-finally MDC cleansing
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_CODE)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_REQUEST_URI)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_LOCATION)).isNull();
    }

    @Test
    void shouldResolveTraceIdInFallThroughOrder() {
        // 1. Downstream traceId wins over header and MDC
        MDC.put(WizlitTraceConstants.MDC_TRACE_ID, "ERR-MDC001");
        DownstreamProblemException dpe = new DownstreamProblemException(
                "file-service", 500, "{\"detail\":\"db error\"}", "ERR-DOWN99", null);
        ProblemDetail p1 = factory.buildAndLog(dpe, "/api/v1/files", "ERR-HEAD01");
        assertThat(p1.getStatus()).isEqualTo(502);
        assertThat(p1.getProperties()).containsEntry("code", "DOWNSTREAM_FAILURE");
        assertThat(p1.getProperties()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-DOWN99");

        // 2. Header traceId wins over MDC
        ProblemDetail p2 = factory.buildAndLog(new RuntimeException("boom"), "/api/v1/files", "ERR-HEAD01");
        assertThat(p2.getProperties()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-HEAD01");

        // 3. MDC traceId wins when header is absent
        ProblemDetail p3 = factory.buildAndLog(new RuntimeException("boom"), "/api/v1/files", null);
        assertThat(p3.getProperties()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-MDC001");
    }

    @Test
    void shouldExtractInvalidParamsFromBindException() {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "req");
        bindingResult.addError(new FieldError("req", "email", "이메일 형식이 올바르지 않습니다."));
        BindException bindEx = new BindException(bindingResult);

        ProblemDetail problem = factory.buildAndLog(bindEx, "/api/v1/signup", "ERR-VALID1");
        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getProperties()).containsEntry("code", "INVALID_PARAMETERS");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> invalidParams = (List<Map<String, String>>) problem.getProperties().get("invalidParams");
        assertThat(invalidParams).hasSize(1);
        assertThat(invalidParams.get(0)).containsEntry("field", "email").containsEntry("reason", "이메일 형식이 올바르지 않습니다.");
    }

    @Test
    void shouldPreserveSpringErrorResponseStatusAndMask500WithSpecialPath() {
        ResponseStatusException notFoundEx = new ResponseStatusException(HttpStatus.NOT_FOUND, "경로 없음");
        ProblemDetail p404 = factory.buildAndLog(notFoundEx, "/api/v1/missing", "ERR-404000");
        assertThat(p404.getStatus()).isEqualTo(404);
        assertThat(p404.getProperties()).containsEntry("code", "HTTP_404");

        String sensitiveMsg = "token=eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxIn0.sig_part_123 \"password\":\"mySecret123\"";
        ProblemDetail p500 = factory.buildAndLog(new IllegalStateException(sensitiveMsg), "/api/v1/unsafe path", "ERR-500000");
        assertThat(p500.getStatus()).isEqualTo(500);
        assertThat(p500.getDetail()).isEqualTo("일시적인 시스템 오류가 발생했습니다. 에러 코드를 고객센터에 전달해 주세요.");
        assertThat(p500.getInstance().toString()).isEqualTo("/api/v1/unsafe%20path");
        assertThat(MDC.get(WizlitTraceConstants.MDC_ROOT_CAUSE)).isNull();
    }

    @Test
    void shouldBindContextInReactiveAndServletInboundFilters() throws Exception {
        ReactiveMdcInboundFilter reactiveFilter = new ReactiveMdcInboundFilter();
        MockServerHttpRequest reactiveReq = MockServerHttpRequest.get("/api/reactive")
                .header(WizlitTraceConstants.HEADER_REQUEST_ID, "req-123")
                .header(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-REACT1")
                .header(WizlitTraceConstants.HEADER_USER_ID, "42")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(reactiveReq);
        AtomicReference<Map<String, String>> capturedContext = new AtomicReference<>();

        StepVerifier.create(reactiveFilter.filter(exchange, ex -> Mono.deferContextual(ctx -> {
            capturedContext.set(ctx.get(WizlitTraceConstants.REACTOR_CONTEXT_KEY));
            return Mono.empty();
        }))).verifyComplete();

        assertThat(capturedContext.get())
                .containsEntry(WizlitTraceConstants.MDC_REQUEST_ID, "req-123")
                .containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-REACT1")
                .containsEntry(WizlitTraceConstants.MDC_USER_ID, "42");

        ServletMdcInboundFilter servletFilter = new ServletMdcInboundFilter();
        MockHttpServletRequest servletReq = new MockHttpServletRequest("GET", "/api/servlet");
        servletReq.addHeader(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-SERV01");
        servletReq.addHeader(WizlitTraceConstants.HEADER_USER_ID, "99");
        MockHttpServletResponse servletRes = new MockHttpServletResponse();
        AtomicReference<String> capturedServletTrace = new AtomicReference<>();

        servletFilter.doFilter(servletReq, servletRes, (req, res) -> {
            capturedServletTrace.set(MDC.get(WizlitTraceConstants.MDC_TRACE_ID));
        });
        assertThat(capturedServletTrace.get()).isEqualTo("ERR-SERV01");
        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isNull();
    }

    @Test
    void shouldSyncMdcWithThreadLocalAccessorDefensiveCopy() {
        MdcThreadLocalAccessor accessor = new MdcThreadLocalAccessor();
        assertThat(accessor.key()).isEqualTo(WizlitTraceConstants.REACTOR_CONTEXT_KEY);

        Map<String, String> source = Map.of(WizlitTraceConstants.MDC_TRACE_ID, "ERR-ACC001");
        accessor.setValue(source);
        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isEqualTo("ERR-ACC001");
        assertThat(accessor.getValue()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-ACC001");

        accessor.setValue();
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    void shouldPropagateHeadersAndMapDownstreamErrorsInWebClientFilter() {
        WizlitWebClientFilter filter = new WizlitWebClientFilter();
        ClientRequest request = ClientRequest.create(HttpMethod.GET, URI.create("http://file-service/internal/files")).build();
        AtomicReference<HttpHeaders> outboundHeaders = new AtomicReference<>();

        ExchangeFunction errorExchange = req -> {
            outboundHeaders.set(req.headers());
            ClientResponse response = ClientResponse.create(HttpStatus.INTERNAL_SERVER_ERROR)
                    .header(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-B99999")
                    .header(WizlitTraceConstants.HEADER_SERVICE_NAME, "file-service")
                    .body("{\"detail\":\"S3 failure\"}")
                    .build();
            return Mono.just(response);
        };

        Map<String, String> mdcMap = Map.of(
                WizlitTraceConstants.MDC_REQUEST_ID, "uuid-req-1",
                WizlitTraceConstants.MDC_TRACE_ID, "ERR-A11111",
                WizlitTraceConstants.MDC_USER_ID, "7"
        );

        StepVerifier.create(
                filter.filter(request, errorExchange)
                        .contextWrite(ctx -> ctx.put(WizlitTraceConstants.REACTOR_CONTEXT_KEY, mdcMap))
        ).expectErrorSatisfies(err -> {
            assertThat(err).isInstanceOf(DownstreamProblemException.class);
            DownstreamProblemException dpe = (DownstreamProblemException) err;
            assertThat(dpe.getOriginService()).isEqualTo("file-service");
            assertThat(dpe.getOriginStatus()).isEqualTo(500);
            assertThat(dpe.getExistingTraceId()).isEqualTo("ERR-B99999");
        }).verify();

        assertThat(outboundHeaders.get().getFirst(WizlitTraceConstants.HEADER_REQUEST_ID)).isEqualTo("uuid-req-1");
        assertThat(outboundHeaders.get().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).isEqualTo("ERR-A11111");
        assertThat(outboundHeaders.get().getFirst(WizlitTraceConstants.HEADER_USER_ID)).isEqualTo("7");

        // Timeout mapping (504)
        ExchangeFunction timeoutExchange = req -> Mono.error(new TimeoutException("Read timeout"));
        StepVerifier.create(filter.filter(request, timeoutExchange))
                .expectErrorSatisfies(err -> {
                    assertThat(err).isInstanceOf(DownstreamProblemException.class);
                    assertThat(((DownstreamProblemException) err).getOriginStatus()).isEqualTo(504);
                }).verify();
    }

    @Test
    void shouldHandleExceptionsInReactiveAndServletGlobalHandlers() {
        WizlitStarterAutoConfiguration autoConfig = new WizlitStarterAutoConfiguration();
        autoConfig.registerMdcContextPropagation();

        ReactiveGlobalExceptionHandler reactiveHandler = new ReactiveGlobalExceptionHandler(factory);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/reactive-err")
                        .header(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-RHAND1")
                        .build());

        ResponseEntity<ProblemDetail> reactiveRes = reactiveHandler
                .handleException(new WizlitBusinessException(SampleErrorCode.USER_NOT_FOUND), exchange)
                .block();
        assertThat(reactiveRes).isNotNull();
        assertThat(reactiveRes.getStatusCode().value()).isEqualTo(404);
        assertThat(reactiveRes.getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).isEqualTo("ERR-RHAND1");

        ServletGlobalExceptionHandler servletHandler = new ServletGlobalExceptionHandler(factory);
        MockHttpServletRequest servletReq = new MockHttpServletRequest("GET", "/api/servlet-err");
        servletReq.addHeader(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-SHAND1");

        ResponseEntity<ProblemDetail> servletRes = servletHandler
                .handleException(new WizlitBusinessException(SampleErrorCode.USER_NOT_FOUND), servletReq);
        assertThat(servletRes.getStatusCode().value()).isEqualTo(404);
        assertThat(servletRes.getHeaders().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).isEqualTo("ERR-SHAND1");
    }
}
