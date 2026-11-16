package com.wizlit.starter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ReactiveWebApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.reactive.function.client.WebClientCustomizer;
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
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import reactor.core.publisher.Hooks;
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
    private Logger factoryLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        factoryLogger = (Logger) LoggerFactory.getLogger(ProblemDetailFactory.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        factoryLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        if (factoryLogger != null && logAppender != null) {
            factoryLogger.detachAppender(logAppender);
            logAppender.stop();
        }
        MDC.clear();
    }

    enum SampleErrorCode implements WizlitErrorCode {
        USER_NOT_FOUND("USER_NOT_FOUND", HttpStatus.NOT_FOUND, "User Not Found", "요청한 사용자를 찾을 수 없습니다."),
        INTERNAL_SERVER("INTERNAL_SERVER", HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", "An unexpected error occurred. - %s"),
        SERVICE_UNAVAILABLE_SAFE("SERVICE_UNAVAILABLE_SAFE", HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", "외부 연동이 일시 중단되었습니다.");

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

    private ILoggingEvent lastLog() {
        assertThat(logAppender.list).isNotEmpty();
        return logAppender.list.get(logAppender.list.size() - 1);
    }

    private void assertLogMdc(Level level, String traceId, String errorCode, String httpStatus, String rootCause) {
        ILoggingEvent event = lastLog();
        assertThat(event.getLevel()).isEqualTo(level);
        if (level == Level.ERROR) {
            assertThat(event.getThrowableProxy()).isNotNull();
        } else {
            assertThat(event.getThrowableProxy()).isNull();
        }
        Map<String, String> mdc = event.getMDCPropertyMap();
        assertThat(mdc)
                .containsEntry(WizlitTraceConstants.MDC_TRACE_ID, traceId)
                .containsEntry(WizlitTraceConstants.MDC_ERROR_CODE, errorCode)
                .containsEntry(WizlitTraceConstants.MDC_HTTP_STATUS, httpStatus);
        if (rootCause != null) {
            assertThat(mdc).containsEntry(WizlitTraceConstants.MDC_ROOT_CAUSE, rootCause);
        } else {
            assertThat(mdc).doesNotContainKey(WizlitTraceConstants.MDC_ROOT_CAUSE);
        }
    }

    private void assertErrorMdcCleared() {
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_CODE)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_HTTP_STATUS)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_REQUEST_URI)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ROOT_CAUSE)).isNull();
        assertThat(MDC.get(WizlitTraceConstants.MDC_ERROR_LOCATION)).isNull();
    }

    @Test
    void shouldExposeTraceConstantsAndGenerateCrockfordBase32TraceId() {
        assertThat(WizlitTraceConstants.MDC_TRACE_ID).isEqualTo("traceId");
        assertThat(WizlitTraceConstants.MDC_ERROR_CODE).isEqualTo("errorCode");
        assertThat(WizlitTraceConstants.MDC_HTTP_STATUS).isEqualTo("httpStatus");
        for (int i = 0; i < 100; i++) {
            assertThat(ErrorTraceIdGenerator.generate()).matches(TRACE_ID_PATTERN);
        }
    }

    @Test
    void shouldBuildBusinessExceptionProblemAndCleanMdc() {
        ProblemDetail problem = factory.buildAndLog(new WizlitBusinessException(SampleErrorCode.USER_NOT_FOUND), "/api/v1/users/42");
        String traceId = String.valueOf(problem.getProperties().get(WizlitTraceConstants.MDC_TRACE_ID));

        assertThat(problem.getStatus()).isEqualTo(404);
        assertThat(problem.getTitle()).isEqualTo("User Not Found");
        assertThat(problem.getDetail()).isEqualTo("요청한 사용자를 찾을 수 없습니다.");
        assertThat(problem.getType()).isEqualTo(URI.create("urn:wizlit:error:user-not-found"));
        assertThat(problem.getInstance()).isEqualTo(URI.create("/api/v1/users/42"));
        assertThat(problem.getProperties()).containsEntry("code", "USER_NOT_FOUND").containsEntry("service", "test-service");
        assertThat(traceId).matches(TRACE_ID_PATTERN);

        assertLogMdc(Level.WARN, traceId, "USER_NOT_FOUND", "404", null);
        assertThat(lastLog().getMDCPropertyMap()).containsEntry(WizlitTraceConstants.MDC_REQUEST_URI, "/api/v1/users/42");
        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isNull();
        assertErrorMdcCleared();
    }

    @Test
    void shouldTreat5xxBusinessExceptionAsServerErrorAndMaskCause() {
        IllegalStateException internalCause = new IllegalStateException("DB password=\"topsecret\" failed");
        WizlitBusinessException unsafe500 = new WizlitBusinessException(
                SampleErrorCode.INTERNAL_SERVER, "An unexpected error occurred. - " + internalCause.getMessage(), internalCause);
        ProblemDetail p500 = factory.buildAndLog(unsafe500, "/api/v1/files/upload", "ERR-BIZ500");

        assertThat(p500.getStatus()).isEqualTo(500);
        assertThat(p500.getProperties()).containsEntry("code", "INTERNAL_SERVER");
        assertThat(p500.getDetail()).isEqualTo("일시적인 시스템 오류가 발생했습니다. 에러 코드를 고객센터에 전달해 주세요.");
        assertThat(p500.getDetail()).doesNotContain("topsecret").doesNotContain("%s");
        assertLogMdc(Level.ERROR, "ERR-BIZ500", "INTERNAL_SERVER", "500", IllegalStateException.class.getName());

        TimeoutException timeoutCause = new TimeoutException("internal redis host=10.0.0.5 timed out");
        WizlitBusinessException safe503 = new WizlitBusinessException(
                SampleErrorCode.SERVICE_UNAVAILABLE_SAFE, "raw internal detail: " + timeoutCause.getMessage(), timeoutCause);
        ProblemDetail p503 = factory.buildAndLog(safe503, "/api/v1/sync", "ERR-BIZ503");

        assertThat(p503.getStatus()).isEqualTo(503);
        assertThat(p503.getDetail()).isEqualTo("외부 연동이 일시 중단되었습니다.");
        assertThat(p503.getDetail()).doesNotContain("10.0.0.5");
        assertLogMdc(Level.ERROR, "ERR-BIZ503", "SERVICE_UNAVAILABLE_SAFE", "503", TimeoutException.class.getName());

        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isNull();
        assertErrorMdcCleared();
    }

    @Test
    void shouldResolveTraceIdInFallThroughOrder() {
        MDC.put(WizlitTraceConstants.MDC_TRACE_ID, "ERR-MDC001");
        DownstreamProblemException dpe = new DownstreamProblemException(
                "file-service", 500, "{\"detail\":\"db error\"}", "ERR-DOWN99", null);
        ProblemDetail p1 = factory.buildAndLog(dpe, "/api/v1/files", "ERR-HEAD01");
        assertThat(p1.getStatus()).isEqualTo(502);
        assertThat(p1.getProperties()).containsEntry("code", "DOWNSTREAM_FAILURE").containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-DOWN99");
        assertLogMdc(Level.ERROR, "ERR-DOWN99", "DOWNSTREAM_FAILURE", "502", DownstreamProblemException.class.getName());
        assertThat(MDC.get(WizlitTraceConstants.MDC_TRACE_ID)).isEqualTo("ERR-MDC001");

        ProblemDetail p2 = factory.buildAndLog(new RuntimeException("boom"), "/api/v1/files", "ERR-HEAD01");
        assertThat(p2.getProperties()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-HEAD01");
        assertLogMdc(Level.ERROR, "ERR-HEAD01", "INTERNAL_SERVER_ERROR", "500", RuntimeException.class.getName());

        ProblemDetail p3 = factory.buildAndLog(new RuntimeException("boom"), "/api/v1/files", null);
        assertThat(p3.getProperties()).containsEntry(WizlitTraceConstants.MDC_TRACE_ID, "ERR-MDC001");
    }

    @Test
    void shouldExtractInvalidParamsAndConditionalLocationInValidationLogs() {
        BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "req");
        bindingResult.addError(new FieldError("req", "email", "이메일 형식이 올바르지 않습니다."));
        ProblemDetail problem = factory.buildAndLog(new BindException(bindingResult), "/api/v1/signup", "ERR-VALID1");
        assertThat(problem.getStatus()).isEqualTo(400);
        assertThat(problem.getProperties()).containsEntry("code", "INVALID_PARAMETERS");
        @SuppressWarnings("unchecked")
        List<Map<String, String>> invalidParams = (List<Map<String, String>>) problem.getProperties().get("invalidParams");
        assertThat(invalidParams).hasSize(1);
        assertThat(invalidParams.get(0)).containsEntry("field", "email").containsEntry("reason", "이메일 형식이 올바르지 않습니다.");
        assertLogMdc(Level.WARN, "ERR-VALID1", "INVALID_PARAMETERS", "400", null);
        assertThat(lastLog().getFormattedMessage()).contains("location=com.wizlit.starter.WizlitStarterTest.");

        BindException externalEx = new BindException(bindingResult);
        externalEx.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.springframework.web.bind.WebDataBinder", "validate", "WebDataBinder.java", 100)
        });
        factory.buildAndLog(externalEx, "/api/v1/signup", "ERR-VALID2");
        assertThat(lastLog().getFormattedMessage()).doesNotContain("location=");
    }

    @Test
    void shouldPreserveSpringErrorResponseStatusAndMask500WithSpecialPath() {
        ProblemDetail p404 = factory.buildAndLog(new ResponseStatusException(HttpStatus.NOT_FOUND, "경로 없음"), "/api/v1/missing", "ERR-404000");
        assertThat(p404.getStatus()).isEqualTo(404);
        assertThat(p404.getProperties()).containsEntry("code", "HTTP_404");
        assertLogMdc(Level.WARN, "ERR-404000", "HTTP_404", "404", null);
        assertThat(lastLog().getFormattedMessage()).contains("location=com.wizlit.starter.WizlitStarterTest.");

        ResponseStatusException noWizlitFrame404 = new ResponseStatusException(HttpStatus.NOT_FOUND, "static missing");
        noWizlitFrame404.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.springframework.web.servlet.resource.ResourceHttpRequestHandler", "handleRequest", "ResourceHttpRequestHandler.java", 55)
        });
        factory.buildAndLog(noWizlitFrame404, "/static/missing", "ERR-404001");
        assertThat(lastLog().getFormattedMessage()).doesNotContain("location=");

        ProblemDetail p503 = factory.buildAndLog(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Maintenance"), "/api/v1/health", "ERR-503000");
        assertThat(p503.getStatus()).isEqualTo(503);
        assertLogMdc(Level.ERROR, "ERR-503000", "HTTP_503", "503", ResponseStatusException.class.getName());

        String sensitiveMsg = "token=eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxIn0.sig_part_123 \"password\":\"mySecret123\"";
        ProblemDetail p500 = factory.buildAndLog(new IllegalStateException(sensitiveMsg), "/api/v1/unsafe path", "ERR-500000");
        assertThat(p500.getStatus()).isEqualTo(500);
        assertThat(p500.getDetail()).isEqualTo("일시적인 시스템 오류가 발생했습니다. 에러 코드를 고객센터에 전달해 주세요.");
        assertThat(p500.getInstance().toString()).isEqualTo("/api/v1/unsafe%20path");
        assertLogMdc(Level.ERROR, "ERR-500000", "INTERNAL_SERVER_ERROR", "500", IllegalStateException.class.getName());
        assertErrorMdcCleared();
    }

    @Test
    void shouldSkipValidatorWrapperFramesInErrorLocation() {
        WizlitBusinessException wrappedByValidator = new WizlitBusinessException(SampleErrorCode.INTERNAL_SERVER);
        wrappedByValidator.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.wizlit.path.utils.Validator", "toException", "Validator.java", 37),
                new StackTraceElement("com.wizlit.path.service.manager.MemoManager", "saveMemo", "MemoManager.java", 56)
        });
        factory.buildAndLog(wrappedByValidator, "/api/path/memos", "ERR-LOC001");
        assertThat(lastLog().getMDCPropertyMap())
                .containsEntry(WizlitTraceConstants.MDC_ERROR_LOCATION, "com.wizlit.path.service.manager.MemoManager.saveMemo(MemoManager.java:56)");

        RuntimeException customValidatorToEx = new RuntimeException("db failure");
        customValidatorToEx.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.wizlit.file.utils.CustomValidator", "toException", "CustomValidator.java", 18),
                new StackTraceElement("com.wizlit.file.service.MediaBindingService", "bindFiles", "MediaBindingService.java", 84)
        });
        factory.buildAndLog(customValidatorToEx, "/api/file/bind", "ERR-LOC002");
        assertThat(lastLog().getMDCPropertyMap())
                .containsEntry(WizlitTraceConstants.MDC_ERROR_LOCATION, "com.wizlit.file.service.MediaBindingService.bindFiles(MediaBindingService.java:84)");

        WizlitBusinessException directValidatorRule = new WizlitBusinessException(SampleErrorCode.USER_NOT_FOUND);
        directValidatorRule.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.wizlit.auth.InputValidator", "validateInput", "InputValidator.java", 42)
        });
        factory.buildAndLog(directValidatorRule, "/api/auth/check", "ERR-LOC003");
        assertThat(lastLog().getMDCPropertyMap())
                .containsEntry(WizlitTraceConstants.MDC_ERROR_LOCATION, "com.wizlit.auth.InputValidator.validateInput(InputValidator.java:42)");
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
    void shouldAutoConfigureWebClientCustomizerAndIsolateServletClasspath() {
        new ReactiveWebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(WebClientAutoConfiguration.class, WizlitStarterAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(WizlitWebClientFilter.class);
                    assertThat(context).hasBean("wizlitWebClientCustomizer");
                    assertThat(context).hasSingleBean(WebClientCustomizer.class);

                    AtomicReference<HttpHeaders> capturedHeaders = new AtomicReference<>();
                    WebClient.Builder builder = context.getBean(WebClient.Builder.class);
                    WebClient client = builder
                            .exchangeFunction(req -> {
                                capturedHeaders.set(req.headers());
                                return Mono.just(ClientResponse.create(HttpStatus.INTERNAL_SERVER_ERROR)
                                        .header(WizlitTraceConstants.HEADER_TRACE_ID, "ERR-DOWN55")
                                        .header(WizlitTraceConstants.HEADER_SERVICE_NAME, "file-service")
                                        .body("{\"detail\":\"down\"}")
                                        .build());
                            })
                            .build();

                    Map<String, String> mdcMap = Map.of(
                            WizlitTraceConstants.MDC_REQUEST_ID, "req-auto-1",
                            WizlitTraceConstants.MDC_TRACE_ID, "ERR-AUTO01",
                            WizlitTraceConstants.MDC_USER_ID, "77"
                    );

                    StepVerifier.create(
                            client.get().uri("http://file-service/internal/check").retrieve().bodyToMono(String.class)
                                    .contextWrite(ctx -> ctx.put(WizlitTraceConstants.REACTOR_CONTEXT_KEY, mdcMap))
                    ).expectErrorSatisfies(err -> {
                        assertThat(err).isInstanceOf(DownstreamProblemException.class);
                        DownstreamProblemException dpe = (DownstreamProblemException) err;
                        assertThat(dpe.getOriginService()).isEqualTo("file-service");
                        assertThat(dpe.getOriginStatus()).isEqualTo(500);
                        assertThat(dpe.getExistingTraceId()).isEqualTo("ERR-DOWN55");
                    }).verify();

                    assertThat(capturedHeaders.get().getFirst(WizlitTraceConstants.HEADER_TRACE_ID)).isEqualTo("ERR-AUTO01");
                    assertThat(capturedHeaders.get().getFirst(WizlitTraceConstants.HEADER_REQUEST_ID)).isEqualTo("req-auto-1");
                    assertThat(capturedHeaders.get().getFirst(WizlitTraceConstants.HEADER_USER_ID)).isEqualTo("77");
                });

        new WebApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(
                        WebClient.class, ExchangeFilterFunction.class, WebFilter.class, ServerWebExchange.class, Hooks.class))
                .withConfiguration(AutoConfigurations.of(WizlitStarterAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ProblemDetailFactory.class);
                    assertThat(context).hasSingleBean(ServletMdcInboundFilter.class);
                    assertThat(context).hasSingleBean(ServletGlobalExceptionHandler.class);
                    assertThat(context).doesNotHaveBean(WizlitWebClientFilter.class);
                    assertThat(context).doesNotHaveBean("wizlitWebClientCustomizer");
                });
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
